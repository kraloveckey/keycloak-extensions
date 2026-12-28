package io.github.kraloveckey.keycloak.grouprules;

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
 * Runs the rules in a real Keycloak, triggered like the admin console's "Sync all users". Every test gets a new realm.
 * <p>
 * {@code -Dgrouprules.it.keycloak=http://localhost:8080} uses a running Keycloak (admin/admin in master, the jar
 * installed) instead of a container.
 */
public class GroupRulesSyncTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final HttpClient HTTP = HttpClient.newHttpClient();
	private static final String REALM = "grouprules";
	private static final String ADMIN = "/admin/realms/" + REALM;

	private static KeycloakContainer keycloak;
	private static String base = System.getProperty("grouprules.it.keycloak");
	private static String bearer;
	private static long loggedInAt;

	private String realmId;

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
		JsonNode profile = json(ADMIN + "/users/profile");
		((ObjectNode) profile).put("unmanagedAttributePolicy", "ENABLED");
		expect(200, call("PUT", ADMIN + "/users/profile", profile));
	}

	@Test
	public void addsWhoMatchesAndOnlyRemovesWhenToldTo() throws Exception {
		String all = group("All");
		String contractors = group("Contractors");
		String external = created(call("POST", ADMIN + "/groups/" + contractors + "/children", Map.of("name", "External")));
		String ann = user("ann", true, "Sales EMEA");
		String bob = user("bob", true, "Sales");
		String cid = user("cid", true, "IT");
		String dan = user("dan", false, "Sales");
		join(bob, external);
		join(cid, all);
		join(dan, all);
		String rules = rules(Map.of("rules", List.of(
				"/All = attribute department = sales* and not group /Contractors", "/All = username zed")));

		JsonNode dry = sync(rules);
		assertTrue(dry.get("status").asText().contains("Would be: 1 added, 0 updated, 0 removed"), dry.toString());
		assertEquals("[cid, dan]", members(all));
		apply(rules);
		JsonNode real = sync(rules);
		assertFalse(real.get("ignored").asBoolean(), real.toString());
		assertEquals("[ann, cid, dan]", members(all));

		JsonNode component = json(ADMIN + "/components/" + rules);
		((ObjectNode) component.get("config")).putArray("removeOthers").add("true");
		expect(204, call("PUT", ADMIN + "/components/" + rules, component));
		assertEquals(1, sync(rules).get("removed").asInt());
		assertEquals("[ann, dan]", members(all));
		assertEquals(0, sync(rules).get("removed").asInt());

		JsonNode event = json(ADMIN + "/admin-events?resourceTypes=GROUP_MEMBERSHIP&operationTypes=DELETE").get(0);
		assertEquals("users/" + cid + "/groups/" + all, event.get("resourcePath").asText());
		assertEquals("group-rules", event.get("details").get("source").asText());
		assertTrue(ann != null);
	}

	@Test
	public void stopsBeforeLargeRemovalsAndMissingGroups() throws Exception {
		String all = group("All");
		String other = group("Other");
		for (int i = 0; i < 7; i++) {
			join(user("user" + i, true, "IT"), all);
		}
		String rules = rules(Map.of("rules", List.of("/All = everyone and not attribute department = IT",
				"/All = ldap and not group /Other"), "removeOthers", List.of("true")));
		apply(rules);
		JsonNode result = sync(rules);
		assertTrue(result.get("status").asText().contains("7 of 7 members no longer match"), result.toString());
		assertEquals(7, json(ADMIN + "/groups/" + all + "/members").size());

		expect(204, call("DELETE", ADMIN + "/groups/" + other, null));
		assertTrue(sync(rules).get("status").asText().contains("these groups do not exist: /Other"));
	}

	@Test
	public void refusesWrongRules() throws Exception {
		group("All");
		assertTrue(create(Map.of("rules", List.of("/Typo = ldap"))).body().contains("Group /Typo does not exist"));
		assertTrue(create(Map.of("rules", List.of("/All = ldap and not group /Typo"))).body().contains("/Typo does not exist"));
		assertTrue(create(Map.of("rules", List.of("/All = colour red"))).body().contains("is not a condition"));
		assertTrue(create(Map.of()).body().contains("at least one rule"));
	}

	private static String user(String name, boolean enabled, String department) throws Exception {
		return created(call("POST", ADMIN + "/users", Map.of("username", name, "enabled", enabled, "attributes",
				Map.of("department", List.of(department)))));
	}

	private static String group(String name) throws Exception {
		return created(call("POST", ADMIN + "/groups", Map.of("name", name)));
	}

	private static void join(String userId, String groupId) throws Exception {
		expect(204, call("PUT", ADMIN + "/users/" + userId + "/groups/" + groupId, null));
	}

	private static String members(String groupId) throws Exception {
		TreeSet<String> names = new TreeSet<>();
		json(ADMIN + "/groups/" + groupId + "/members").forEach(user -> names.add(user.get("username").asText()));
		return names.toString();
	}

	private String rules(Map<String, List<String>> config) throws Exception {
		return created(create(config));
	}

	/** In dry run mode, like a provider created in the admin console with the defaults. */
	private HttpResponse<String> create(Map<String, List<String>> config) throws Exception {
		Map<String, List<String>> all = new HashMap<>(Map.of("dryRun", List.of("true"), "enabled", List.of("true")));
		all.putAll(config);
		return call("POST", ADMIN + "/components", Map.of("name", "rules", "providerId", "group-rules",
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
