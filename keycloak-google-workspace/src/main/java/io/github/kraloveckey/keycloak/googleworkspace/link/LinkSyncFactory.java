package io.github.kraloveckey.keycloak.googleworkspace.link;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import jakarta.persistence.EntityManager;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.FederatedIdentityModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.storage.UserStoragePrivateUtil;

import io.github.kraloveckey.keycloak.googleworkspace.AbstractSyncFactory;
import io.github.kraloveckey.keycloak.googleworkspace.ChangeRecorder;
import io.github.kraloveckey.keycloak.googleworkspace.SyncReport;
import io.github.kraloveckey.keycloak.googleworkspace.google.GoogleDirectory;
import io.github.kraloveckey.keycloak.googleworkspace.google.GoogleException;

/**
 * Links users to their Google account by address, so they can sign in with Google without a first-login step.
 * Links are created and, if wanted, replaced, never just removed.
 */
public class LinkSyncFactory extends AbstractSyncFactory {

	public static final String ID = "google-idp-link-sync";

	public static final String USE_EMAIL = "useEmail";
	public static final String ONLY_FEDERATED = "onlyFederatedUsers";
	public static final String REPLACE = "replaceLinks";

	private static final int LOGGED_NAMES = 100;

	private static final ChangeRecorder EVENTS = new ChangeRecorder(ID);

	private static final Logger LOG = Logger.getLogger(LinkSyncFactory.class);

	@Override
	public String getId() {
		return ID;
	}

	@Override
	public String getHelpText() {
		return "Links users to their Google Workspace account (identity provider link).";
	}

	@Override
	public List<ProviderConfigProperty> getConfigProperties() {
		return dryRunSetting(googleSettings()
				.property().name(USE_EMAIL).label("googleLinkSyncUseEmail").helpText("googleLinkSyncUseEmailHelp")
				.type(ProviderConfigProperty.BOOLEAN_TYPE).defaultValue(true).add()
				.property().name(ONLY_FEDERATED).label("googleLinkSyncOnlyFederated")
				.helpText("googleLinkSyncOnlyFederatedHelp").type(ProviderConfigProperty.BOOLEAN_TYPE)
				.defaultValue(true).add()
				.property().name(REPLACE).label("googleLinkSyncReplace").helpText("googleLinkSyncReplaceHelp")
				.type(ProviderConfigProperty.BOOLEAN_TYPE).defaultValue(true).add())
				.build();
	}

	@Override
	protected void validate(ComponentModel config) throws GoogleException {
		if (text(config, MAIL_ATTRIBUTE) == null && !isTrue(config, USE_EMAIL)) {
			throw new GoogleException("Set the mail attribute or allow the use of the e-mail.");
		}
	}

	@Override
	protected void sync(KeycloakSessionFactory sessions, String realmId, ComponentModel config, SyncReport report)
			throws GoogleException {
		String alias = text(config, IDENTITY_PROVIDER);
		List<GoogleDirectory.User> googleUsers;
		try (KeycloakSession http = sessions.create()) {
			googleUsers = directory(http, config, List.of(GoogleDirectory.SCOPE_USERS)).users();
		}

		GoogleException[] missing = new GoogleException[1];
		LinkPlan plan = inTransaction(sessions, realmId, (session, realm) -> {
			try {
				requireIdentityProvider(session, alias);
			} catch (GoogleException e) {
				missing[0] = e;
				return null;
			}
			List<LinkPlan.Link> links = links(session, realm, alias).stream()
					.map(link -> new LinkPlan.Link((String) link[0], (String) link[1])).toList();
			return LinkPlan.of(candidates(session, realm, config), links, googleUsers, isTrue(config, USE_EMAIL),
					isTrue(config, REPLACE));
		});
		if (missing[0] != null) {
			throw missing[0];
		}

		plan.conflicts().forEach(report::problem);
		note(report, plan.notFound(), "not found in Google Workspace");
		note(report, plan.suspended(), "suspended in Google Workspace");
		if (plan.noAddress() > 0) {
			report.note(plan.noAddress() + " without an address");
		}

		List<LinkPlan.Change> done = new ArrayList<>(plan.changes());
		if (isTrue(config, DRY_RUN)) {
			done.forEach(change -> LOG.infof("Dry run: would link user '%s' (%s) to %s%s", change.username(),
					change.userId(), change.googleAddress(), replacing(change)));
		} else {
			inBatches(sessions, realmId, plan.changes(), (session, realm, change) -> link(session, realm, alias, change),
					(change, e) -> {
						done.remove(change);
						LOG.warnf(e, "Linking user %s failed", change.userId());
						report.problem(change.username() + ": linking failed: " + e.getMessage());
					});
		}
		int replaced = (int) done.stream().filter(change -> change.replacedGoogleId() != null).count();
		report.setAdded(done.size() - replaced);
		report.setUpdated(replaced);
	}

