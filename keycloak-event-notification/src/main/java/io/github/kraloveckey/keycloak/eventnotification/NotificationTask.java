package io.github.kraloveckey.keycloak.eventnotification;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.ToLongFunction;
import java.util.stream.Stream;

import org.jboss.logging.Logger;
import org.keycloak.common.util.Time;
import org.keycloak.component.ComponentModel;
import org.keycloak.email.EmailException;
import org.keycloak.email.EmailTemplateProvider;
import org.keycloak.events.EventStoreProvider;
import org.keycloak.events.EventType;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.storage.adapter.InMemoryUserAdapter;
import org.keycloak.timer.ScheduledTask;

/**
 * Sends the events that Keycloak has saved since the last e-mail. Runs every minute on one node of the cluster.
 * <p>
 * Reading the saved events instead of listening to them means that nothing is lost in a restart or while the mail
 * server is down: the position moves on only after an e-mail was accepted.
 */
class NotificationTask implements ScheduledTask {

	/** Time up to which all events were sent (ms). Kept in the component, not shown in the form. */
	static final String POSITION = "eventNotificationPosition";
	/** Session attribute: the settings are stored by this task, not by an administrator. */
	static final String OWN_UPDATE = "event-notification.own-update";

	/** An event becomes visible when its transaction ends, a bit after the time it carries. */
	static final long SETTLE_MILLIS = TimeUnit.SECONDS.toMillis(20);
	/** Events read per run and kind; the rest follows a minute later. */
	static final int READ_LIMIT = 2000;
	static final int SHOWN = 200;
	/** How often the position is stored although there was nothing to send. */
	private static final long STORE_IDLE_MILLIS = TimeUnit.HOURS.toMillis(1);

	private static final Logger LOG = Logger.getLogger(NotificationTask.class);

	/** Spares reading ignored events again every minute; a restart or another node falls back to the stored one. */
	private final Map<String, Long> skippedTo = new ConcurrentHashMap<>();
	private final long settleMillis;

	NotificationTask(long periodMillis) {
		settleMillis = Math.min(SETTLE_MILLIS, periodMillis);
	}

	@Override
	public void run(KeycloakSession session) {
		List<String> realms = session.realms().getRealmsStream().filter(realm -> component(realm) != null)
				.map(RealmModel::getId).toList();
		for (String realmId : realms) {
			try {
				KeycloakModelUtils.runJobInTransaction(session.getKeycloakSessionFactory(), own -> {
					RealmModel realm = own.realms().getRealm(realmId);
					if (realm != null) {
						own.getContext().setRealm(realm);
						notify(own, realm);
					}
				});
			} catch (RuntimeException e) {
				LOG.errorf(e, "Notifications for realm %s failed, next attempt in a minute", realmId);
			}
		}
	}

	static ComponentModel component(RealmModel realm) {
		return realm.getComponentsStream(realm.getId(), EventNotificationTab.TYPE)
				.filter(component -> EventNotificationTab.ID.equals(component.getProviderId())).findFirst().orElse(null);
	}

