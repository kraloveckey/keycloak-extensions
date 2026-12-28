package io.github.kraloveckey.keycloak.googleworkspace;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.Testcontainers;
import org.testcontainers.images.builder.Transferable;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import dasniko.testcontainers.keycloak.KeycloakContainer;

/**
 * Runs both sync providers in a real Keycloak against {@link FakeGoogle} in the test JVM, triggered like the admin
 * console's "Sync all users". Every test gets a new realm.
 * <p>
 * {@code -Dgoogleworkspace.it.keycloak=http://localhost:8080} uses a running Keycloak (admin/admin in master, the jar
 * installed) instead of a container. It needs these server options:
 * {@code --spi-storage--google-group-sync--api-url=http://localhost:18080
 * --spi-storage--google-idp-link-sync--api-url=http://localhost:18080}
 */
public class GoogleWorkspaceSyncTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final HttpClient HTTP = HttpClient.newHttpClient();
	private static final String REALM = "gws";

	private static FakeGoogle google;
	private static KeycloakContainer keycloak;
	private static String base;
	private static String keyFile;
	private static String bearer;
	private static long loggedInAt;

	private String realmId;

	@BeforeAll
	static void start() throws Exception {
		String external = System.getProperty("googleworkspace.it.keycloak");
		if (external != null) {
			google = new FakeGoogle(18080);
			base = external;
			Path file = Files.createTempFile("google-key", ".json");
			Files.writeString(file, google.keyFile("localhost"));
			keyFile = file.toString();
			return;
		}
		google = new FakeGoogle(0);
		Testcontainers.exposeHostPorts(google.port());
		String host = "host.testcontainers.internal";
		String api = "http://" + host + ":" + google.port();
		keyFile = "/opt/keycloak/conf/google-key.json";
		keycloak = new KeycloakContainer("quay.io/keycloak/keycloak:" + System.getProperty("keycloak.version", "26.7.0"))
				.withDefaultProviderClasses()
				.withEnv("KC_SPI_STORAGE__GOOGLE_GROUP_SYNC__API_URL", api)
				.withEnv("KC_SPI_STORAGE__GOOGLE_IDP_LINK_SYNC__API_URL", api)
				.withCopyToContainer(Transferable.of(google.keyFile(host)), keyFile);
		keycloak.start();
		base = keycloak.getAuthServerUrl().replaceAll("/$", "");
	}

	@AfterAll
	static void stop() {
		if (keycloak != null) {
			keycloak.stop();
		}
		google.stop();
	}

	@BeforeEach
	void newRealm() throws Exception {
		google.users.clear();
		google.groups.clear();
		google.renamed.clear();
		google.rateLimited.set(0);
		google.brokenGroup = null;
		call("DELETE", "/admin/realms/" + REALM, null);
		realmId = realm(REALM);
		for (int i = 1; i <= 7; i++) {
			google.user("10" + i, "user" + i + "@example.com");
		}
	}

	@Test
	public void syncsNestedGroupsAcrossPages() throws Exception {
		Map<String, String> ids = linkedUsers(REALM, 1, 5);
		String group = group("Staff");
		google.group("inner@example.com", "user3@example.com", "user4@example.com", "user7@example.com");
		google.group("middle@example.com", "inner@example.com", "user2@example.com");
		google.group("staff@example.com", "middle@example.com", "user1@example.com");
		join(ids.get("user5"), group);
		String sync = groupSync(Map.of("groupMappings", List.of("staff@example.com = /Staff")));

		JsonNode dry = sync(sync);
		assertTrue(dry.get("ignored").asBoolean());
		assertTrue(dry.get("status").asText().startsWith("Dry run, nothing was changed. Would be: 4 added, 0 updated, 1 removed"),
				dry.toString());
		assertEquals("[user5]", members(group));

		apply(sync);
		google.rateLimited.set(1);
		JsonNode real = sync(sync);
		assertFalse(real.get("ignored").asBoolean(), real.toString());
		assertEquals(4, real.get("added").asInt());
		assertEquals(1, real.get("removed").asInt());
		assertEquals("[user1, user2, user3, user4]", members(group));

		// nothing left to do; a suspended account loses its membership; a group may shrink to one member
		assertEquals(0, sync(sync).get("added").asInt());
		google.users.get("user4@example.com").put("suspended", true);
		google.group("middle@example.com", "inner@example.com");
		google.group("inner@example.com", "user4@example.com");
		assertEquals(3, sync(sync).get("removed").asInt());
		assertEquals("[user1]", members(group));
	}

	@Test
	public void removesNobodyWhenGoogleFailsOrTooManyWouldGo() throws Exception {
		Map<String, String> ids = linkedUsers(REALM, 1, 7);
		String group = group("Staff");
		for (String id : ids.values()) {
			join(id, group);
		}
		String sync = groupSync(Map.of("groupMappings", List.of("staff@example.com = /Staff")));
		apply(sync);

		problem(sync(sync), "could not be read, nobody was removed");
		google.group("staff@example.com", "user1@example.com", "user2@example.com", "user3@example.com");
		google.brokenGroup = "staff@example.com";
		problem(sync(sync), "Broken page");
		google.brokenGroup = null;
		google.group("staff@example.com");
		problem(sync(sync), "7 members are no longer in the Google group");
		google.group("staff@example.com", "*");
		problem(sync(sync), "all users of the organization");
		assertEquals(7, json("/admin/realms/" + REALM + "/groups/" + group + "/members").size());

		google.group("staff@example.com", "user1@example.com", "user2@example.com");
		assertEquals(5, sync(sync).get("removed").asInt());
		assertEquals("[user1, user2]", members(group));
	}

	@Test
	public void approvalAllowsOneLargeRemoval() throws Exception {
		Map<String, String> ids = linkedUsers(REALM, 1, 7);
		String group = group("Staff");
		for (String id : ids.values()) {
			join(id, group);
		}
		google.group("staff@example.com", "user1@example.com");
		String sync = groupSync(Map.of("groupMappings", List.of("staff@example.com = /Staff"),
				"approvedRemovals", List.of("/Staff", "/Other")));
		assertEquals(6, sync(sync).get("removed").asInt());
		apply(sync);
		assertEquals(6, sync(sync).get("removed").asInt());
		assertEquals("[user1]", members(group));
		assertEquals("[\"/Other\"]", json("/admin/realms/" + REALM + "/components/" + sync).get("config")
				.get("approvedRemovals").toString());

		for (String id : ids.values()) {
			join(id, group);
		}
		problem(sync(sync), "6 members are no longer in the Google group");
	}

	@Test
	public void disabledUsersAreNotAdded() throws Exception {
		Map<String, String> ids = linkedUsers(REALM, 1, 3);
		String group = group("Staff");
		join(ids.get("user2"), group);
		for (String user : List.of("user1", "user2")) {
			expect(204, call("PUT", "/admin/realms/" + REALM + "/users/" + ids.get(user), Map.of("enabled", false)));
		}
		google.group("staff@example.com", "user1@example.com", "user2@example.com", "user3@example.com");
		String sync = groupSync(Map.of("groupMappings", List.of("staff@example.com = /Staff")));
		apply(sync);
		assertEquals(1, sync(sync).get("added").asInt());
		assertEquals("[user2, user3]", members(group));
	}

	@Test
	public void changesAreAdminEvents() throws Exception {
		expect(204, call("PUT", "/admin/realms/" + REALM, Map.of("adminEventsEnabled", true, "adminEventsDetailsEnabled", true)));
		Map<String, String> ids = linkedUsers(REALM, 1, 2);
		String unlinked = user(REALM, "three", "user3@example.com", Map.of());
		String group = group("Staff");
		join(ids.get("user2"), group);
		google.group("staff@example.com", "user1@example.com");
		String groups = groupSync(Map.of("groupMappings", List.of("staff@example.com = /Staff")));
		String links = provider("google-idp-link-sync", Map.of("useEmail", List.of("true"), "onlyFederatedUsers",
				List.of("false")));
		String events = "/admin/realms/" + REALM + "/admin-events";
		sync(groups);
		sync(links);
		apply(groups);
		apply(links);
		expect(204, call("DELETE", events, null));
		sync(groups);
		sync(links);

		Map<String, JsonNode> found = new HashMap<>();
		json(events + "?max=100").forEach(event -> found.put(event.get("operationType").asText() + " "
				+ event.get("resourcePath").asText(), event));
		String base = "users/" + ids.get("user1") + "/groups/" + group;
		assertTrue(found.containsKey("CREATE " + base), found.keySet().toString());
		assertTrue(found.get("CREATE " + base).get("representation").asText().contains("\"/Staff\""));
		assertEquals("google-group-sync", found.get("CREATE " + base).get("details").get("source").asText());
		assertTrue(found.containsKey("DELETE users/" + ids.get("user2") + "/groups/" + group), found.keySet().toString());
		assertTrue(found.containsKey("CREATE users/" + unlinked + "/federated-identity/google"), found.keySet().toString());
	}

	@Test
	public void ruleCreatesGroupsAndFollowsAChangeOfAddress() throws Exception {
		linkedUsers(REALM, 1, 3);
		String mapped = group("Mapped");
		String parent = group("Google");
		google.group("kc-mapped@example.com", "user1@example.com");
		google.group("kc-dev@example.com", "user1@example.com", "user2@example.com");
		google.group("kc-taken@example.com", "user1@example.com");
		google.group("other@example.com", "user3@example.com");
		expect(201, call("POST", "/admin/realms/" + REALM + "/groups/" + parent + "/children", Map.of("name", "kc-taken")));
		String sync = groupSync(Map.of("groupMappings", List.of("kc-mapped@example.com = /Mapped"),
				"groupPattern", List.of("kc-.*@example\\.com"), "groupParent", List.of("/Google")));

		sync(sync);
		assertEquals("[kc-taken]", children(parent));
		apply(sync);
		JsonNode result = sync(sync);
		problem(result, "/Google/kc-taken, which exists already");
		assertEquals(3, result.get("added").asInt());
		assertEquals("[kc-dev, kc-taken]", children(parent));
		assertEquals("[user1]", members(mapped));
		String dev = child(parent, "kc-dev");
		assertEquals("[user1, user2]", members(dev));

		google.groups.remove("kc-taken@example.com");
		google.groups.remove("kc-dev@example.com");
		google.group("kc-engineering@example.com", "user1@example.com", "user2@example.com", "user3@example.com");
		google.renamed.put("kc-engineering@example.com", "id-kc-dev@example.com");
		assertEquals(1, sync(sync).get("added").asInt());
		assertEquals("[user1, user2, user3]", members(dev));

		google.groups.remove("kc-engineering@example.com");
		problem(sync(sync), "/Google/kc-dev no longer exists");
		assertEquals("[user1, user2, user3]", members(dev));
	}

	@Test
	public void keepsMembersWithoutLinkAndIgnoresOtherRealms() throws Exception {
		call("DELETE", "/admin/realms/gws-other", null);
		realm("gws-other");
		linkedUsers("gws-other", 1, 2);
		Map<String, String> ids = linkedUsers(REALM, 2, 2);
		String group = group("Staff");
		String unlinked = user(REALM, "unlinked", "elsewhere@example.net", Map.of("gmail", List.of("User1@example.com")));
		String stranger = user(REALM, "stranger", "stranger@example.net", Map.of());
		join(unlinked, group);
		join(stranger, group);
		google.group("staff@example.com", "user1@example.com", "user2@example.com");
		String sync = groupSync(Map.of("groupMappings", List.of("staff@example.com = /Staff"),
				"mailAttribute", List.of("gmail")));
		apply(sync);

		JsonNode result = sync(sync);
		assertEquals("1 0 1", result.get("added").asInt() + " " + result.get("failed").asInt() + " "
				+ result.get("removed").asInt(), result.toString());
		assertEquals("[unlinked, user2]", members(group));
		assertEquals(1, ids.size());
		call("DELETE", "/admin/realms/gws-other", null);
	}

	@Test
	public void linksUsersByAttributeThenEmail() throws Exception {
		google.user("201", "ann@example.com", "a.smith@example.com");
		String byAttribute = user(REALM, "ann", "ann@corp.example", Map.of("gmail", List.of("A.Smith@example.com")));
		String byEmail = user(REALM, "one", "user1@example.com", Map.of());
		String wrong = user(REALM, "two", "two@corp.example", Map.of("gmail", List.of("user2@example.com")));
		link(REALM, wrong, "999", "old@example.com");
		String unknown = user(REALM, "gone", "gone@corp.example", Map.of("gmail", List.of("gone@example.com")));
		link(REALM, unknown, "998", "gone@example.com");
		String twin1 = user(REALM, "twin1", "t1@corp.example", Map.of("gmail", List.of("user3@example.com")));
		String twin2 = user(REALM, "twin2", "user3@example.com", Map.of());
		String sync = provider("google-idp-link-sync", Map.of("mailAttribute", List.of("gmail"), "useEmail",
				List.of("true"), "onlyFederatedUsers", List.of("false"), "replaceLinks", List.of("true")));

		assertTrue(sync(sync).get("status").asText().contains("Would be: 2 added, 1 updated"));
		assertEquals("-", linkOf(byAttribute));

		apply(sync);
		JsonNode result = sync(sync);
		problem(result, "twin1: Google account user3@example.com matches several users");
		assertEquals(2, result.get("added").asInt());
		assertEquals(1, result.get("updated").asInt());
		assertEquals("201 ann@example.com", linkOf(byAttribute));
		assertEquals("101 user1@example.com", linkOf(byEmail));
		assertEquals("102 user2@example.com", linkOf(wrong));
		assertEquals("998 gone@example.com", linkOf(unknown));
		assertEquals("-", linkOf(twin1));
		assertEquals("-", linkOf(twin2));

		JsonNode again = sync(sync);
		assertEquals(0, again.get("added").asInt() + again.get("updated").asInt());
	}

	@Test
	public void localUsersAreLeftOutByDefault() throws Exception {
		String local = user(REALM, "one", "user1@example.com", Map.of());
		String sync = provider("google-idp-link-sync", Map.of("useEmail", List.of("true"), "onlyFederatedUsers",
				List.of("true")));
		apply(sync);
		assertEquals(0, sync(sync).get("added").asInt());
		assertEquals("-", linkOf(local));
	}

	@Test
	public void reportsWrongSettings() throws Exception {
		assertTrue(create("google-group-sync", Map.of("groupMappings", List.of("staff = /Staff"))).body()
				.contains("Group mapping 'staff = /Staff' is not of the form"));
		assertTrue(create("google-group-sync", Map.of("groupPattern", List.of("(("), "groupParent", List.of("/Google")))
				.body().contains("not a valid regular expression"));
		assertTrue(create("google-group-sync", Map.of("serviceAccountKeyFile", List.of("/etc/passwd"))).body()
				.contains("cannot be read as JSON"));

		google.group("staff@example.com");
		String missingGroup = groupSync(Map.of("groupMappings", List.of("staff@example.com = /Typo")));
		problem(sync(missingGroup), "Keycloak group /Typo does not exist");
		group("Typo");
		String notDelegated = groupSync(Map.of("groupMappings", List.of("staff@example.com = /Typo"),
				"delegatedAdmin", List.of("nobody@example.com")));
		problem(sync(notDelegated), "unauthorized_client");
	}

	private static void problem(JsonNode result, String text) {
		assertTrue(result.get("ignored").asBoolean() && result.get("status").asText().contains(text), result.toString());
	}

	private static String realm(String name) throws Exception {
		expect(201, call("POST", "/admin/realms", Map.of("realm", name, "enabled", true)));
		// the attribute is not part of the user profile
		JsonNode profile = json("/admin/realms/" + name + "/users/profile");
		((ObjectNode) profile).put("unmanagedAttributePolicy", "ENABLED");
		expect(200, call("PUT", "/admin/realms/" + name + "/users/profile", profile));
		expect(201, call("POST", "/admin/realms/" + name + "/identity-provider/instances", Map.of("alias", "google",
				"providerId", "google", "config", Map.of("clientId", "x", "clientSecret", "y"))));
		return json("/admin/realms/" + name).get("id").asText();
	}

	/** user{from} to user{to}, linked to the Google accounts of the same name. */
	private static Map<String, String> linkedUsers(String realm, int from, int to) throws Exception {
		Map<String, String> ids = new HashMap<>();
		for (int i = from; i <= to; i++) {
			String id = user(realm, "user" + i, "user" + i + "@corp.example", Map.of());
			link(realm, id, "10" + i, "user" + i + "@example.com");
			ids.put("user" + i, id);
		}
		return ids;
	}

	private static String user(String realm, String username, String email, Map<String, List<String>> attributes)
			throws Exception {
		return created(call("POST", "/admin/realms/" + realm + "/users", Map.of("username", username, "email", email,
				"enabled", true, "attributes", attributes)));
	}

	private static void link(String realm, String userId, String googleId, String address) throws Exception {
		expect(204, call("POST", "/admin/realms/" + realm + "/users/" + userId + "/federated-identity/google",
				Map.of("identityProvider", "google", "userId", googleId, "userName", address)));
	}

	private static String linkOf(String userId) throws Exception {
		JsonNode links = json("/admin/realms/" + REALM + "/users/" + userId + "/federated-identity");
		return links.isEmpty() ? "-" : links.get(0).get("userId").asText() + " " + links.get(0).get("userName").asText();
	}

	private static String group(String name) throws Exception {
		return created(call("POST", "/admin/realms/" + REALM + "/groups", Map.of("name", name)));
	}

	private static void join(String userId, String groupId) throws Exception {
		expect(204, call("PUT", "/admin/realms/" + REALM + "/users/" + userId + "/groups/" + groupId, null));
	}

	private static String members(String groupId) throws Exception {
		return names(json("/admin/realms/" + REALM + "/groups/" + groupId + "/members"), "username");
	}

	private static String children(String groupId) throws Exception {
		return names(json("/admin/realms/" + REALM + "/groups/" + groupId + "/children"), "name");
	}

	private static String child(String groupId, String name) throws Exception {
		for (JsonNode child : json("/admin/realms/" + REALM + "/groups/" + groupId + "/children")) {
			if (name.equals(child.get("name").asText())) {
				return child.get("id").asText();
			}
		}
		throw new AssertionError(name + " not found");
	}

	private static String names(JsonNode items, String field) {
		TreeSet<String> names = new TreeSet<>();
		items.forEach(item -> names.add(item.get(field).asText()));
		return names.toString();
	}

	private String groupSync(Map<String, List<String>> config) throws Exception {
		return provider("google-group-sync", config);
	}

	private String provider(String type, Map<String, List<String>> config) throws Exception {
		return created(create(type, config));
	}

	/** In dry run mode, like a provider created in the admin console with the defaults. */
	private HttpResponse<String> create(String type, Map<String, List<String>> config) throws Exception {
		Map<String, List<String>> all = new HashMap<>(Map.of("serviceAccountKeyFile", List.of(keyFile),
				"delegatedAdmin", List.of(FakeGoogle.ADMIN), "identityProvider", List.of("google"),
				"dryRun", List.of("true"), "enabled", List.of("true")));
		all.putAll(config);
		return call("POST", "/admin/realms/" + REALM + "/components", Map.of("name", type, "providerId", type,
				"providerType", "org.keycloak.storage.UserStorageProvider", "parentId", realmId, "config", all));
	}

	/** Turns the dry run off. */
	private static void apply(String providerId) throws Exception {
		JsonNode component = json("/admin/realms/" + REALM + "/components/" + providerId);
		((ObjectNode) component.get("config")).putArray("dryRun").add("false");
		expect(204, call("PUT", "/admin/realms/" + REALM + "/components/" + providerId, component));
	}

	private static JsonNode sync(String providerId) throws Exception {
		HttpResponse<String> response = call("POST",
				"/admin/realms/" + REALM + "/user-storage/" + providerId + "/sync?action=triggerFullSync", null);
		expect(200, response);
		return JSON.readTree(response.body());
	}

	private static String created(HttpResponse<String> response) {
		expect(201, response);
		String location = response.headers().firstValue("Location").orElseThrow();
		return location.substring(location.lastIndexOf('/') + 1);
	}

	private static JsonNode json(String path) throws Exception {
		HttpResponse<String> response = call("GET", path, null);
		expect(200, response);
		return JSON.readTree(response.body());
	}

	private static HttpResponse<String> call(String method, String path, Object body) throws Exception {
		if (System.currentTimeMillis() - loggedInAt > 40_000) {
			login(); // access tokens of the master realm live 60 s
		}
		return HTTP.send(HttpRequest.newBuilder(URI.create(base + path))
				.header("Authorization", bearer).header("Content-Type", "application/json")
				.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
						: HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
				.build(), HttpResponse.BodyHandlers.ofString());
	}

	private static void login() throws Exception {
		List<String> form = new ArrayList<>();
		Map.of("grant_type", "password", "client_id", "admin-cli",
				"username", keycloak == null ? "admin" : keycloak.getAdminUsername(),
				"password", keycloak == null ? "admin" : keycloak.getAdminPassword())
				.forEach((name, value) -> form.add(name + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8)));
		HttpResponse<String> response = HTTP.send(HttpRequest
				.newBuilder(URI.create(base + "/realms/master/protocol/openid-connect/token"))
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString(String.join("&", form))).build(),
				HttpResponse.BodyHandlers.ofString());
		expect(200, response);
		bearer = "Bearer " + JSON.readTree(response.body()).get("access_token").asText();
		loggedInAt = System.currentTimeMillis();
	}

	private static void expect(int status, HttpResponse<String> response) {
		assertEquals(status, response.statusCode(),
				response.request().method() + " " + response.uri() + ": " + response.body());
	}
}
