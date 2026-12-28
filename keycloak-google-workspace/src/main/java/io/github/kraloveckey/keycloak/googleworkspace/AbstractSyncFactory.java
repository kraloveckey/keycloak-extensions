package io.github.kraloveckey.keycloak.googleworkspace;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

import jakarta.persistence.EntityManager;

import org.jboss.logging.Logger;
import org.keycloak.Config;
import org.keycloak.component.ComponentModel;
import org.keycloak.component.ComponentValidationException;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.provider.ProviderConfigurationBuilder;
import org.keycloak.storage.UserStorageProviderFactory;
import org.keycloak.storage.UserStorageProviderModel;
import org.keycloak.storage.user.ImportSynchronization;
import org.keycloak.storage.user.SynchronizationResult;

import io.github.kraloveckey.keycloak.googleworkspace.google.GoogleDirectory;
import io.github.kraloveckey.keycloak.googleworkspace.google.GoogleException;
import io.github.kraloveckey.keycloak.googleworkspace.google.ServiceAccountKey;

/**
 * What both sync providers share: the Google settings, running a sync safely and transactions in batches.
 * <p>
 * Being an {@link ImportSynchronization} makes Keycloak show the periodic sync settings, schedule the runs and let
 * only one cluster node execute them, exactly as for LDAP.
 */
public abstract class AbstractSyncFactory implements UserStorageProviderFactory<NoLookupProvider>, ImportSynchronization {

	public static final String KEY_FILE = "serviceAccountKeyFile";
	public static final String SUBJECT = "delegatedAdmin";
	public static final String IDENTITY_PROVIDER = "identityProvider";
	public static final String MAIL_ATTRIBUTE = "mailAttribute";
	public static final String DRY_RUN = "dryRun";

	protected static final int BATCH = 100;

	private static final Logger LOG = Logger.getLogger(AbstractSyncFactory.class);

	private final Set<String> running = ConcurrentHashMap.newKeySet();
	private String apiUrl = GoogleDirectory.DEFAULT_API_URL;

	/** Does the work, in transactions of its own. */
	protected abstract void sync(KeycloakSessionFactory sessions, String realmId, ComponentModel config, SyncReport report)
			throws GoogleException;

	@Override
	public NoLookupProvider create(KeycloakSession session, ComponentModel model) {
		return new NoLookupProvider();
	}

	/** Server option {@code --spi-storage--<provider id>--api-url}: another Directory API endpoint, for tests. */
	@Override
	public void init(Config.Scope config) {
		apiUrl = config.get("apiUrl", GoogleDirectory.DEFAULT_API_URL);
	}

	@Override
	public SynchronizationResult sync(KeycloakSessionFactory sessions, String realmId, UserStorageProviderModel model) {
		SyncReport report = new SyncReport(isTrue(model, DRY_RUN));
		// Keycloak's own lock expires after 30 s for providers without a sync period
		if (!running.add(model.getId())) {
			return SynchronizationResult.ignored();
		}
		try {
			sync(sessions, realmId, model, report);
		} catch (GoogleException e) {
			report.problem(e.getMessage());
		} catch (RuntimeException e) {
			// Keycloak would swallow it and report "0 users added" as success
			LOG.errorf(e, "Sync '%s' failed", model.getName());
			report.problem("Unexpected error, see the server log: " + e);
		} finally {
			running.remove(model.getId());
		}
		LOG.infof("Sync '%s': %s", model.getName(), report.getStatus());
		report.problems().forEach(problem -> LOG.warnf("Sync '%s': %s", model.getName(), problem));
		return report;
	}

	/** Google has no "changed since" for members, so this is a full sync too. */
	@Override
	public SynchronizationResult syncSince(Date lastSync, KeycloakSessionFactory sessions, String realmId,
			UserStorageProviderModel model) {
		return sync(sessions, realmId, model);
	}

	@Override
	public void validateConfiguration(KeycloakSession session, RealmModel realm, ComponentModel config)
			throws ComponentValidationException {
		try {
			ServiceAccountKey.load(config.get(KEY_FILE));
			if (text(config, SUBJECT) == null) {
				throw new GoogleException("Set the Workspace administrator the service account acts for.");
			}
			if (text(config, IDENTITY_PROVIDER) == null) {
				throw new GoogleException("Set the alias of the Google identity provider.");
			}
			validate(config);
		} catch (GoogleException e) {
			throw new ComponentValidationException("googleWorkspaceMessage", e.getMessage());
		}
	}

	protected abstract void validate(ComponentModel config) throws GoogleException;