	/** Removes the old link and adds the new one in the same transaction, so nobody can end up without a link. */
	private static void link(KeycloakSession session, RealmModel realm, String alias, LinkPlan.Change change) {
		UserModel user = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, change.userId());
		if (user == null) {
			return;
		}
		FederatedIdentityModel present = session.users().getFederatedIdentity(realm, user, alias);
		if (!Objects.equals(change.replacedGoogleId(), present == null ? null : present.getUserId())) {
			return; // changed since the plan was made, e.g. the user has just signed in: the next run looks again
		}
		if (present != null) {
			session.users().removeFederatedIdentity(realm, user, alias);
		}
		session.users().addFederatedIdentity(realm, user,
				new FederatedIdentityModel(alias, change.googleId(), change.googleAddress()));
		Map<String, String> recorded = new HashMap<>(Map.of("username", user.getUsername(), "identityProvider", alias,
				"userId", change.googleId(), "userName", change.googleAddress()));
		if (present != null) {
			recorded.put("replacedUserId", present.getUserId());
			recorded.put("replacedUserName", present.getUserName());
		}
		EVENTS.record(session, realm, present == null ? OperationType.CREATE : OperationType.UPDATE, ResourceType.USER,
				"users/" + user.getId() + "/federated-identity/" + alias, recorded);
		LOG.infof("Linked user '%s' (%s) to %s%s", change.username(), change.userId(), change.googleAddress(),
				replacing(change));
	}

	private static String replacing(LinkPlan.Change change) {
		return change.replacedGoogleId() == null ? "" : ", replacing the link to Google ID " + change.replacedGoogleId();
	}

	private static List<LinkPlan.Candidate> candidates(KeycloakSession session, RealmModel realm, ComponentModel config) {
		EntityManager em = entityManager(session);
		Map<String, String> attributeMails = new HashMap<>();
		String mailAttribute = text(config, MAIL_ATTRIBUTE);
		if (mailAttribute != null) {
			em.createQuery("select a.user.id, a.value from UserAttributeEntity a"
					+ " where a.name = :name and a.user.realmId = :realm and a.value is not null", Object[].class)
					.setParameter("name", mailAttribute)
					.setParameter("realm", realm.getId())
					.getResultStream()
					.forEach(row -> attributeMails.put((String) row[0], (String) row[1]));
		}
		return em.createQuery("select u.id, u.username, u.email from UserEntity u where u.realmId = :realm"
				+ " and u.enabled = true and u.serviceAccountClientLink is null"
				+ (isTrue(config, ONLY_FEDERATED) ? " and u.federationLink is not null" : "")
				+ " order by u.username", Object[].class)
				.setParameter("realm", realm.getId())
				.getResultStream()
				.map(row -> new LinkPlan.Candidate((String) row[0], (String) row[1], attributeMails.get((String) row[0]),
						(String) row[2]))
				.toList();
	}

	private static void note(SyncReport report, List<String> usernames, String what) {
		if (!usernames.isEmpty()) {
			report.note(usernames.size() + " " + what);
			LOG.infof("%d users %s: %s%s", usernames.size(), what,
					usernames.subList(0, Math.min(LOGGED_NAMES, usernames.size())),
					usernames.size() > LOGGED_NAMES ? " ..." : "");
		}
	}
}
