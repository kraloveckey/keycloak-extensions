package io.github.kraloveckey.keycloak.googleworkspace.group;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.github.kraloveckey.keycloak.googleworkspace.google.GoogleException;

/** Lines of the form {@code group@example.com = /Keycloak/Path}. */
final class GroupMapping {

	private GroupMapping() {
	}

	/** @return Keycloak group path → addresses of the Google groups whose members, together, belong into it */
	static Map<String, List<String>> parse(List<String> lines) throws GoogleException {
		Map<String, List<String>> mappings = new LinkedHashMap<>();
		if (lines == null) {
			return mappings;
		}
		for (String line : lines) {
			if (line == null || line.isBlank()) {
				continue;
			}
			int separator = line.indexOf('=');
			String address = separator < 0 ? "" : line.substring(0, separator).trim().toLowerCase(Locale.ROOT);
			String path = separator < 0 ? "" : line.substring(separator + 1).trim();
			if (!address.matches("[^@\\s]+@[^@\\s]+") || !path.matches("/.*[^/]")) {
				throw new GoogleException("Group mapping '" + line.trim()
						+ "' is not of the form: group@example.com = /Keycloak/Group");
			}
			List<String> addresses = mappings.computeIfAbsent(path, p -> new ArrayList<>());
			if (!addresses.contains(address)) {
				addresses.add(address);
			}
		}
		return mappings;
	}
}