	protected static ProviderConfigurationBuilder googleSettings() {
		return ProviderConfigurationBuilder.create()
				.property().name(KEY_FILE).label("googleWorkspaceKeyFile").helpText("googleWorkspaceKeyFileHelp")
				.type(ProviderConfigProperty.STRING_TYPE).required(true).add()
				.property().name(SUBJECT).label("googleWorkspaceSubject").helpText("googleWorkspaceSubjectHelp")
				.type(ProviderConfigProperty.STRING_TYPE).required(true).add()
				.property().name(IDENTITY_PROVIDER).label("googleWorkspaceIdp").helpText("googleWorkspaceIdpHelp")
				.type(ProviderConfigProperty.STRING_TYPE).defaultValue("google").required(true).add()
				.property().name(MAIL_ATTRIBUTE).label("googleWorkspaceMailAttribute")
				.helpText("googleWorkspaceMailAttributeHelp").type(ProviderConfigProperty.STRING_TYPE).add();
	}

	/** On by default: a new provider shows what it would do before it does it. */
	protected static ProviderConfigurationBuilder dryRunSetting(ProviderConfigurationBuilder builder) {
		return builder.property().name(DRY_RUN).label("googleWorkspaceDryRun").helpText("googleWorkspaceDryRunHelp")
				.type(ProviderConfigProperty.BOOLEAN_TYPE).defaultValue(true).add();
	}

	protected GoogleDirectory directory(KeycloakSession session, ComponentModel config, List<String> scopes)
			throws GoogleException {
		return new GoogleDirectory(session, ServiceAccountKey.load(config.get(KEY_FILE)), text(config, SUBJECT), scopes,
				apiUrl);
	}

	/** Runs {@code work} in its own transaction, with the realm set in the context. */
	protected static <T> T inTransaction(KeycloakSessionFactory sessions, String realmId,
			BiFunction<KeycloakSession, RealmModel, T> work) {
		return KeycloakModelUtils.runJobInTransactionWithResult(sessions, session -> {
			RealmModel realm = session.realms().getRealm(realmId);
			session.getContext().setRealm(realm);
			return work.apply(session, realm);
		});
	}

	/**
	 * Applies {@code action} to all items, {@value #BATCH} per transaction. When a batch fails, its items are retried
	 * one by one, so a single bad one does not stop the others.
	 *
	 * @param failed told about every item that could not be processed
	 * @return number of items processed
	 */
	protected static <T> int inBatches(KeycloakSessionFactory sessions, String realmId, List<T> items,
			ItemAction<T> action, BiConsumer<T, RuntimeException> failed) {
		int done = 0;
		for (int from = 0; from < items.size(); from += BATCH) {
			List<T> batch = items.subList(from, Math.min(from + BATCH, items.size()));
			try {
				apply(sessions, realmId, batch, action);
				done += batch.size();
			} catch (RuntimeException batchFailure) {
				for (T item : batch) {
					try {
						apply(sessions, realmId, List.of(item), action);
						done++;
					} catch (RuntimeException e) {
						failed.accept(item, e);
					}
				}
			}
		}
		return done;
	}

	protected interface ItemAction<T> {
		void apply(KeycloakSession session, RealmModel realm, T item);
	}

	private static <T> void apply(KeycloakSessionFactory sessions, String realmId, List<T> items, ItemAction<T> action) {
		inTransaction(sessions, realmId, (session, realm) -> {
			items.forEach(item -> action.apply(session, realm, item));
			return null;
		});
	}

	/** Links of an identity provider in the realm: {Keycloak user ID, Google user ID, username at Google}. */
	protected static List<Object[]> links(KeycloakSession session, RealmModel realm, String identityProvider) {
		return entityManager(session).createQuery("select f.user.id, f.userId, f.userName from FederatedIdentityEntity f"
				+ " where f.realmId = :realm and f.identityProvider = :alias", Object[].class)
				.setParameter("realm", realm.getId())
				.setParameter("alias", identityProvider)
				.getResultList();
	}

	protected static EntityManager entityManager(KeycloakSession session) {
		return session.getProvider(JpaConnectionProvider.class).getEntityManager();
	}

	protected static void requireIdentityProvider(KeycloakSession session, String alias) throws GoogleException {
		if (session.identityProviders().getByAlias(alias) == null) {
			throw new GoogleException("The realm has no identity provider '" + alias + "'.");
		}
	}

	protected static boolean isTrue(ComponentModel config, String name) {
		return Boolean.parseBoolean(config.get(name));
	}

	/** Trimmed value, {@code null} when empty. */
	protected static String text(ComponentModel config, String name) {
		String value = config.get(name);
		return value == null || value.isBlank() ? null : value.trim();
	}

	protected static int number(ComponentModel config, String name, int defaultValue, int max) throws GoogleException {
		String value = text(config, name);
		if (value == null) {
			return defaultValue;
		}
		try {
			int number = Integer.parseInt(value);
			if (number >= 0 && number <= max) {
				return number;
			}
		} catch (NumberFormatException e) {
			// reported below
		}
		throw new GoogleException("'" + value + "' is not a whole number from 0 to " + max + ".");
	}

	protected static <T> List<T> copy(java.util.Collection<T> items) {
		return new ArrayList<>(items);
	}
}