	private void notify(KeycloakSession session, RealmModel realm) {
		ComponentModel component = component(realm);
		if (component == null) {
			return;
		}
		Settings settings = Settings.of(component);
		if (!settings.enabled()) {
			return;
		}
		long stored = Long.parseLong(Objects.requireNonNullElse(component.get(POSITION), "0"));
		long until = Time.currentTimeMillis() - settleMillis;
		if (stored == 0) {
			store(session, realm, component, until);
			return;
		}
		long from = Math.max(stored, skippedTo.getOrDefault(component.getId(), 0L));
		if (from >= until) {
			return;
		}

		EventStoreProvider store = session.getProvider(EventStoreProvider.class);
		List<org.keycloak.events.admin.AdminEvent> adminEvents = store.createAdminQuery().realm(realm.getId())
				.fromTime(from + 1).toTime(until).orderByAscTime().maxResults(READ_LIMIT).getResultStream().toList();
		until = complete(adminEvents, org.keycloak.events.admin.AdminEvent::getTime, until);
		List<org.keycloak.events.Event> userEvents = List.of();
		if (!settings.userEvents().isEmpty()) {
			userEvents = store.createQuery().realm(realm.getId())
					.type(settings.userEvents().toArray(EventType[]::new))
					.fromDate(from + 1).toDate(until).orderByAscTime().maxResults(READ_LIMIT).getResultStream().toList();
			until = complete(userEvents, org.keycloak.events.Event::getTime, until);
		}

		EntryFactory factory = new EntryFactory(session, realm, settings);
		long end = until;
		List<Entry> entries = Stream.concat(
				adminEvents.stream().filter(event -> event.getTime() <= end).map(factory::of).filter(Objects::nonNull),
				userEvents.stream().filter(event -> event.getTime() <= end).map(factory::of))
				.sorted(Comparator.comparingLong(Entry::millis)).toList();

		if (entries.isEmpty()) {
			skippedTo.put(component.getId(), end);
			if (end - stored >= STORE_IDLE_MILLIS) {
				store(session, realm, component, end);
			}
			return;
		}
		boolean full = adminEvents.size() == READ_LIMIT || userEvents.size() == READ_LIMIT;
		if (!full && !Entry.due(entries, end, TimeUnit.MINUTES.toMillis(settings.intervalMinutes()))) {
			return;
		}
		try {
			send(session, realm, settings.recipients(), entries);
		} catch (EmailException e) {
			LOG.warnf("%d events of realm '%s' could not be e-mailed, next attempt in a minute: %s", entries.size(),
					realm.getName(), reason(e));
			return;
		}
		store(session, realm, component, end);
	}

	/**
	 * When the limit cut the list, the last millisecond may be incomplete: leave it for the next run.
	 *
	 * @return time up to which {@code events} are complete
	 */
	static <T> long complete(List<T> events, ToLongFunction<T> time, long until) {
		if (events.size() < READ_LIMIT) {
			return until;
		}
		long last = time.applyAsLong(events.getLast());
		return last == time.applyAsLong(events.getFirst()) ? last : last - 1;
	}

	private static void store(KeycloakSession session, RealmModel realm, ComponentModel component, long position) {
		component.put(POSITION, position);
		session.setAttribute(OWN_UPDATE, Boolean.TRUE);
		realm.updateComponent(component);
		session.removeAttribute(OWN_UPDATE);
	}

	/** Succeeds if at least one recipient's e-mail was accepted, or one bad address would repeat all others' forever. */
	static void send(KeycloakSession session, RealmModel realm, List<String> recipients, List<Entry> entries)
			throws EmailException {
		List<Entry> urgent = entries.stream().filter(Entry::isUrgent).toList();
		List<Entry> shown = new ArrayList<>(urgent.subList(0, Math.min(SHOWN, urgent.size())));
		entries.stream().filter(entry -> !entry.isUrgent()).limit(SHOWN - shown.size()).forEach(shown::add);

		EmailException failure = null;
		int sent = 0;
		for (String address : recipients) {
			InMemoryUserAdapter recipient = new InMemoryUserAdapter(session, realm, KeycloakModelUtils.generateId());
			recipient.setUsername(address);
			recipient.setEmail(address);
			Map<String, Object> attributes = new HashMap<>();
			attributes.put("entries", shown);
			attributes.put("total", entries.size());
			attributes.put("urgentCount", urgent.size());
			attributes.put("hidden", entries.size() - shown.size());
			attributes.put("summary", EntryFactory.summary(entries));
			try {
				session.getProvider(EmailTemplateProvider.class).setRealm(realm).setUser(recipient).send(
						urgent.isEmpty() ? "eventNotificationSubject" : "eventNotificationSubjectUrgent",
						List.of(realm.getName(), entries.size(), urgent.size()), "event-notification.ftl", attributes);
				sent++;
			} catch (EmailException e) {
				failure = e;
				LOG.warnf("Event notification of realm '%s' to %s failed: %s", realm.getName(), address, reason(e));
			}
		}
		if (sent == 0 && failure != null) {
			throw failure;
		}
		LOG.infof("E-mailed %d events of realm '%s' to %d recipients", entries.size(), realm.getName(), sent);
	}

	static String reason(Throwable e) {
		Throwable cause = e;
		while (cause.getCause() != null) {
			cause = cause.getCause();
		}
		return cause.getMessage() == null ? cause.toString() : cause.getMessage();
	}
}
