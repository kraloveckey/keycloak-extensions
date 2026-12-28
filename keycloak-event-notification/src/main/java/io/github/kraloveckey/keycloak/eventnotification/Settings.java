package io.github.kraloveckey.keycloak.eventnotification;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.keycloak.component.ComponentModel;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.ResourceType;

/**
 * Validated settings of one realm.
 *
 * @param enabled               send e-mails
 * @param recipients            addresses
 * @param intervalMinutes       how long changes are collected before they are sent
 * @param ignoredResources      admin events that are never reported
 * @param ignoredActors         usernames and client IDs (lower case) whose admin events are never reported
 * @param urgentResources       admin events that are sent without waiting for the interval
 * @param urgentRoles           granting one of these roles is sent without waiting for the interval
 * @param userEvents            user events to report as well
 * @param showDetails           include the changed data
 * @param zone                  time zone of the times in the e-mail
 */
record Settings(boolean enabled, List<String> recipients, int intervalMinutes, Set<String> ignoredResources,
		Set<String> ignoredActors, Set<String> urgentResources, Set<String> urgentRoles, Set<EventType> userEvents,
		boolean showDetails, ZoneId zone) {

	static final String ENABLED = "eventNotificationEnabled";
	static final String RECIPIENTS = "eventNotificationRecipients";
	static final String INTERVAL = "eventNotificationInterval";
	static final String IGNORED_RESOURCES = "eventNotificationIgnoredResources";
	static final String IGNORED_ACTORS = "eventNotificationIgnoredActors";
	static final String URGENT_RESOURCES = "eventNotificationUrgentResources";
	static final String URGENT_ROLES = "eventNotificationUrgentRoles";
	static final String USER_EVENTS = "eventNotificationUserEvents";
	static final String SHOW_DETAILS = "eventNotificationDetails";
	static final String TIME_ZONE = "eventNotificationTimeZone";

	static final int DEFAULT_INTERVAL = 5;
	static final int MAX_INTERVAL = 1440;

	/** What decides how people sign in and who they are; everything else can wait for the interval. */
	static final List<String> DEFAULT_URGENT_RESOURCES = List.of("REALM", "IDENTITY_PROVIDER", "AUTH_FLOW",
			"AUTH_EXECUTION", "AUTHENTICATOR_CONFIG", "COMPONENT", "CLIENT");
	static final List<String> DEFAULT_URGENT_ROLES = List.of("admin", "realm-admin", "manage-realm", "manage-users",
			"manage-clients", "manage-identity-providers", "manage-authorization", "impersonation");

	/** @throws IllegalArgumentException with a message for the administrator */
	static Settings of(ComponentModel config) {
		boolean enabled = Boolean.parseBoolean(config.get(ENABLED));
		Set<String> recipients = values(config, RECIPIENTS);
		for (String address : recipients) {
			if (!address.matches("[^\\s@<>,;]+@[^\\s@<>,;]+")) {
				throw new IllegalArgumentException("'" + address + "' is not an e-mail address.");
			}
		}
		if (enabled && recipients.isEmpty()) {
			throw new IllegalArgumentException("Set at least one recipient.");
		}
		return new Settings(enabled, List.copyOf(recipients), interval(config.get(INTERVAL)),
				resources(config, IGNORED_RESOURCES),
				values(config, IGNORED_ACTORS).stream().map(name -> name.toLowerCase(Locale.ROOT))
						.collect(Collectors.toSet()),
				resources(config, URGENT_RESOURCES), values(config, URGENT_ROLES), userEvents(config),
				Boolean.parseBoolean(config.get(SHOW_DETAILS)), zone(config.get(TIME_ZONE)));
	}

	private static int interval(String value) {
		if (value == null || value.isBlank()) {
			return DEFAULT_INTERVAL;
		}
		try {
			int minutes = Integer.parseInt(value.trim());
			if (minutes >= 1 && minutes <= MAX_INTERVAL) {
				return minutes;
			}
		} catch (NumberFormatException e) {
			// reported below
		}
		throw new IllegalArgumentException("The interval has to be a number of minutes from 1 to " + MAX_INTERVAL + ".");
	}

	/** Unknown names are allowed as extensions may use their own types, but a likely typo is worth a refusal. */
	private static Set<String> resources(ComponentModel config, String name) {
		Set<String> types = values(config, name).stream().map(type -> type.toUpperCase(Locale.ROOT))
				.collect(Collectors.toCollection(LinkedHashSet::new));
		Set<String> known = Arrays.stream(ResourceType.values()).map(Enum::name).collect(Collectors.toSet());
		for (String type : types) {
			if (!known.contains(type)) {
				throw new IllegalArgumentException("Unknown resource type '" + type + "'. Keycloak knows: "
						+ String.join(", ", known.stream().sorted().toList()) + ".");
			}
		}
		return types;
	}

	private static Set<EventType> userEvents(ComponentModel config) {
		Set<EventType> types = new LinkedHashSet<>();
		for (String name : values(config, USER_EVENTS)) {
			try {
				types.add(EventType.valueOf(name.toUpperCase(Locale.ROOT)));
			} catch (IllegalArgumentException e) {
				throw new IllegalArgumentException("Unknown user event '" + name + "', e.g. LOGIN_ERROR.");
			}
		}
		return types;
	}

	private static ZoneId zone(String value) {
		try {
			return value == null || value.isBlank() ? ZoneId.systemDefault() : ZoneId.of(value.trim());
		} catch (DateTimeException e) {
			throw new IllegalArgumentException("Unknown time zone '" + value + "', e.g. Europe/Berlin.");
		}
	}

	private static Set<String> values(ComponentModel config, String name) {
		return config.getConfig().getOrDefault(name, List.of()).stream()
				.filter(value -> value != null && !value.isBlank()).map(String::trim)
				.collect(Collectors.toCollection(LinkedHashSet::new));
	}
}
