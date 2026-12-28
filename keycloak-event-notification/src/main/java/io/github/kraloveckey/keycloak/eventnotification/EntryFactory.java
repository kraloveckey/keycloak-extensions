package io.github.kraloveckey.keycloak.eventnotification;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import org.keycloak.events.Details;
import org.keycloak.events.Event;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.AuthDetails;
import org.keycloak.events.admin.OperationType;
import org.keycloak.models.ClientModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.storage.UserStoragePrivateUtil;

/** Turns events, which only hold IDs, into lines a person can read. Remembers names for the length of one e-mail. */
class EntryFactory {

	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

	private final KeycloakSession session;
	private final RealmModel realm;
	private final Settings settings;
	private final Map<String, String> names = new HashMap<>();

	EntryFactory(KeycloakSession session, RealmModel realm, Settings settings) {
		this.session = session;
		this.realm = realm;
		this.settings = settings;
	}

	/** @return {@code null} if the settings leave this event out */
	Entry of(AdminEvent event) {
		String type = Objects.requireNonNullElse(event.getResourceTypeAsString(), "UNKNOWN");
		if (settings.ignoredResources().contains(type)) {
			return null;
		}
		AuthDetails auth = event.getAuthDetails();
		RealmModel actorRealm = auth.getRealmId() == null ? null : session.realms().getRealm(auth.getRealmId());
		String username = auth.getUserId() == null ? null : user(actorRealm, auth.getUserId());
		String client = auth.getClientId() == null ? null : client(actorRealm, auth.getClientId());
		String source = event.getDetails() == null ? null : event.getDetails().get("source");
		if (ignored(username) || ignored(client) || ignored(source)) {
			return null;
		}
		String actor = username == null ? Objects.requireNonNullElse(source, "Keycloak")
				: username + (client == null ? "" : " (" + client + ")")
						+ (actorRealm == null || actorRealm.getId().equals(realm.getId()) ? "" : ", realm " + actorRealm.getName());

		Representation data = Representation.of(event.getRepresentation());
		boolean grantsUrgentRole = event.getOperationType() == OperationType.CREATE && type.endsWith("ROLE_MAPPING")
				&& data.names().stream().anyMatch(settings.urgentRoles()::contains);
		// an ACTION on a component is e.g. "sync all users", it changes no settings
		boolean urgentResource = event.getOperationType() != OperationType.ACTION
				&& settings.urgentResources().contains(type);
		String target = target(event.getResourcePath());
		String changed = String.join(", ", data.names());
		return new Entry(event.getTime(), time(event.getTime()), event.getOperationType() + " " + type,
				changed.isEmpty() || target.endsWith(" " + changed) || target.endsWith("/" + changed) ? target : target + ": " + shorten(changed), actor,
				Objects.requireNonNullElse(auth.getIpAddress(), ""),
				(event.getError() == null ? "" : "error: " + event.getError() + " ")
						+ (settings.showDetails() && data.text() != null ? data.text() : ""),
				grantsUrgentRole || urgentResource);
	}

	Entry of(Event event) {
		Map<String, String> details = Objects.requireNonNullElse(event.getDetails(), Map.of());
		String username = event.getUserId() == null ? null : user(realm, event.getUserId());
		if (username == null || username.equals(event.getUserId())) {
			username = details.getOrDefault(Details.USERNAME, Objects.requireNonNullElse(username, "?"));
		}
		return new Entry(event.getTime(), time(event.getTime()), event.getType().name(),
				event.getClientId() == null ? "" : "client " + shorten(event.getClientId()), shorten(username),
				Objects.requireNonNullElse(event.getIpAddress(), ""), event.getError() == null ? "" : event.getError(),
				false);
	}

	private boolean ignored(String name) {
		return name != null && settings.ignoredActors().contains(name.toLowerCase(Locale.ROOT));
	}

	private String time(long millis) {
		return TIME.format(Instant.ofEpochMilli(millis).atZone(settings.zone()));
	}

	/** {@code users/<id>/role-mappings/realm} becomes {@code user jdoe, role-mappings/realm}. */
	private String target(String path) {
		if (path == null || path.isEmpty()) {
			return "realm " + realm.getName();
		}
		String[] parts = path.split("/", 3);
		if (parts.length < 2) {
			return path;
		}
		String name = switch (parts[0]) {
			case "users" -> "user " + user(realm, parts[1]);
			case "clients" -> "client " + client(realm, parts[1]);
			case "groups" -> "group " + name("group", parts[1], () -> {
				GroupModel group = realm.getGroupById(parts[1]);
				return group == null ? null : KeycloakModelUtils.buildGroupPath(group);
			});
			case "roles" -> "role " + parts[1];
			case "roles-by-id" -> "role " + name("role", parts[1], () -> {
				RoleModel role = realm.getRoleById(parts[1]);
				return role == null ? null : role.getName();
			});
			case "components" -> "component " + name("component", parts[1], () -> {
				var component = realm.getComponent(parts[1]);
				return component == null ? null
						: Objects.requireNonNullElse(component.getName(), component.getProviderId());
			});
			default -> null;
		};
		if (name == null) {
			return path;
		}
		return parts.length < 3 ? name : name + ", " + rest(parts[2]);
	}

	/** What follows {@code users/<id>/}: names for {@code groups/<id>} and {@code role-mappings/clients/<id>}. */
	private String rest(String rest) {
		String clientRoles = "role-mappings/clients/";
		if (rest.startsWith(clientRoles)) {
			return "roles of client " + client(realm, rest.substring(clientRoles.length()));
		}
		if (!rest.startsWith("groups/")) {
			return rest;
		}
		String id = rest.substring("groups/".length());
		return "group " + name("group", id, () -> {
			GroupModel group = realm.getGroupById(id);
			return group == null ? null : KeycloakModelUtils.buildGroupPath(group);
		});
	}

	/** From the local storage: a notification must not ask LDAP, let alone delete a user who is gone from it. */
	private String user(RealmModel realm, String id) {
		return realm == null ? id : name("user", id, () -> {
			UserModel user = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, id);
			return user == null ? null : user.getUsername();
		});
	}

	private String client(RealmModel realm, String id) {
		return realm == null ? id : name("client", id, () -> {
			ClientModel client = realm.getClientById(id);
			return client == null ? null : client.getClientId();
		});
	}

	private String name(String kind, String id, Supplier<String> lookup) {
		return names.computeIfAbsent(kind + " " + id, key -> Objects.requireNonNullElse(lookup.get(), id));
	}

	private static String shorten(String text) {
		return text.length() <= 300 ? text : text.substring(0, 300) + " ...";
	}

	static List<String> summary(List<Entry> entries) {
		Map<String, Integer> counts = new HashMap<>();
		entries.forEach(entry -> counts.merge(entry.getAction() + " - " + entry.getActor(), 1, Integer::sum));
		return counts.entrySet().stream()
				.sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
				.limit(20)
				.map(count -> count.getValue() + " x " + count.getKey()).toList();
	}
}
