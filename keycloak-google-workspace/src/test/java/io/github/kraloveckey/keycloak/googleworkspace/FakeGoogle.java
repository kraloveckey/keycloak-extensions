package io.github.kraloveckey.keycloak.googleworkspace;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** The parts of Google's token endpoint and Directory API the extension uses, with real paging and signature checks. */
final class FakeGoogle {

	static final String ADMIN = "admin@example.com";
	private static final int PAGE = 2;
	private static final ObjectMapper JSON = new ObjectMapper();

	/** address → {id, primaryEmail, aliases, suspended} */
	final Map<String, Map<String, Object>> users = new ConcurrentHashMap<>();
	/** address → addresses of direct members, users or groups */
	final Map<String, Set<String>> groups = new ConcurrentHashMap<>();
	/** address → ID of groups whose address was changed; other groups have the ID {@code id-<address>} */
	final Map<String, String> renamed = new ConcurrentHashMap<>();
	/** The next that many Directory API requests are refused because of the rate limit. */
	final AtomicInteger rateLimited = new AtomicInteger();
	/** Group whose second page fails, as when Google breaks down in the middle of a list. */
	volatile String brokenGroup;

	private final KeyPair keys;
	private final HttpServer server;

	FakeGoogle(int port) throws Exception {
		KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
		generator.initialize(2048);
		keys = generator.generateKeyPair();
		server = HttpServer.create(new InetSocketAddress(port), 0);
		server.createContext("/token", this::token);
		server.createContext("/admin/directory/v1/", this::directory);
		server.start();
	}

	int port() {
		return server.getAddress().getPort();
	}

	void stop() {
		server.stop(0);
	}

	String keyFile(String host) throws IOException {
		return JSON.writeValueAsString(Map.of("type", "service_account", "client_email", "sync@project.example",
				"private_key_id", "k1", "token_uri", "http://" + host + ":" + port() + "/token",
				"private_key", "-----BEGIN PRIVATE KEY-----\n"
						+ Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(keys.getPrivate().getEncoded())
						+ "\n-----END PRIVATE KEY-----\n"));
	}

	void user(String id, String email, String... aliases) {
		users.put(email, new HashMap<>(Map.of("id", id, "primaryEmail", email, "aliases", List.of(aliases),
				"suspended", false)));
	}

	void group(String email, String... members) {
		groups.put(email, Set.of(members));
	}

	private void token(HttpExchange exchange) throws IOException {
		Map<String, String> form = parameters(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
		String[] jwt = form.get("assertion").split("\\.");
		JsonNode claims = JSON.readTree(Base64.getUrlDecoder().decode(jwt[1]));
		boolean valid;
		try {
			Signature signature = Signature.getInstance("SHA256withRSA");
			signature.initVerify(keys.getPublic());
			signature.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
			valid = signature.verify(Base64.getUrlDecoder().decode(jwt[2]));
		} catch (Exception e) {
			valid = false;
		}
		if (!valid || !ADMIN.equals(claims.path("sub").asText())) {
			answer(exchange, 401, Map.of("error", "unauthorized_client", "error_description",
					"Client is unauthorized to retrieve access tokens using this method."));
			return;
		}
		// the token carries its scopes, checked by the Directory API below
		answer(exchange, 200, Map.of("access_token", Base64.getUrlEncoder().withoutPadding()
				.encodeToString(claims.path("scope").asText().getBytes(StandardCharsets.UTF_8)), "expires_in", 3600));
	}

	private void directory(HttpExchange exchange) throws IOException {
		if (rateLimited.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
			error(exchange, 403, "Quota exceeded.", "quotaExceeded");
			return;
		}
		String path = exchange.getRequestURI().getPath().substring("/admin/directory/v1/".length());
		String scope = path.equals("users") ? "admin.directory.user.readonly"
				: path.equals("groups") ? "admin.directory.group.readonly" : "admin.directory.group.member.readonly";
		String token = exchange.getRequestHeaders().getFirst("Authorization").substring("Bearer ".length());
		if (!new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8).contains(scope)) {
			error(exchange, 403, "Request had insufficient authentication scopes.", "insufficientPermissions");
			return;
		}
		Map<String, String> query = parameters(exchange.getRequestURI().getRawQuery());
		int from = Integer.parseInt(query.getOrDefault("pageToken", "0"));
		if (path.equals("users")) {
			page(exchange, "users", new ArrayList<>(users.values()), from);
		} else if (path.equals("groups")) {
			page(exchange, "groups", groups.keySet().stream().sorted()
					.map(email -> Map.of("id", groupId(email), "email", email)).toList(), from);
		} else {
			String asked = path.split("/")[1];
			String key = groups.keySet().stream().filter(g -> g.equals(asked) || groupId(g).equals(asked)).findFirst()
					.orElse(null);
			if (key == null) {
				error(exchange, 404, "Resource Not Found: groupKey", "notFound");
				return;
			}
			if (from > 0 && key.equals(brokenGroup)) {
				error(exchange, 400, "Broken page", "invalid");
				return;
			}
			Map<String, Map<String, Object>> members = new LinkedHashMap<>();
			collect(key, "true".equals(query.get("includeDerivedMembership")), members, new HashSet<>());
			page(exchange, "members", new ArrayList<>(members.values()), from);
		}
	}

	private String groupId(String email) {
		return renamed.getOrDefault(email, "id-" + email);
	}

	private void collect(String group, boolean derived, Map<String, Map<String, Object>> members, Set<String> seen) {
		if (!seen.add(group)) {
			return;
		}
		groups.get(group).stream().sorted().forEach(member -> {
			if (member.equals("*")) {
				members.put(member, Map.of("id", "customer", "type", "CUSTOMER"));
			} else if (groups.containsKey(member)) {
				members.put(member, Map.of("id", groupId(member), "email", member, "type", "GROUP", "status", "ACTIVE"));
				if (derived) {
					collect(member, true, members, seen);
				}
			} else {
				Map<String, Object> user = users.get(member);
				members.put(member, Map.of("id", user.get("id"), "email", member, "type", "USER", "status",
						user.get("suspended").equals(true) ? "SUSPENDED" : "ACTIVE"));
			}
		});
	}

	private static void page(HttpExchange exchange, String field, List<?> items, int from) throws IOException {
		int to = Math.min(from + PAGE, items.size());
		Map<String, Object> page = new HashMap<>();
		if (!items.isEmpty()) {
			page.put(field, items.subList(from, to));
		}
		if (to < items.size()) {
			page.put("nextPageToken", String.valueOf(to));
		}
		answer(exchange, 200, page);
	}

	private static void error(HttpExchange exchange, int status, String message, String reason) throws IOException {
		answer(exchange, status, Map.of("error",
				Map.of("code", status, "message", message, "errors", List.of(Map.of("reason", reason)))));
	}

	private static void answer(HttpExchange exchange, int status, Object body) throws IOException {
		byte[] bytes = JSON.writeValueAsBytes(body);
		exchange.getResponseHeaders().add("Content-Type", "application/json");
		exchange.sendResponseHeaders(status, bytes.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(bytes);
		}
	}

	private static Map<String, String> parameters(String encoded) {
		Map<String, String> parameters = new HashMap<>();
		for (String parameter : encoded.split("&")) {
			String[] pair = parameter.split("=", 2);
			parameters.put(pair[0], URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
		}
		return parameters;
	}
}
