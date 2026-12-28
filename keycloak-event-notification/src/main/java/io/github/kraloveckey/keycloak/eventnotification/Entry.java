package io.github.kraloveckey.keycloak.eventnotification;

import java.util.List;

/**
 * One line of the e-mail. A public class with getters, as FreeMarker reads it.
 */
public class Entry {

	private final long millis;
	private final String time;
	private final String action;
	private final String target;
	private final String actor;
	private final String ipAddress;
	private final String details;
	private final boolean urgent;

	Entry(long millis, String time, String action, String target, String actor, String ipAddress, String details,
			boolean urgent) {
		this.millis = millis;
		this.time = time;
		this.action = action;
		this.target = target;
		this.actor = actor;
		this.ipAddress = ipAddress;
		this.details = details;
		this.urgent = urgent;
	}

	/** Pending entries are sent when one of them is urgent or the oldest has waited for the interval. */
	static boolean due(List<Entry> entries, long now, long intervalMillis) {
		return entries.stream().anyMatch(entry -> entry.urgent || now - entry.millis >= intervalMillis);
	}

	public String getTime() {
		return time;
	}

	/** E.g. {@code CREATE REALM_ROLE_MAPPING}. */
	public String getAction() {
		return action;
	}

	/** E.g. {@code user jdoe: admin}. */
	public String getTarget() {
		return target;
	}

	public String getActor() {
		return actor;
	}

	/** Empty if unknown. */
	public String getIpAddress() {
		return ipAddress;
	}

	/** Empty if there are none or they are turned off. */
	public String getDetails() {
		return details;
	}

	public boolean isUrgent() {
		return urgent;
	}

	long millis() {
		return millis;
	}
}
