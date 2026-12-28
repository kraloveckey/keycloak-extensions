package io.github.kraloveckey.keycloak.usercleanup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import dasniko.testcontainers.keycloak.KeycloakContainer;

/**
 * Runs the cleanup in a real Keycloak, triggered like the admin console's "Sync all users". Every test gets a new realm.
 * <p>
 * {@code -Dusercleanup.it.keycloak=http://localhost:8080} uses a running Keycloak (admin/admin in master, the jar
 * installed) instead of a container.
 */
public class UserCleanupTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final HttpClient HTTP = HttpClient.newHttpClient();
	private static final String REALM = "cleanup";
	private static final String ADMIN = "/admin/realms/" + REALM;

	private static KeycloakContainer keycloak;
	private static String base = System.getProperty("usercleanup.it.keycloak");
	private static String bearer;
	private static long loggedInAt;

	private String realmId;
	private String clientId;
	private String staff;
	private String everybody;

	@BeforeAll
	static void start() {
		if (base == null) {
			keycloak = new KeycloakContainer("quay.io/keycloak/keycloak:" + System.getProperty("keycloak.version", "26.7.0"))
					.withDefaultProviderClasses();
			keycloak.start();
			base = keycloak.getAuthServerUrl().replaceAll("/$", "");
		}
	}

	@AfterAll
	static void stop() {
		if (keycloak != null) {
			keycloak.stop();
		}
	}

	@BeforeEach
	void newRealm() throws Exception {
		call("DELETE", ADMIN, null);
		expect(201, call("POST", "/admin/realms", Map.of("realm", REALM, "enabled", true, "adminEventsEnabled", true,
				"adminEventsDetailsEnabled", true)));
		realmId = json(ADMIN).get("id").asText();
		expect(201, call("POST", ADMIN + "/identity-provider/instances", Map.of("alias", "google", "providerId", "google",
				"config", Map.of("clientId", "x", "clientSecret", "y"))));
		expect(201, call("POST", ADMIN + "/roles", Map.of("name", "auditor")));
		clientId = created(call("POST", ADMIN + "/clients", Map.of("clientId", "app")));
		expect(201, call("POST", ADMIN + "/clients/" + clientId + "/roles", Map.of("name", "editor")));
		staff = created(call("POST", ADMIN + "/groups", Map.of("name", "Staff")));
		everybody = created(call("POST", ADMIN + "/groups", Map.of("name", "Everybody")));
		expect(204, call("PUT", ADMIN + "/default-groups/" + everybody, null));
	}

	@Test
	public void removesEverythingButTheDefaults() throws Exception {
		String gone = user("gone", false);
		String active = user("active", true);
		String cleanup = cleanup(Map.of());

		JsonNode dry = sync(cleanup);
		assertTrue(dry.get("ignored").asBoolean());
		assertTrue(dry.get("status").asText().contains("Would be: 1 disabled users cleaned up"), dry.toString());
		assertEquals("[Everybody, Staff, app/editor, auditor, default-roles-cleanup, google]", access(gone));

		apply(cleanup);
		JsonNode real = sync(cleanup);
		assertFalse(real.get("ignored").asBoolean(), real.toString());
		assertEquals(1, real.get("updated").asInt());
		assertEquals("[Everybody, default-roles-cleanup]", access(gone));
		assertEquals("[Everybody, Staff, app/editor, auditor, default-roles-cleanup, google]", access(active));
		assertEquals(0, sync(cleanup).get("updated").asInt());

		JsonNode event = json(ADMIN + "/admin-events?resourceTypes=USER&operationTypes=UPDATE").get(0);
		assertEquals("users/" + gone, event.get("resourcePath").asText());
		JsonNode removed = JSON.readTree(event.get("representation").asText());
		assertEquals("[\"/Staff\"]", removed.get("removedGroups").toString());
		assertEquals("[\"google\"]", removed.get("removedIdentityProviderLinks").toString());
	}

	/** The default role's own roles stay even if somebody granted them directly. */
	@Test
	public void keepsListedOnesAndSkipsUsers() throws Exception {
		String gone = user("gone", false);
		String special = user("special", false);
		JsonNode offline = json(ADMIN + "/roles/offline_access");
		expect(204, call("POST", ADMIN + "/users/" + gone + "/role-mappings/realm", List.of(offline)));
		String cleanup = cleanup(Map.of("keepRoles", List.of("app/editor"), "keepGroups", List.of("/Staff"),
				"skipUsers", List.of("Special"), "removeLinks", List.of("false")));
		apply(cleanup);
		assertEquals(1, sync(cleanup).get("updated").asInt());
		assertEquals("[Everybody, Staff, app/editor, default-roles-cleanup, google, offline_access]", access(gone));
		assertEquals("[Everybody, Staff, app/editor, auditor, default-roles-cleanup, google]", access(special));
	}

	@Test
	public void usersLockedOutByBruteForceProtectionKeepEverything() throws Exception {
		expect(204, call("PUT", ADMIN, Map.of("bruteForceProtected", true, "permanentLockout", true,
				"maxTemporaryLockouts", 0, "failureFactor", 1)));
		String locked = user("locked", true);
		expect(204, call("PUT", ADMIN + "/users/" + locked + "/reset-password",
				Map.of("type", "password", "value", "right", "temporary", false)));
		for (int i = 0; i < 30 && json(ADMIN + "/users/" + locked).get("enabled").asBoolean(); i++) {
			HTTP.send(HttpRequest.newBuilder(URI.create(base + "/realms/" + REALM + "/protocol/openid-connect/token"))
					.header("Content-Type", "application/x-www-form-urlencoded")
					.POST(HttpRequest.BodyPublishers.ofString(
							"grant_type=password&client_id=admin-cli&username=locked&password=wrong")).build(),
					HttpResponse.BodyHandlers.discarding());
			Thread.sleep(200);
		}
		assertFalse(json(ADMIN + "/users/" + locked).get("enabled").asBoolean());

		String cleanup = cleanup(Map.of());
		apply(cleanup);
		JsonNode result = sync(cleanup);
		assertEquals(0, result.get("updated").asInt());
		assertTrue(result.get("status").asText().contains("1 locked out by brute force protection"), result.toString());
		assertEquals("[Everybody, Staff, app/editor, auditor, default-roles-cleanup, google]", access(locked));
	}

	@Test
	public void tooManyUsersStopTheRun() throws Exception {
		for (int i = 0; i < 3; i++) {
			user("gone" + i, false);
		}
		String cleanup = cleanup(Map.of("maxUsers", List.of("2")));
		apply(cleanup);
		JsonNode result = sync(cleanup);
		assertTrue(result.get("ignored").asBoolean());
		assertTrue(result.get("status").asText().contains("3 users would lose something, more than the allowed 2"));
		assertEquals(0, result.get("updated").asInt());
	}

	@Test
	public void waitsAndForgetsWhenEnabledAgain() throws Exception {
		String gone = user("gone", false);
		String cleanup = cleanup(Map.of("waitDays", List.of("7")));
		apply(cleanup);
		JsonNode result = sync(cleanup);
		assertEquals(0, result.get("updated").asInt());
		assertTrue(result.get("status").asText().contains("1 waiting for 7 days"), result.toString());
		assertTrue(since(gone) != null);

		expect(204, call("PUT", ADMIN + "/users/" + gone, Map.of("enabled", true)));
		sync(cleanup);
		assertEquals(null, since(gone));

		String longGone = user("long", false);
		expect(204, call("PUT", ADMIN + "/users/" + longGone, Map.of("enabled", false, "attributes",
				Map.of("user-cleanup.disabled-since", List.of("1000")))));
		assertEquals(1, sync(cleanup).get("updated").asInt());
		assertEquals("[Everybody, default-roles-cleanup]", access(longGone));
	}

	@Test
	public void givesTheMissingDefaultRoleToEnabledUsers() throws Exception {
		String back = user("back", true);
		String gone = user("gone", false);
		for (String id : List.of(back, gone)) {
			expect(204, call("DELETE", ADMIN + "/users/" + id + "/role-mappings/realm",
					List.of(json(ADMIN + "/roles/default-roles-cleanup"))));
		}
		String cleanup = cleanup(Map.of("giveDefaultRole", List.of("true")));
		apply(cleanup);
		assertEquals(2, sync(cleanup).get("updated").asInt());
		assertEquals("[Everybody, Staff, app/editor, auditor, default-roles-cleanup, google]", access(back));
		assertEquals("[Everybody]", access(gone));
	}

	@Test
	public void refusesTypos() throws Exception {
		assertTrue(create(Map.of("keepRoles", List.of("app/typo"))).body().contains("does not exist"));
		assertTrue(create(Map.of("keepGroups", List.of("/Typo"))).body().contains("does not exist"));
		assertTrue(create(Map.of("maxUsers", List.of("many"))).body().contains("not a whole number"));
	}

	/** With a realm role, a client role, a group and a link. */
	private String user(String name, boolean enabled) throws Exception {
		String id = created(call("POST", ADMIN + "/users", Map.of("username", name, "enabled", enabled)));
		String mappings = ADMIN + "/users/" + id + "/role-mappings/";
		expect(204, call("POST", mappings + "realm", List.of(json(ADMIN + "/roles/auditor"))));
		expect(204, call("POST", mappings + "clients/" + clientId,
				List.of(json(ADMIN + "/clients/" + clientId + "/roles/editor"))));
		expect(204, call("PUT", ADMIN + "/users/" + id + "/groups/" + staff, null));
		expect(204, call("POST", ADMIN + "/users/" + id + "/federated-identity/google",
				Map.of("identityProvider", "google", "userId", name, "userName", name + "@example.com")));
		return id;
	}

	private String access(String userId) throws Exception {
		TreeSet<String> all = new TreeSet<>();
		JsonNode mappings = json(ADMIN + "/users/" + userId + "/role-mappings");
		mappings.path("realmMappings").forEach(role -> all.add(role.get("name").asText()));
		mappings.path("clientMappings").forEach(client -> client.get("mappings")
				.forEach(role -> all.add(client.get("client").asText() + "/" + role.get("name").asText())));
		json(ADMIN + "/users/" + userId + "/groups").forEach(group -> all.add(group.get("name").asText()));
		json(ADMIN + "/users/" + userId + "/federated-identity")
				.forEach(link -> all.add(link.get("identityProvider").asText()));
		return all.toString();
	}

	private static String since(String userId) throws Exception {
		JsonNode profile = json(ADMIN + "/users/profile");
		((ObjectNode) profile).put("unmanagedAttributePolicy", "ENABLED");
		expect(200, call("PUT", ADMIN + "/users/profile", profile));
		JsonNode value = json(ADMIN + "/users/" + userId).path("attributes").path("user-cleanup.disabled-since").path(0);
		return value.isMissingNode() ? null : value.asText();
	}

	private String cleanup(Map<String, List<String>> config) throws Exception {
		return created(create(config));
	}

	/** In dry run mode, like a provider created in the admin console with the defaults. */
	private HttpResponse<String> create(Map<String, List<String>> config) throws Exception {
		Map<String, List<String>> all = new HashMap<>(Map.of("checkUserStorage", List.of("true"), "removeRoles",
				List.of("true"), "removeGroups", List.of("true"), "removeLinks", List.of("true"), "dryRun", List.of("true"),
				"enabled", List.of("true")));
		all.putAll(config);
		return call("POST", ADMIN + "/components", Map.of("name", "cleanup", "providerId", "disabled-user-cleanup",
				"providerType", "org.keycloak.storage.UserStorageProvider", "parentId", realmId, "config", all));
	}

	/** Turns the dry run off. */
	private static void apply(String providerId) throws Exception {
		JsonNode component = json(ADMIN + "/components/" + providerId);
		((ObjectNode) component.get("config")).putArray("dryRun").add("false");
		expect(204, call("PUT", ADMIN + "/components/" + providerId, component));
	}

	private static JsonNode sync(String providerId) throws Exception {
		HttpResponse<String> response = call("POST",
				ADMIN + "/user-storage/" + providerId + "/sync?action=triggerFullSync", null);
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
