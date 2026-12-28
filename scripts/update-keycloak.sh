#!/usr/bin/env bash
# Updates Keycloak installed from the release archive, together with the extensions of this repository, or only the
# extensions. The jars come from the GitHub releases, built and tested for exactly that Keycloak version.
#
# Usage:
#   update-keycloak.sh check                      installed and available versions, changes nothing
#   update-keycloak.sh extensions [options]       replace the installed extensions by the newest build for this server
#   update-keycloak.sh keycloak VERSION [options] upgrade Keycloak (VERSION or "latest") and the extensions
#
# Options:
#   --add NAME    also install this extension, e.g. keycloak-google-workspace (repeatable)
#   --yes         do not ask for confirmation
#   -h, --help
#
# Settings (environment, or a file named by UPDATE_CONFIG):
#   KC_HOME        installation directory (default /opt/keycloak)
#   KC_USER        owner of the files, runs the build (default keycloak)
#   KC_SERVICE     systemd service (default keycloak)
#   PROXY_SERVICE  service in front of Keycloak, stopped during the switch, e.g. nginx (default none)
#   KC_COPY        what a new version takes over from the old one (default "conf providers themes ssl data")
#   BACKUP_CMD     command run while Keycloak is stopped and before the new version starts, e.g. a database dump;
#                  if it fails, the old version is started again
#   KC_CHECK_URL   page of Keycloak that tells whether it is up (default http://127.0.0.1:8080/), e.g.
#                  https://127.0.0.1:8443/auth/
#   KC_START_SECS  how long to wait for that after a start; a new version migrates the database (default 600)
#
# Everything is downloaded and checked (SHA-256) before Keycloak is stopped; an upgrade is also built before that. The
# old installation, or the old extension jars, are kept next to KC_HOME. Needs curl, jq, tar and root.

set -euo pipefail

REPO="${EXTENSIONS_REPO:-kraloveckey/keycloak-extensions}"
API="${GITHUB_API:-https://api.github.com}"

if [[ -n "${UPDATE_CONFIG:-}" ]]; then
	# shellcheck disable=SC1090
	source "$UPDATE_CONFIG"
fi
KC_HOME="${KC_HOME:-/opt/keycloak}"; KC_HOME="${KC_HOME%/}"
KC_USER="${KC_USER:-keycloak}"
KC_SERVICE="${KC_SERVICE:-keycloak}"
PROXY_SERVICE="${PROXY_SERVICE:-}"
KC_COPY="${KC_COPY:-conf providers themes ssl data}"
BACKUP_CMD="${BACKUP_CMD:-}"
KC_CHECK_URL="${KC_CHECK_URL:-http://127.0.0.1:8080/}"
KC_START_SECS="${KC_START_SECS:-600}"

add=()
yes=false
work=""

die() { echo "ERROR: $*" >&2; exit 1; }
say() { echo "==> $*"; }
usage() { sed -n '2,/^# old installation/p' "$0" | sed 's/^# \{0,1\}//'; }
cleanup() { if [[ -n "$work" ]]; then rm -rf "$work"; fi; }
trap cleanup EXIT

confirm() {
	if [[ "$yes" == true ]]; then return; fi
	local answer
	read -r -p "Continue? [y/N] " answer
	[[ "$answer" == [yY] ]] || { echo "Nothing was changed."; exit 0; }
}

api() { curl -fsSL -H "Accept: application/vnd.github+json" "$API/$1"; }

# the version is part of the names of Keycloak's own jars; "kc.sh --version" would start a JVM
version_of() {
	local jar
	jar="$(find "$1/lib/lib/main" -name 'org.keycloak.keycloak-services-*.jar' 2>/dev/null | head -n1)"
	[[ -n "$jar" ]] || die "$1 is not a Keycloak installation"
	jar="${jar##*keycloak-services-}"
	echo "${jar%.jar}"
}

# download ASSET_JSON FILE: checks the digest GitHub publishes for every release file
download() {
	local digest
	digest="$(jq -r '.digest // empty' <<< "$1")"
	[[ "$digest" == sha256:* ]] || die "GitHub gives no SHA-256 for $(jq -r .name <<< "$1")"
	curl -fsSL -o "$2" "$(jq -r .browser_download_url <<< "$1")"
	echo "${digest#sha256:}  $2" | sha256sum --check --quiet - || die "$2: wrong checksum"
}

