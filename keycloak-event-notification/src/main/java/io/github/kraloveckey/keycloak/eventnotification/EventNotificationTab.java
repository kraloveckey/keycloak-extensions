package io.github.kraloveckey.keycloak.eventnotification;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.keycloak.Config;
import org.keycloak.common.util.Time;
import org.keycloak.component.ComponentModel;
import org.keycloak.component.ComponentValidationException;
import org.keycloak.email.EmailException;
import org.keycloak.events.EventType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.utils.PostMigrationEvent;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.provider.ProviderConfigurationBuilder;
import org.keycloak.services.scheduled.ClusterAwareScheduledTaskRunner;
import org.keycloak.services.ui.extend.UiTabProvider;
import org.keycloak.services.ui.extend.UiTabProviderFactory;
import org.keycloak.timer.TimerProvider;

/**
 * Tab "Event notifications" of the realm settings (needs the {@code declarative-ui} feature). The admin console
 * stores its form as a component of the realm; {@link NotificationTask} does the work.
 */
public class EventNotificationTab implements UiTabProvider, UiTabProviderFactory<ComponentModel> {

	public static final String ID = "event-notification";
	static final String TYPE = UiTabProvider.class.getName();

	static final String SEND_TEST = "eventNotificationTest";
	private static final String MESSAGE = "eventNotificationMessage";

	private static final long PERIOD_MILLIS = TimeUnit.MINUTES.toMillis(1);

	private long periodMillis = PERIOD_MILLIS;

	@Override
	public void validateConfiguration(KeycloakSession session, RealmModel realm, ComponentModel model)
			throws ComponentValidationException {
		if (session.getAttribute(NotificationTask.OWN_UPDATE) != null) {
			return;
		}
		Settings settings;
		try {
			settings = Settings.of(model);
		} catch (IllegalArgumentException e) {
			throw invalid(e.getMessage());
		}
		if (settings.enabled() && !realm.isAdminEventsEnabled()) {
			throw invalid("The realm does not save admin events. Turn on Realm settings > Events > Admin events settings >"
					+ " Save events first.");
		}
		if (!settings.userEvents().isEmpty()) {
			List<String> saved = realm.getEnabledEventTypesStream().toList();
			List<String> missing = settings.userEvents().stream().map(Enum::name)
					.filter(type -> !saved.isEmpty() && !saved.contains(type)).toList();
			if (!realm.isEventsEnabled() || !missing.isEmpty()) {
				throw invalid("The realm does not save these user events"
						+ (missing.isEmpty() ? "" : ": " + String.join(", ", missing))
						+ ". Turn them on under Realm settings > Events > User events settings.");
			}
		}

		// the form neither shows nor returns the position; start from now when notifications are turned on
		ComponentModel stored = model.getId() == null ? null : realm.getComponent(model.getId());
		boolean running = stored != null && Boolean.parseBoolean(stored.get(Settings.ENABLED));
		String position = running ? stored.get(NotificationTask.POSITION) : null;
		model.put(NotificationTask.POSITION, position == null ? String.valueOf(Time.currentTimeMillis()) : position);

		if (Boolean.parseBoolean(model.get(SEND_TEST))) {
			model.put(SEND_TEST, false);
			sendTest(session, realm, settings);
		}
	}

	private static void sendTest(KeycloakSession session, RealmModel realm, Settings settings) {
		if (settings.recipients().isEmpty()) {
			throw invalid("Set at least one recipient.");
		}
		long now = Time.currentTimeMillis();
		String time = Instant.ofEpochMilli(now).atZone(settings.zone()).toLocalDateTime().withNano(0).toString()
				.replace('T', ' ');
		for (String recipient : settings.recipients()) {
			try {
				NotificationTask.send(session, realm, List.of(recipient), List.of(
						new Entry(now, time, "TEST", "realm " + realm.getName(), "Keycloak", "", "", false)));
			} catch (EmailException e) {
				throw invalid("Not saved, the test e-mail to " + recipient + " failed: " + NotificationTask.reason(e)
						+ ". Check Realm settings > Email.");
			}
		}
	}

	private static ComponentValidationException invalid(String text) {
		return new ComponentValidationException(MESSAGE, text);
	}

	/** Server option {@code --spi-ui-tab--event-notification--period-seconds}, mostly for tests. */
	@Override
	public void init(Config.Scope config) {
		periodMillis = TimeUnit.SECONDS.toMillis(
				Math.max(1, config.getLong("periodSeconds", TimeUnit.MILLISECONDS.toSeconds(PERIOD_MILLIS))));
	}

	@Override
	public void postInit(KeycloakSessionFactory factory) {
		factory.register(event -> {
			if (event instanceof PostMigrationEvent) {
				try (KeycloakSession session = factory.create()) {
					session.getProvider(TimerProvider.class).schedule(
							new ClusterAwareScheduledTaskRunner(factory, new NotificationTask(periodMillis), periodMillis),
							periodMillis);
				}
			}
		});
	}

	@Override
	public List<ProviderConfigProperty> getConfigProperties() {
		ProviderConfigurationBuilder builder = ProviderConfigurationBuilder.create();
		property(builder, Settings.ENABLED, ProviderConfigProperty.BOOLEAN_TYPE, true);
		property(builder, Settings.RECIPIENTS, ProviderConfigProperty.MULTIVALUED_STRING_TYPE, null);
		property(builder, Settings.INTERVAL, ProviderConfigProperty.STRING_TYPE,
				String.valueOf(Settings.DEFAULT_INTERVAL));
		// not a selection list: the admin console cannot save one that has default values
		property(builder, Settings.URGENT_RESOURCES, ProviderConfigProperty.MULTIVALUED_STRING_TYPE,
				Settings.DEFAULT_URGENT_RESOURCES);
		property(builder, Settings.URGENT_ROLES, ProviderConfigProperty.MULTIVALUED_STRING_TYPE,
				Settings.DEFAULT_URGENT_ROLES);
		list(builder, Settings.IGNORED_RESOURCES, Arrays.stream(ResourceType.values()).map(Enum::name));
		property(builder, Settings.IGNORED_ACTORS, ProviderConfigProperty.MULTIVALUED_STRING_TYPE, null);
		list(builder, Settings.USER_EVENTS, Arrays.stream(EventType.values()).map(Enum::name));
		property(builder, Settings.SHOW_DETAILS, ProviderConfigProperty.BOOLEAN_TYPE, true);
		property(builder, Settings.TIME_ZONE, ProviderConfigProperty.STRING_TYPE, null);
		property(builder, SEND_TEST, ProviderConfigProperty.BOOLEAN_TYPE, false);
		// declared so that updates keep it; the admin console renders nothing for this type
		builder.property().name(NotificationTask.POSITION).type("hidden").add();
		return builder.build();
	}

	private static void property(ProviderConfigurationBuilder builder, String name, String type, Object defaultValue) {
		builder.property().name(name).label(name).helpText(name + "Help").type(type).defaultValue(defaultValue).add();
	}

	private static void list(ProviderConfigurationBuilder builder, String name, Stream<String> options) {
		builder.property().name(name).label(name).helpText(name + "Help")
				.type(ProviderConfigProperty.MULTIVALUED_LIST_TYPE).options(options.sorted().toList()).add();
	}

	@Override
	public String getPath() {
		return "/:realm/realm-settings/:tab";
	}

	@Override
	public Map<String, String> getParams() {
		return Map.of("tab", ID);
	}

	@Override
	public String getId() {
		return ID;
	}

	@Override
	public String getHelpText() {
		return "E-mails administrators about admin events and selected user events.";
	}

	@Override
	public void close() {
		// stateless
	}
}
