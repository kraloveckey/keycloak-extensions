# keycloak-extensions

Extensions for Keycloak. Every extension is a separate jar: install only the ones you need.

## Extensions

| Extension | What it does |
|-----------|--------------|
| [keycloak-impersonation](keycloak-impersonation/README.md) | Impersonation that works from the administrator's own browser and with a separate admin hostname. The admin console's "Impersonate" button keeps working, the user's session opens in the same browser. |
| [keycloak-access-policy](keycloak-access-policy/README.md) | One JSON policy per realm that decides who may sign in to which client: by realm roles, client roles (of any client) and groups, including subgroups. Checked on every sign-in, SSO included. |
| [keycloak-login-notification](keycloak-login-notification/README.md) | E-mails users about a sign-in after a long absence and/or from an IP address they have not used recently. Works with read-only LDAP, never blocks a sign-in. |
| [keycloak-idp-link-by-attribute](keycloak-idp-link-by-attribute/README.md) | First sign-in through Google or another identity provider: links the provider account to the existing user whose custom attribute (e.g. `workEmail`) equals the provider's e-mail. Clear error pages for not found, duplicates, disabled and already linked users. |
| [keycloak-ldap-relink](keycloak-ldap-relink/README.md) | Links an existing user to the LDAP entry with the same username, keeping the user's ID, roles and groups. For people who come back after their LDAP account was deleted: replaces the link to the deleted entry, or links a local placeholder. Admin console tab, REST endpoint and script, each with a preview. |
| [keycloak-google-workspace](keycloak-google-workspace/README.md) | Periodic sync of Google Workspace groups, nested groups included, to Keycloak groups, and of Google identity provider links to users. Set up under "User federation" like LDAP, with a dry run and a safeguard against mass removals. |
| [keycloak-user-cleanup](keycloak-user-cleanup/README.md) | Takes roles, groups and identity provider links away from disabled users, except the realm's defaults. Periodically or by hand, with a dry run, a limit per run and a record of what was removed. |
| [keycloak-event-notification](keycloak-event-notification/README.md) | E-mails administrators about admin events and selected user events: names instead of IDs, batches, urgent changes at once, secrets masked, nothing lost while the mail server is down. |
| [keycloak-group-rules](keycloak-group-rules/README.md) | Puts users into groups by rules such as "from LDAP and not in /Contractors" or "department is Sales*". Periodically or by hand, with a dry run and a safeguard against mass removals. |

