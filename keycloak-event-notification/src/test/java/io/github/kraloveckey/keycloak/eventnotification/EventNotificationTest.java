package io.github.kraloveckey.keycloak.eventnotification;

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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.Testcontainers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import dasniko.testcontainers.keycloak.KeycloakContainer;

/**
 * Runs the extension in a real Keycloak with a mail server in the test JVM. Every test gets a new realm.
 * <p>
 * {@code -Deventnotification.it.keycloak=http://localhost:8080} uses a running Keycloak (admin/admin in master, the
 * jar installed) instead of a container. It needs {@code --features=declarative-ui
 * --spi-ui-tab--event-notification--period-seconds=1}.
 */
public class EventNotificationTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final HttpClient HTTP = HttpClient.newHttpClient();
	private static final String REALM = "events";
	private static final String ADMIN = "/admin/realms/" + REALM;

	private static KeycloakContainer keycloak;
	private static FakeSmtp smtp;
	private static String smtpHost = "localhost";
	private static String base = System.getProperty("eventnotification.it.keycloak");
	private static String bearer;
	private static long loggedInAt;

	private String realmId;

	@BeforeAll
	static void start() throws Exception {
		smtp = new FakeSmtp(0);
		if (base == null) {
			Testcontainers.exposeHostPorts(smtp.port());
			smtpHost = "host.testcontainers.internal";
			keycloak = new KeycloakContainer("quay.io/keycloak/keycloak:" + System.getProperty("keycloak.version", "26.7.0"))
					.withDefaultProviderClasses()
					.withEnv("KC_FEATURES", "declarative-ui")
					.withEnv("KC_SPI_UI_TAB__EVENT_NOTIFICATION__PERIOD_SECONDS", "1");
			keycloak.start();
			base = keycloak.getAuthServerUrl().replaceAll("/$", "");
		}
	}

	@AfterAll
	static void stop() throws Exception {
		if (keycloak != null) {
			keycloak.stop();
		}
		smtp.stop();
	}

	@BeforeEach
	void newRealm() throws Exception {
		call("DELETE", ADMIN, null);
		expect(201, call("POST", "/admin/realms", Map.of("realm", REALM, "enabled", true, "adminEventsEnabled", true,
				"adminEventsDetailsEnabled", true, "eventsEnabled", true, "smtpServer",
				Map.of("host", smtpHost, "port", String.valueOf(smtp.port()), "from", "keycloak@example.com"))));
		realmId = json(ADMIN).get("id").asText();
		smtp.broken = false;
		smtp.mails.clear();
	}

	@Test
	public void urgentChangesAreSentAtOnceWithEverythingCollected() throws Exception {
		save(Map.of());
		String user = user("jdoe<b>");
		Thread.sleep(4000);
		assertEquals(0, smtp.mails.size());

		expect(201, call("POST", ADMIN + "/roles", Map.of("name", "admin")));
		expect(204, call("POST", ADMIN + "/users/" + user + "/role-mappings/realm", List.of(json(ADMIN + "/roles/admin"))));
		String mail = await(1).get(0);
		contains(mail, "To: soc@example.com", "[Keycloak events] URGENT: 1 urgent change of 5", "CREATE USER",
				"user jdoe<b>, role-mappings/realm: admin", "admin (admin-cli), realm master", "jdoe&lt;b&gt;");
		Thread.sleep(3000);
		assertEquals(1, smtp.mails.size());
	}

	@Test
	public void nothingIsLostWhileTheMailServerIsDown() throws Exception {
		save(Map.of("eventNotificationUrgentResources", List.of("USER")));
		smtp.broken = true;
		user("first");
		Thread.sleep(3000);
		user("second");
		Thread.sleep(2000);
		assertEquals(0, smtp.mails.size());
		smtp.broken = false;
		String mail = await(1).get(0);
		contains(mail, "user first", "user second");
		Thread.sleep(3000);
		assertEquals(1, smtp.mails.size());
	}

	@Test
	public void leavesOutWhatIsIgnored() throws Exception {
		String id = save(Map.of("eventNotificationUrgentResources", List.of("USER", "GROUP"),
				"eventNotificationIgnoredResources", List.of("USER")));
		user("quiet");
		expect(201, call("POST", ADMIN + "/groups", Map.of("name", "Loud")));
		String mail = await(1).get(0);
		contains(mail, "group /Loud");
		assertFalse(mail.contains("quiet"), mail);

		update(id, Map.of("eventNotificationUrgentResources", List.of("GROUP"),
				"eventNotificationIgnoredActors", List.of("Admin-CLI")));
		expect(201, call("POST", ADMIN + "/groups", Map.of("name", "Silent")));
		Thread.sleep(4000);
		assertEquals(1, smtp.mails.size());
	}

	@Test
	public void userEventsAreSentAsWell() throws Exception {
		save(Map.of("eventNotificationUserEvents", List.of("LOGIN_ERROR"), "eventNotificationUrgentResources",
				List.of("GROUP")));
		HTTP.send(HttpRequest.newBuilder(URI.create(base + "/realms/" + REALM + "/protocol/openid-connect/token"))
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString(
						"grant_type=password&client_id=admin-cli&username=mallory&password=x")).build(),
				HttpResponse.BodyHandlers.discarding());
		expect(201, call("POST", ADMIN + "/groups", Map.of("name", "Trigger")));
		contains(await(1).get(0), "LOGIN_ERROR", "mallory", "user_not_found");
	}

	@Test
	public void testMailAndRefusals() throws Exception {
		String id = save(Map.of("eventNotificationTest", List.of("true")));
		contains(await(1).get(0), "TEST", "realm events");
		assertEquals("[\"false\"]", json(ADMIN + "/components/" + id).get("config").get("eventNotificationTest").toString());

		smtp.broken = true;
		contains(put(id, Map.of("eventNotificationTest", List.of("true"))).body(), "Not saved, the test e-mail to soc@");
		contains(put(id, Map.of("eventNotificationRecipients", List.of("nobody"))).body(), "not an e-mail address");
		contains(put(id, Map.of("eventNotificationTimeZone", List.of("Mars"))).body(), "Unknown time zone");
		contains(put(id, Map.of("eventNotificationIgnoredResources", List.of("USERS"))).body(), "Unknown resource type");
		expect(204, call("PUT", ADMIN, Map.of("adminEventsEnabled", false)));
		contains(put(id, Map.of()).body(), "does not save admin events");
	}

	private static String user(String name) throws Exception {
		JsonNode profile = json(ADMIN + "/users/profile");
		((ObjectNode) profile.get("attributes").get(0)).remove("validations");
		call("PUT", ADMIN + "/users/profile", profile);
		return created(call("POST", ADMIN + "/users", Map.of("username", name, "enabled", true)));
	}

	private static List<String> await(int count) throws Exception {
		for (int i = 0; i < 100 && smtp.mails.size() < count; i++) {
			Thread.sleep(200);
		}
		assertEquals(count, smtp.mails.size());
		return smtp.mails;
	}

	private static void contains(String text, String... parts) {
		for (String part : parts) {
			assertTrue(text.contains(part), "'" + part + "' not in: " + text);
		}
	}

	/** Like the admin console's Save on the new tab with the defaults. */
	private String save(Map<String, List<String>> config) throws Exception {
		return created(call("POST", ADMIN + "/components", component(config)));
	}

	private void update(String id, Map<String, List<String>> config) throws Exception {
		expect(204, put(id, config));
	}

	private HttpResponse<String> put(String id, Map<String, List<String>> config) throws Exception {
		return call("PUT", ADMIN + "/components/" + id, component(config));
	}

	private Map<String, Object> component(Map<String, List<String>> config) {
		Map<String, List<String>> all = new HashMap<>(Map.of("eventNotificationEnabled", List.of("true"),
				"eventNotificationRecipients", List.of("soc@example.com"), "eventNotificationInterval", List.of("60"),
				"eventNotificationUrgentRoles", List.of("admin"), "eventNotificationDetails", List.of("true"),
				"realm", List.of(REALM), "tab", List.of("event-notification")));
		all.putAll(config);
		return Map.of("providerId", "event-notification", "providerType", "org.keycloak.services.ui.extend.UiTabProvider",
				"parentId", realmId, "config", all);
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
