package io.github.kraloveckey.keycloak.googleworkspace.google;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;

import org.keycloak.util.JsonSerialization;

/**
 * The JSON key file of a Google service account.
 * <p>
 * Error messages never contain anything read from the file: a realm administrator chooses the path.
 */
public record ServiceAccountKey(String clientEmail, String keyId, PrivateKey privateKey, String tokenUri) {

	private static final long ASSERTION_LIFESPAN_SECONDS = 3600;

	public static ServiceAccountKey load(String file) throws GoogleException {
		if (file == null || file.isBlank()) {
			throw new GoogleException("No service account key file is set.");
		}
		try {
			JsonNode json = JsonSerialization.mapper.readTree(Files.readString(Path.of(file.trim())));
			String type = json.path("type").asText();
			String email = json.path("client_email").asText();
			String pem = json.path("private_key").asText();
			if (!"service_account".equals(type) || email.isEmpty() || pem.isEmpty()) {
				throw new GoogleException("The key file is not a JSON key of a Google service account.");
			}
			byte[] der = Base64.getMimeDecoder().decode(pem.replaceAll("-----[A-Z ]+-----", ""));
			PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
			return new ServiceAccountKey(email, json.path("private_key_id").asText(null), key,
					json.path("token_uri").asText("https://oauth2.googleapis.com/token"));
		} catch (IOException | InvalidPathException e) {
			throw new GoogleException("The service account key file cannot be read as JSON by the Keycloak process.");
		} catch (GeneralSecurityException | IllegalArgumentException e) {
			throw new GoogleException("The private key in the service account key file is invalid.");
		}
	}

	/** Signed JWT that asks Google for a token of {@code subject} (domain-wide delegation) with the given scopes. */
	String assertion(String subject, String scopes, long nowSeconds) throws GoogleException {
		Map<String, Object> header = new LinkedHashMap<>();
		header.put("alg", "RS256");
		header.put("typ", "JWT");
		if (keyId != null) {
			header.put("kid", keyId);
		}
		Map<String, Object> claims = new LinkedHashMap<>();
		claims.put("iss", clientEmail);
		claims.put("sub", subject);
		claims.put("scope", scopes);
		claims.put("aud", tokenUri);
		claims.put("iat", nowSeconds);
		claims.put("exp", nowSeconds + ASSERTION_LIFESPAN_SECONDS);
		try {
			String signed = encode(JsonSerialization.writeValueAsBytes(header)) + "."
					+ encode(JsonSerialization.writeValueAsBytes(claims));
			Signature signature = Signature.getInstance("SHA256withRSA");
			signature.initSign(privateKey);
			signature.update(signed.getBytes(StandardCharsets.US_ASCII));
			return signed + "." + encode(signature.sign());
		} catch (IOException | GeneralSecurityException e) {
			throw new GoogleException("Signing the request to Google failed: " + e.getMessage(), e);
		}
	}

	private static String encode(byte[] bytes) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	/** Without the private key. */
	@Override
	public String toString() {
		return "ServiceAccountKey[" + clientEmail + "]";
	}
}