# newest release of the extensions for a Keycloak version, as JSON; empty if there is none
extensions_release() {
	local page releases
	for page in 1 2 3; do
		releases="$(api "repos/$REPO/releases?per_page=100&page=$page")"
		jq -c --arg suffix "-kc$1" '.[] | select(.draft | not) | select(.tag_name | endswith($suffix))' <<< "$releases"
		if [[ "$(jq length <<< "$releases")" -lt 100 ]]; then break; fi
	done | jq -cs --arg suffix "-kc$1" \
		'sort_by(.tag_name | ltrimstr("v") | rtrimstr($suffix) | split(".") | map(tonumber)) | last // empty'
}

# extension names of a release: asset names without "-<version>-kc<keycloak>.jar"
names_in() { jq -r '.assets[].name | select(endswith(".jar")) | sub("-[0-9][0-9.]*-kc[0-9.]+\\.jar$"; "")' <<< "$1"; }

# files of extension $2 in directory $1, with or without a version in the name
installed_files() {
	find "$1" -maxdepth 1 -type f | grep -E "/$2(-[0-9][0-9.]*-kc[0-9.]+)?\.jar$" || true
}

# plan_extensions RELEASE PROVIDERS_DIR: prints the names to install, installed ones and those from --add
plan_extensions() {
	local available name
	available="$(names_in "$1")"
	for name in "${add[@]}"; do
		grep -qxF "$name" <<< "$available" || die "the release has no extension '$name'. It has: ${available//$'\n'/, }"
	done
	for name in $available; do
		if [[ -n "$(installed_files "$2" "$name")" || " ${add[*]} " == *" $name "* ]]; then echo "$name"; fi
	done
}

fetch_extensions() { # RELEASE NAMES TARGET_DIR
	local name asset
	mkdir -p "$3"
	for name in $2; do
		asset="$(jq -c --arg name "$name" '.assets[] | select(.name | test("^" + $name + "-[0-9][0-9.]*-kc"))' <<< "$1")"
		download "$asset" "$3/$(jq -r .name <<< "$asset")"
	done
}

# while it starts, Keycloak answers with 503
is_up() {
	local status
	status="$(curl -ks -o /dev/null --max-time 5 -w '%{http_code}' "$KC_CHECK_URL" || true)"
	[[ "$status" =~ ^[234] ]]
}

wait_until_up() {
	local end=$((SECONDS + KC_START_SECS))
	while ((SECONDS < end)); do
		if is_up; then return 0; fi
		sleep 2
	done
	return 1
}

# a wrong KC_CHECK_URL would make a successful update look like a failed one
test_check_url() {
	if systemctl is-active --quiet "$KC_SERVICE" && ! is_up; then
		die "Keycloak is running but does not answer at KC_CHECK_URL=$KC_CHECK_URL. Correct it first, nothing was changed"
	fi
}

stop_services() {
	if [[ -n "$PROXY_SERVICE" ]]; then systemctl stop "$PROXY_SERVICE"; fi
	systemctl stop "$KC_SERVICE"
}

start_services() {
	systemctl start "$KC_SERVICE"
	if ! wait_until_up; then
		echo "Keycloak does not answer at $KC_CHECK_URL. Look at: journalctl -u $KC_SERVICE -n 200" >&2
		return 1
	fi
	if [[ -n "$PROXY_SERVICE" ]]; then systemctl start "$PROXY_SERVICE"; fi
}

build() { # as the user Keycloak runs as, so that it may replace the files later
	chown -R "$KC_USER": "$1"
	runuser -u "$KC_USER" -- "$1/bin/kc.sh" build || die "kc.sh build failed, the running Keycloak was not touched"
}

latest_keycloak() { api repos/keycloak/keycloak/releases/latest | jq -r .tag_name; }