[scripts/update-keycloak.sh](scripts/update-keycloak.sh) upgrades Keycloak and the extensions on a server, see
[Update](#update).

Each README describes what the extension does, how to set it up and how to troubleshoot it.

## Compatibility

Keycloak 26.7 or newer. The extensions use Keycloak's internal SPIs, so take the jar built for **your** Keycloak
version: [Releases](#releases) has a build, tested against that version, for every Keycloak release since the
extensions exist. Building for any other version is one Maven flag (see [Build](#build)).

## Releases

The repository's **Releases** page has one release per Keycloak version, with one jar per extension:

```
keycloak-impersonation-<version>-kc<Keycloak version>.jar         e.g. keycloak-impersonation-0.2.1-kc26.8.0.jar
keycloak-access-policy-<version>-kc<Keycloak version>.jar
keycloak-login-notification-<version>-kc<Keycloak version>.jar
keycloak-idp-link-by-attribute-<version>-kc<Keycloak version>.jar
keycloak-ldap-relink-<version>-kc<Keycloak version>.jar
keycloak-google-workspace-<version>-kc<Keycloak version>.jar
keycloak-user-cleanup-<version>-kc<Keycloak version>.jar
keycloak-event-notification-<version>-kc<Keycloak version>.jar
keycloak-group-rules-<version>-kc<Keycloak version>.jar
```

Take the jars whose `kc` version matches your server.

How releases are produced (`.github/workflows/release.yml`):

- **Every day** the workflow looks up the latest stable Keycloak release. If there is no release of the current
  version for it yet, it compiles all extensions against that Keycloak version, runs the tests (the impersonation
  tests start the matching `quay.io/keycloak/keycloak` image) and publishes the release.
- **On push to `main`** that changes code or a `pom.xml` it does the same. Bump `<version>` in the root `pom.xml`
  to release new code; pushes without a version bump do not create a release (the tag already exists).
- **Manually** (Actions > Release > Run workflow) for any Keycloak version, for example the one in production:
  enter its version, e.g. `26.7.0`, and you get `v<version>-kc26.7.0`.
- If building or testing fails for a new Keycloak version, the workflow opens an issue "Release for Keycloak X
  failed" and stops retrying daily until a fix is pushed; the next successful release closes the issue.

Versions ending in `-SNAPSHOT` are never released. All extensions share the version in the root `pom.xml`.

## Build

JDK 21 or newer. The included `./mvnw` downloads Maven.

```sh
./mvnw clean package -DskipTests                                           # all extensions
./mvnw clean package -DskipTests -Dkeycloak.version=<keycloak-version>     # for your Keycloak version
./mvnw -pl keycloak-access-policy -am clean package -DskipTests            # a single extension
./mvnw clean verify                                                        # with tests
```

Every extension ends up in `<extension>/target/<extension>.jar`. Without `-Dkeycloak.version` the build uses the
version in the root `pom.xml`; use your server's version (`kc.sh --version`) for jars you install. The unit tests need nothing; the impersonation,
ldap-relink, google-workspace, user-cleanup, event-notification and group-rules integration
tests need Docker (Testcontainers).

## Install

1. Copy the jars you need to `/opt/keycloak/providers/` on every Keycloak node. Remove older jars of the same
   extensions first.
2. If Keycloak starts with `--optimized` or runs from a custom image, run `kc.sh build` or rebuild the image.
3. Restart Keycloak. The log shows one `KC-SERVICES0047: <id> (...) is implementing the internal SPI ...` warning
   per installed provider: `impersonation` (twice), `access-policy`, `login-notification`,
   `idp-detect-existing-by-attribute`, `ldap-relink` (twice), `event-notification`. They are expected.
   `google-workspace`, `user-cleanup` and `group-rules` use a public SPI and log none.
4. Set up each extension as its README describes.

`scripts/update-keycloak.sh` does steps 1-3, and Keycloak upgrades, see [Update](#update).

| Symptom                                       | Cause and fix                                                                             |
|-----------------------------------------------|-------------------------------------------------------------------------------------------|
| `error: release version 21 not supported`     | Maven runs on JDK 17 or older. Install JDK 21+ and make it the default.                    |
| `Could not find a valid Docker environment`   | Tests need Docker. Build with `-DskipTests`, start Docker or set `DOCKER_HOST`.            |
| No `KC-SERVICES0047` line for an extension    | The jar is not in `providers/`, or `kc.sh build` was not run for an optimized start.       |
| An authenticator is missing in "Add step"     | Same as above; restart after adding the jar.                                               |

## Update

[scripts/update-keycloak.sh](scripts/update-keycloak.sh) updates an installation made from the Keycloak archive, with a
systemd service. It takes the jars from this repository's releases, so nothing has to be built by hand. Needs `curl`,
`jq`, `tar` and root.

```sh
./update-keycloak.sh check                                         # installed and available versions, changes nothing
./update-keycloak.sh extensions                                    # newest jars for the installed Keycloak
./update-keycloak.sh extensions --add keycloak-google-workspace    # and install one more
./update-keycloak.sh keycloak latest                               # upgrade Keycloak and the extensions
```

It shows what it is going to do and asks; `--yes` skips the question. `keycloak` works in this order:

1. Refuses to go on if there is no release of the installed extensions for the new Keycloak version.
2. Downloads Keycloak and the jars, checks their SHA-256, copies `conf`, `providers`, `themes` and `ssl` from the
   installed version, replaces the jars and runs `kc.sh build`. Keycloak keeps running.
3. Stops Keycloak, runs `BACKUP_CMD`, renames the directories and starts the new version. The old one stays next to it
   as `keycloak-<version>-old`.

`extensions` stops Keycloak while `kc.sh build` runs and puts the old jars back if the build fails.

Settings are environment variables or a file named by `UPDATE_CONFIG`; `--help` lists them. Example:

```sh
KC_HOME=/opt/keycloak
PROXY_SERVICE=nginx
KC_CHECK_URL=https://127.0.0.1:8443/
BACKUP_CMD='runuser -u postgres -- pg_dump -Fc keycloak > /var/backups/keycloak/keycloak-$(date +%F-%H%M).dump &&
  ls -1t /var/backups/keycloak/keycloak-*.dump | tail -n +6 | xargs -r rm --'
```

This `BACKUP_CMD` keeps the five newest dumps; the script itself never deletes backups or old installations. Dumps contain
password hashes and client secrets, so create the directory for root only: `install -d -m 700 /var/backups/keycloak`.

`KC_CHECK_URL` has to be a page that the running Keycloak answers, with the port and `http-relative-path` of your
`keycloak.conf`; the script refuses to start if it does not. While Keycloak starts it answers with 503, which counts as
"not yet".

A new Keycloak version migrates the database when it starts, so going back needs that backup, not only the old
directory. Jars from elsewhere are copied unchanged; check yourself that they support the new version. On a cluster, stop
all nodes first when the Keycloak upgrading guide asks for it.

Changes made in `bin/kc.sh` are lost with every upgrade. `kc.sh` reads the same settings from the environment, so set them
once with `systemctl edit keycloak`:

```ini
[Service]
Environment="JAVA_OPTS_KC_HEAP=-Xms512m -Xmx4096m"
Environment="JAVA_OPTS_APPEND=-XX:MaxMetaspaceSize=1024m"
```

## Try it locally

`dev/` starts Keycloak with all extensions, a separate admin hostname and nginx (another Keycloak version:
`KEYCLOAK_VERSION=<keycloak-version> docker compose ...`):

```sh
./mvnw clean package -DskipTests
echo '127.0.0.1 auth.localhost admin.auth.localhost' | sudo tee -a /etc/hosts
docker compose -f dev/docker-compose.yml up
```

Admin console: `http://admin.auth.localhost:8080` (`admin`/`admin`); realm pages: `http://auth.localhost:8080`.

## Repository layout

```
pom.xml                         parent: Keycloak version, JDK, dependency and plugin versions, module list
keycloak-<extension>/           one Maven module per extension, with its own README
scripts/                        update of Keycloak and the extensions on a server
dev/                            docker compose + nginx for local testing
.github/                        CI, releases for every Keycloak version, Dependabot
```

## Background

- The idea of link-based impersonation comes from
  [twobiers/keycloak-impersonation-action-token](https://github.com/twobiers/keycloak-impersonation-action-token);
  keycloak-impersonation redeems the link on its own endpoint, so it behaves like Keycloak's built-in
  impersonation, including from the administrator's own browser.
- The ideas of keycloak-access-policy and keycloak-login-notification come from
  [thomasdarimont/keycloak-extension-playground](https://github.com/thomasdarimont/keycloak-extension-playground).
  Both are written anew: client roles of any client and groups in the policy, fail-closed on an
  invalid policy, e-mails from Keycloak's e-mail theme, state kept out of read-only LDAP.

## License

[MIT](LICENSE)

`mvnw`, `mvnw.cmd` and `.mvn/wrapper/` are the Apache Maven Wrapper, distributed under the Apache License 2.0 as
stated in their headers.
