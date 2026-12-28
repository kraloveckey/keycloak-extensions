package io.github.kraloveckey.keycloak.googleworkspace.google;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;

import org.jboss.logging.Logger;
import org.keycloak.http.simple.SimpleHttp;
import org.keycloak.http.simple.SimpleHttpRequest;
import org.keycloak.http.simple.SimpleHttpResponse;
import org.keycloak.models.KeycloakSession;
import org.keycloak.util.JsonSerialization;

/**
 * Read-only client of the Google Admin SDK Directory API.
 * <p>
 * Uses Keycloak's HTTP client, so its proxy, truststore and timeout settings apply. Rate limits and server errors
 * are retried with exponential backoff, as Google asks for.
 */
public class GoogleDirectory {

	public static final String DEFAULT_API_URL = "https://admin.googleapis.com";
	public static final String SCOPE_USERS = "https://www.googleapis.com/auth/admin.directory.user.readonly";
	public static final String SCOPE_GROUPS = "https://www.googleapis.com/auth/admin.directory.group.readonly";
	public static final String SCOPE_MEMBERS = "https://www.googleapis.com/auth/admin.directory.group.member.readonly";

	private static final Logger LOG = Logger.getLogger(GoogleDirectory.class);
	private static final String LOGIN = "login of the service account";
	private static final int MAX_RETRIES = 5;
	private static final Set<String> RATE_LIMIT_REASONS = Set.of("rateLimitExceeded", "userRateLimitExceeded",
			"quotaExceeded");

	private final KeycloakSession session;
	private final ServiceAccountKey key;
	private final String subject;
	private final String scopes;
	private final String apiUrl;

	private String token;
	private long tokenExpiresAt;

	/**
	 * @param subject Workspace administrator the service account acts for
	 * @param scopes  only what is needed: every one of them must be authorized for the service account
	 */
	public GoogleDirectory(KeycloakSession session, ServiceAccountKey key, String subject, List<String> scopes,
			String apiUrl) {
		this.session = session;
		this.key = key;
		this.subject = subject;
		this.scopes = String.join(" ", scopes);
		this.apiUrl = apiUrl.replaceAll("/+$", "") + "/admin/directory/v1";
	}

	/** @param addresses primary address and aliases, lower case */
	public record User(String id, String primaryEmail, Set<String> addresses, boolean suspended) {
	}

	public record Group(String id, String email) {
	}

	/**
	 * @param userIds    Google IDs of the active users in the group, nested groups included
	 * @param addresses  their addresses, lower case
	 * @param wholeOrganization the group contains "all users of the organization", whom Google does not list
	 */
	public record Members(Set<String> userIds, Set<String> addresses, boolean wholeOrganization) {
	}

	public List<User> users() throws GoogleException {
		List<User> users = new ArrayList<>();
		pages("/users?customer=my_customer&maxResults=500&projection=basic"
				+ "&fields=nextPageToken,users(id,primaryEmail,aliases,nonEditableAliases,suspended)", "users", node -> {
					Set<String> addresses = new HashSet<>();
					String primary = lower(node.path("primaryEmail").asText());
					addresses.add(primary);
					node.path("aliases").forEach(a -> addresses.add(lower(a.asText())));
					node.path("nonEditableAliases").forEach(a -> addresses.add(lower(a.asText())));
					users.add(new User(node.path("id").asText(), primary, addresses, node.path("suspended").asBoolean()));
				});
		return users;
	}

	public List<Group> groups() throws GoogleException {
		List<Group> groups = new ArrayList<>();
		pages("/groups?customer=my_customer&maxResults=200&fields=nextPageToken,groups(id,email)", "groups",
				node -> groups.add(new Group(node.path("id").asText(), lower(node.path("email").asText()))));
		return groups;
	}