check() {
	local current latest release name files
	current="$(version_of "$KC_HOME")"
	latest="$(latest_keycloak)"
	echo "Keycloak:   $current installed, $latest is the latest release"
	release="$(extensions_release "$current")"
	echo "Extensions: $([[ -n "$release" ]] && jq -r .tag_name <<< "$release" || echo "no release") for $current"
	if [[ "$latest" != "$current" ]]; then
		local next
		next="$(extensions_release "$latest")"
		echo "            $([[ -n "$next" ]] && jq -r .tag_name <<< "$next" || echo "no release yet") for $latest"
	fi
	echo "Installed:"
	find "$KC_HOME/providers" -maxdepth 1 -name '*.jar' -printf '  %f\n' | sort
	if [[ -n "$release" ]]; then
		for name in $(names_in "$release"); do
			files="$(installed_files "$KC_HOME/providers" "$name")"
			[[ -n "$files" ]] || echo "Available:  $name"
		done
	fi
}

no_release() {
	die "there is no release of the extensions for Keycloak $1. It is built daily for the latest Keycloak; for another" \
		"version start it by hand: https://github.com/$REPO/actions/workflows/release.yml > Run workflow"
}

replace_jars() { # PROVIDERS_DIR NAMES NEW_JARS_DIR BACKUP_DIR
	local name file
	mkdir -p "$4"
	for name in $2; do
		while IFS= read -r file; do
			if [[ -n "$file" ]]; then mv "$file" "$4/"; fi
		done <<< "$(installed_files "$1" "$name")"
	done
	cp "$3"/*.jar "$1/"
}

update_extensions() {
	local version release names backup file
	version="$(version_of "$KC_HOME")"
	release="$(extensions_release "$version")"
	[[ -n "$release" ]] || no_release "$version"
	names="$(plan_extensions "$release" "$KC_HOME/providers")"
	[[ -n "$names" ]] || die "none of the extensions is installed in $KC_HOME/providers, choose with --add"

	say "Keycloak $version, extensions $(jq -r .tag_name <<< "$release"): ${names//$'\n'/, }"
	confirm
	test_check_url
	work="$(mktemp -d)"
	fetch_extensions "$release" "$names" "$work/jars"

	backup="$KC_HOME-providers-$(date +%Y%m%d-%H%M%S)"
	stop_services
	replace_jars "$KC_HOME/providers" "$names" "$work/jars" "$backup"
	chown -R "$KC_USER": "$KC_HOME/providers"
	if ! runuser -u "$KC_USER" -- "$KC_HOME/bin/kc.sh" build; then
		say "kc.sh build failed, putting the old jars back"
		for file in "$work/jars"/*.jar; do rm -f "$KC_HOME/providers/${file##*/}"; done
		cp -p "$backup"/*.jar "$KC_HOME/providers/" 2>/dev/null || true
		runuser -u "$KC_USER" -- "$KC_HOME/bin/kc.sh" build && start_services
		die "the extensions were not updated"
	fi
	start_services
	say "Done. The old jars are in $backup"
}

upgrade_keycloak() {
	local target="$1" current asset release names new old part
	current="$(version_of "$KC_HOME")"
	[[ ! -L "$KC_HOME" ]] || die "$KC_HOME is a symbolic link, this script renames directories"
	if [[ "$target" == latest ]]; then target="$(latest_keycloak)"; fi
	[[ "$target" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "'$target' is not a version like 26.8.4"
	[[ "$target" != "$current" ]] || die "Keycloak $current is installed already, use: $0 extensions"
	[[ "$(printf '%s\n' "$current" "$target" | sort -V | tail -n1)" == "$target" ]] \
		|| die "$target is older than the installed $current; the database cannot be downgraded"

	release="$(extensions_release "$target")"
	names=""
	if [[ -n "$release" ]]; then
		names="$(plan_extensions "$release" "$KC_HOME/providers")"
	else
		# nothing to replace is fine, an extension without a matching build is not
		release="$(extensions_release "$current")"
		if [[ ${#add[@]} -gt 0 ]] || [[ -n "$release" && -n "$(plan_extensions "$release" "$KC_HOME/providers")" ]]; then
			no_release "$target"
		fi
	fi

	new="$KC_HOME-$target"
	old="$KC_HOME-$current-old"
	[[ ! -e "$new" ]] || die "$new exists already"
	if [[ -e "$old" ]]; then old="$old-$(date +%Y%m%d-%H%M%S)"; fi

	say "Keycloak $current -> $target"
	echo "    extensions: ${names:+$(jq -r .tag_name <<< "$release"): ${names//$'\n'/, }}"
	echo "    taken over: $KC_COPY"
	echo "    old version stays in $old"
	[[ -n "$BACKUP_CMD" ]] && echo "    backup:     $BACKUP_CMD" \
		|| echo "    WARNING: no BACKUP_CMD. The new version migrates the database, going back needs a database backup."
	if [[ "$(find "$KC_HOME/providers" -maxdepth 1 -name '*.jar' | wc -l)" -gt "$(wc -w <<< "$names")" ]]; then
		echo "    Other jars in providers/ are taken over unchanged, check that they support $target."
	fi
	confirm

	test_check_url
	work="$(mktemp -d "$KC_HOME-update.XXXXXX")" # same file system: the switch is a rename
	chmod 755 "$work"
	say "Downloading"
	asset="$(api "repos/keycloak/keycloak/releases/tags/$target" \
		| jq -c --arg name "keycloak-$target.tar.gz" '.assets[] | select(.name == $name)')"
	[[ -n "$asset" ]] || die "Keycloak $target has no archive"
	download "$asset" "$work/keycloak.tar.gz"
	tar -xzf "$work/keycloak.tar.gz" -C "$work"
	if [[ -n "$names" ]]; then fetch_extensions "$release" "$names" "$work/jars"; fi

	if ! diff -q <(grep -E '^ *JAVA_OPTS' "$KC_HOME/bin/kc.sh") <(grep -E '^ *JAVA_OPTS' "$work/keycloak-$target/bin/kc.sh") >/dev/null; then
		echo "    WARNING: JAVA_OPTS in the old bin/kc.sh differ from the new ones. Changes made there are not taken over:" >&2
		echo "    set JAVA_OPTS_KC_HEAP and JAVA_OPTS_APPEND in the systemd service instead, see the README." >&2
		confirm
	fi

	for part in $KC_COPY; do
		if [[ "$part" != data && -e "$KC_HOME/$part" ]]; then cp -a "$KC_HOME/$part" "$work/keycloak-$target/"; fi
	done
	mkdir -p "$work/keycloak-$target/logs"
	if [[ -n "$names" ]]; then
		replace_jars "$work/keycloak-$target/providers" "$names" "$work/jars" "$work/replaced"
	fi
	say "Building"
	build "$work/keycloak-$target"

	say "Switching"
	stop_services
	if [[ -n "$BACKUP_CMD" ]] && ! bash -c "$BACKUP_CMD"; then
		start_services || true
		die "the backup failed, Keycloak $current was started again"
	fi
	# only now: data/ is in use until Keycloak has stopped
	if [[ " $KC_COPY " == *" data "* && -e "$KC_HOME/data" ]]; then
		rm -rf "$work/keycloak-$target/data/tmp"
		mkdir -p "$work/keycloak-$target/data"
		(cd "$KC_HOME/data" && tar --exclude=./tmp -cf - .) | tar -xf - -C "$work/keycloak-$target/data"
		chown -R "$KC_USER": "$work/keycloak-$target/data"
	fi
	mv "$KC_HOME" "$old"
	mv "$work/keycloak-$target" "$KC_HOME"
	start_services || die "Keycloak $target is installed but not up. The old version is in $old; to go back restore the" \
		"database backup and rename the directory."
	say "Done: Keycloak $target. The old version is in $old, delete it when all is well."
}

command="${1:-}"
[[ $# -eq 0 ]] || shift
version=""
if [[ "$command" == keycloak ]]; then
	version="${1:-}"
	[[ -n "$version" && "$version" != -* ]] || { usage >&2; exit 2; }
	shift
fi
while [[ $# -gt 0 ]]; do
	case "$1" in
		--add) add+=("${2:?--add needs a name}"); shift ;;
		--yes) yes=true ;;
		-h | --help) usage; exit 0 ;;
		*) echo "unknown option: $1" >&2; exit 2 ;;
	esac
	shift
done

case "$command" in
	check | extensions | keycloak)
		for tool in curl jq tar sha256sum; do command -v "$tool" >/dev/null || die "$tool is required"; done
		[[ "$command" == check || $EUID -eq 0 ]] || die "run as root"
		;;&
	check) check ;;
	extensions) update_extensions ;;
	keycloak) upgrade_keycloak "$version" ;;
	-h | --help) usage ;;
	*) usage >&2; exit 2 ;;
esac
