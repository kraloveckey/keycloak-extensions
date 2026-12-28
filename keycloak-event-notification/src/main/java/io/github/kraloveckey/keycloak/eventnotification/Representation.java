package io.github.kraloveckey.keycloak.eventnotification;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.keycloak.util.JsonSerialization;

/**
 * The changed data of an admin event, made fit for an e-mail.
 *
 * @param names names of the roles, groups, ... in it
 * @param text  the data without secrets, cut to a readable length; {@code null} if there is none
 */
record Representation(List<String> names, String text) {

	static final int MAX_LENGTH = 1500;
	static final String MASK = "***";

	/** Keycloak masks what it knows to be secret; this also covers extensions and provider settings. */
	private static final Pattern SECRET = Pattern.compile("password|secret|credential|token|private.?key|api.?key|otp",
			Pattern.CASE_INSENSITIVE);

	static Representation of(String json) {
		if (json == null || json.isBlank()) {
			return new Representation(List.of(), null);
		}
		JsonNode data;
		try {
			data = JsonSerialization.mapper.readTree(json);
		} catch (IOException e) {
			return new Representation(List.of(), "(" + json.length() + " characters that are not JSON)");
		}
		List<String> names = new ArrayList<>();
		for (JsonNode item : data.isArray() ? data : List.of(data)) {
			for (String field : List.of("path", "username", "clientId", "alias", "name")) {
				if (item.path(field).isTextual()) {
					names.add(item.get(field).asText());
					break;
				}
			}
		}
		mask(data);
		String text = data.toString();
		return new Representation(names, text.length() <= MAX_LENGTH ? text : text.substring(0, MAX_LENGTH) + " ...");
	}

	private static void mask(JsonNode node) {
		if (node instanceof ObjectNode object) {
			for (Map.Entry<String, JsonNode> field : object.properties()) {
				JsonNode value = field.getValue();
				boolean flag = value.isBoolean() || value.isNumber() || value.isNull();
				if (SECRET.matcher(field.getKey()).find() && !flag) {
					object.put(field.getKey(), MASK);
				} else {
					mask(value);
				}
			}
		} else if (node instanceof ArrayNode array) {
			array.forEach(Representation::mask);
		}
	}
}