	/** Direct and indirect members of a group, given by address or ID. */
	public Members members(String group) throws GoogleException {
		Set<String> ids = new HashSet<>();
		Set<String> addresses = new HashSet<>();
		boolean[] wholeOrganization = {false};
		pages("/groups/" + encode(group) + "/members?includeDerivedMembership=true&maxResults=200", "members", node -> {
			String type = node.path("type").asText();
			if ("CUSTOMER".equals(type)) {
				wholeOrganization[0] = true;
			}
			// nested groups are listed too, next to their members; status is missing for people outside the organization
			if ("USER".equals(type) && "ACTIVE".equals(node.path("status").asText("ACTIVE"))) {
				ids.add(node.path("id").asText());
				if (node.hasNonNull("email")) {
					addresses.add(lower(node.path("email").asText()));
				}
			}
		});
		return new Members(ids, addresses, wholeOrganization[0]);
	}

	private void pages(String path, String field, Consumer<JsonNode> item) throws GoogleException {
		String pageToken = null;
		do {
			JsonNode page = get(path + (pageToken == null ? "" : "&pageToken=" + encode(pageToken)));
			page.path(field).forEach(item);
			String next = page.path("nextPageToken").asText(null);
			if (next != null && next.equals(pageToken)) {
				throw new GoogleException("Google returned the same page twice.");
			}
			pageToken = next;
		} while (pageToken != null && !pageToken.isEmpty());
	}

	private JsonNode get(String path) throws GoogleException {
		return call(() -> SimpleHttp.create(session).doGet(apiUrl + path).auth(accessToken()).acceptJson(), "Directory API");
	}

	private String accessToken() throws GoogleException {
		long now = System.currentTimeMillis() / 1000;
		if (token == null || now >= tokenExpiresAt) {
			String assertion = key.assertion(subject, scopes, now);
			JsonNode response = call(() -> SimpleHttp.create(session).doPost(key.tokenUri())
					.param("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
					.param("assertion", assertion).acceptJson(), LOGIN);
			token = response.path("access_token").asText();
			tokenExpiresAt = now + Math.max(60, response.path("expires_in").asLong(3600) - 120);
		}
		return token;
	}

	private interface Request {
		SimpleHttpRequest build() throws GoogleException;
	}

	private JsonNode call(Request request, String what) throws GoogleException {
		for (int attempt = 0;; attempt++) {
			String problem;
			boolean retry;
			try (SimpleHttpResponse response = request.build().asResponse()) {
				int status = response.getStatus();
				String body = response.asString();
				if (status == 200) {
					return JsonSerialization.mapper.readTree(body);
				}
				JsonNode error = parse(body);
				problem = "HTTP " + status + describe(error);
				retry = status == 429 || status >= 500 || status == 403 && RATE_LIMIT_REASONS.contains(reason(error));
			} catch (IOException e) {
				problem = e.getClass().getSimpleName() + ": " + e.getMessage();
				retry = true;
			}
			if (!retry || attempt >= MAX_RETRIES) {
				throw new GoogleException("Google " + what + " failed: " + problem, retry || LOGIN.equals(what));
			}
			LOG.debugf("Google %s: %s, retry %d", what, problem, attempt + 1);
			try {
				Thread.sleep((1000L << attempt) + ThreadLocalRandom.current().nextInt(1000));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new GoogleException("Interrupted while waiting for Google.", true);
			}
		}
	}

	private static JsonNode parse(String body) {
		try {
			return JsonSerialization.mapper.readTree(body);
		} catch (IOException e) {
			return JsonSerialization.mapper.createObjectNode();
		}
	}

	private static String reason(JsonNode error) {
		return error.path("error").path("errors").path(0).path("reason").asText();
	}

	/** The token endpoint answers {error, error_description}, the Directory API {error: {message}}. */
	private static String describe(JsonNode error) {
		JsonNode node = error.path("error");
		String text = node.isTextual()
				? node.asText() + " " + error.path("error_description").asText()
				: node.path("message").asText();
		return text.isBlank() ? "" : " (" + text.trim() + ")";
	}

	private static String lower(String address) {
		return address.trim().toLowerCase(Locale.ROOT);
	}

	private static String encode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}
}
