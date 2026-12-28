package io.github.kraloveckey.keycloak.grouprules;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import jakarta.persistence.EntityManager;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.component.ComponentValidationException;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.cache.UserCache;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.provider.ProviderConfigurationBuilder;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.storage.UserStorageProviderFactory;
import org.keycloak.storage.UserStorageProviderModel;
import org.keycloak.storage.UserStorageUtil;
import org.keycloak.storage.user.ImportSynchronization;
import org.keycloak.storage.user.SynchronizationResult;

/**
 * Puts enabled users into groups by rules, see {@link Rule}.
 * <p>
 * Being an {@link ImportSynchronization} makes Keycloak show the periodic settings, schedule the runs and let only one
 * cluster node execute them, exactly as for LDAP.
 */
public class GroupRulesFactory implements UserStorageProviderFactory<NoLookupProvider>, ImportSynchronization {

	public static final String ID = "group-rules";

	public static final String RULES = "rules";
	public static final String REMOVE = "removeOthers";
	public static final String MAX_REMOVAL_PERCENT = "maxRemovalPercent";
	public static final String DRY_RUN = "dryRun";

	private static final int DEFAULT_MAX_REMOVAL_PERCENT = 20;
	/** That many removals per group are fine whatever the share, or small groups would never shrink. */
	private static final int ALWAYS_ALLOWED_REMOVALS = 5;
	private static final int BATCH = 100;

	private static final ChangeRecorder EVENTS = new ChangeRecorder(ID);
	private static final Logger LOG = Logger.getLogger(GroupRulesFactory.class);

	private final Set<String> running = ConcurrentHashMap.newKeySet();

	@Override
	public String getId() {
		return ID;
	}

	@Override
	public String getHelpText() {
		return "Puts users into groups by rules.";
	}

	@Override
	public NoLookupProvider create(KeycloakSession session, ComponentModel model) {
		return new NoLookupProvider();
	}

	@Override
	public List<ProviderConfigProperty> getConfigProperties() {
		return ProviderConfigurationBuilder.create()
				.property().name(RULES).label("groupRulesRules").helpText("groupRulesRulesHelp")
				.type(ProviderConfigProperty.MULTIVALUED_STRING_TYPE).add()
				.property().name(REMOVE).label("groupRulesRemove").helpText("groupRulesRemoveHelp")
				.type(ProviderConfigProperty.BOOLEAN_TYPE).defaultValue(false).add()
				.property().name(MAX_REMOVAL_PERCENT).label("groupRulesMaxRemoval").helpText("groupRulesMaxRemovalHelp")
				.type(ProviderConfigProperty.STRING_TYPE).defaultValue(String.valueOf(DEFAULT_MAX_REMOVAL_PERCENT)).add()
				.property().name(DRY_RUN).label("groupRulesDryRun").helpText("groupRulesDryRunHelp")
				.type(ProviderConfigProperty.BOOLEAN_TYPE).defaultValue(true).add()
				.build();
	}

	@Override
	public void validateConfiguration(KeycloakSession session, RealmModel realm, ComponentModel config)
			throws ComponentValidationException {
		try {
			Map<String, List<Rule>> rules = Rule.parse(config.getConfig().get(RULES));
			if (rules.isEmpty()) {
				throw new IllegalArgumentException("Set at least one rule.");
			}
			for (String path : groupsIn(rules)) {
				if (KeycloakModelUtils.findGroupByPath(session, realm, path) == null) {
					throw new IllegalArgumentException("Group " + path + " does not exist.");
				}
			}
			maxRemovalPercent(config);
		} catch (IllegalArgumentException e) {
			throw new ComponentValidationException("groupRulesMessage", e.getMessage());
		}
	}

	private static Set<String> groupsIn(Map<String, List<Rule>> rules) {
		return Stream.concat(rules.keySet().stream(), conditions(rules).filter(c -> c.kind() == Rule.Kind.GROUP)
				.map(Rule.Condition::name)).collect(Collectors.toSet());
	}

	private static Stream<Rule.Condition> conditions(Map<String, List<Rule>> rules) {
		return rules.values().stream().flatMap(List::stream).flatMap(rule -> rule.conditions().stream());
	}

	@Override
	public SynchronizationResult sync(KeycloakSessionFactory sessions, String realmId, UserStorageProviderModel model) {
		SyncReport report = new SyncReport(isTrue(model, DRY_RUN));
		// Keycloak's own lock expires after 30 s for providers without a period
		if (!running.add(model.getId())) {
			return SynchronizationResult.ignored();
		}
		try {
			run(sessions, realmId, model, report);
		} catch (RuntimeException e) {
			// Keycloak would swallow it and report "0 users added" as success
			LOG.errorf(e, "Group rules '%s' failed", model.getName());
			report.problem("Unexpected error, see the server log: " + e);
		} finally {
			running.remove(model.getId());
		}
		LOG.infof("Group rules '%s': %s", model.getName(), report.getStatus());
		report.problems().forEach(problem -> LOG.warnf("Group rules '%s': %s", model.getName(), problem));
		return report;
	}

	@Override
	public SynchronizationResult syncSince(Date lastSync, KeycloakSessionFactory sessions, String realmId,
			UserStorageProviderModel model) {
		return sync(sessions, realmId, model);
	}

	private static void run(KeycloakSessionFactory sessions, String realmId, ComponentModel config, SyncReport report) {
		Map<String, List<Rule>> rules = Rule.parse(config.getConfig().get(RULES));
		int maxPercent = maxRemovalPercent(config);

		Map<String, String> groupIds = new HashMap<>();
		Map<String, Set<String>> direct = new HashMap<>();
		Map<String, Rule.Person> people = inTransaction(sessions, realmId, (session, realm) -> {
			Map<String, Set<String>> withSubgroups = new HashMap<>();
			for (String path : groupsIn(rules)) {
				GroupModel group = KeycloakModelUtils.findGroupByPath(session, realm, path);
				if (group != null) {
					groupIds.put(path, group.getId());
					direct.put(path, members(session, Set.of(group.getId())));
					withSubgroups.put(path, members(session, withSubgroups(group)));
				}
			}
			return people(session, realmId, rules, withSubgroups);
		});
		report.note(people.size() + " enabled users checked");

		rules.forEach((target, alternatives) -> {
			List<String> missing = groupsIn(Map.of(target, alternatives)).stream()
					.filter(path -> !groupIds.containsKey(path)).sorted().toList();
			if (!missing.isEmpty()) {
				// "not group /X" would be true for everybody without /X
				report.problem(target + " was left as it is, these groups do not exist: " + String.join(", ", missing) + ".");
				return;
			}
			Set<String> wanted = people.entrySet().stream()
					.filter(person -> alternatives.stream().anyMatch(rule -> rule.matches(person.getValue())))
					.map(Map.Entry::getKey).collect(Collectors.toSet());
			Set<String> current = direct.get(target);
			List<String> add = wanted.stream().filter(id -> !current.contains(id)).toList();
			// disabled users are not looked at: taking their groups is a decision of its own
			List<String> remove = isTrue(config, REMOVE)
					? current.stream().filter(id -> people.containsKey(id) && !wanted.contains(id)).toList() : List.of();
			if (remove.size() > ALWAYS_ALLOWED_REMOVALS && remove.size() * 100L > (long) maxPercent * current.size()) {
				report.problem(target + ": " + remove.size() + " of " + current.size() + " members no longer match, more than the"
						+ " allowed " + maxPercent + "%. Nobody was removed. If this is right, raise the limit for one run.");
				remove = List.of();
			}
			if (isTrue(config, DRY_RUN)) {
				add.forEach(id -> LOG.infof("Dry run: would add '%s' to %s", people.get(id).username(), target));
				remove.forEach(id -> LOG.infof("Dry run: would remove '%s' from %s", people.get(id).username(), target));
				report.setAdded(report.getAdded() + add.size());
				report.setRemoved(report.getRemoved() + remove.size());
			} else {
				String groupId = groupIds.get(target);
				report.setAdded(report.getAdded() + change(sessions, realmId, groupId, target, add, true, report));
				report.setRemoved(report.getRemoved() + change(sessions, realmId, groupId, target, remove, false, report));
			}
		});
	}

	/** Enabled users except service accounts, by ID. */
	private static Map<String, Rule.Person> people(KeycloakSession session, String realmId, Map<String, List<Rule>> rules,
			Map<String, Set<String>> members) {
		EntityManager em = entityManager(session);
		Map<String, Map<String, List<String>>> attributes = new HashMap<>();
		Set<String> names = conditions(rules).filter(condition -> condition.kind() == Rule.Kind.ATTRIBUTE)
				.map(Rule.Condition::name).collect(Collectors.toSet());
		for (String name : names) {
			em.createQuery("select a.user.id, a.value from UserAttributeEntity a where a.name = :name"
					+ " and a.user.realmId = :realm and a.value is not null", Object[].class)
					.setParameter("name", name).setParameter("realm", realmId).getResultStream()
					.forEach(row -> attributes.computeIfAbsent((String) row[0], id -> new HashMap<>())
							.computeIfAbsent(name, key -> new ArrayList<>()).add((String) row[1]));
		}
		Map<String, Rule.Person> people = new HashMap<>();
		em.createQuery("select u.id, u.username, u.email, u.federationLink from UserEntity u where u.realmId = :realm"
				+ " and u.enabled = true and u.serviceAccountClientLink is null", Object[].class)
				.setParameter("realm", realmId).getResultStream().forEach(row -> {
					String id = (String) row[0];
					Set<String> groups = members.entrySet().stream().filter(group -> group.getValue().contains(id))
							.map(Map.Entry::getKey).collect(Collectors.toSet());
					people.put(id, new Rule.Person((String) row[1], (String) row[2], row[3] != null, groups,
							attributes.getOrDefault(id, Map.of())));
				});
		return people;
	}

	private static Set<String> withSubgroups(GroupModel group) {
		Set<String> ids = new HashSet<>();
		ids.add(group.getId());
		group.getSubGroupsStream().toList().forEach(child -> ids.addAll(withSubgroups(child)));
		return ids;
	}

	private static Set<String> members(KeycloakSession session, Collection<String> groupIds) {
		return new HashSet<>(entityManager(session)
				.createQuery("select m.user.id from UserGroupMembershipEntity m where m.groupId in :groups", String.class)
				.setParameter("groups", groupIds).getResultList());
	}

	private static int change(KeycloakSessionFactory sessions, String realmId, String groupId, String path,
			List<String> userIds, boolean join, SyncReport report) {
		int done = 0;
		for (int from = 0; from < userIds.size(); from += BATCH) {
			List<String> batch = userIds.subList(from, Math.min(from + BATCH, userIds.size()));
			try {
				change(sessions, realmId, groupId, path, batch, join);
				done += batch.size();
			} catch (RuntimeException batchFailure) {
				// one by one, so that a single bad user does not stop the others
				for (String userId : batch) {
					try {
						change(sessions, realmId, groupId, path, List.of(userId), join);
						done++;
					} catch (RuntimeException e) {
						LOG.warnf(e, "Changing membership of user %s in group %s failed", userId, path);
						report.problem(path + ": changing the membership of user " + userId + " failed: " + e.getMessage());
					}
				}
			}
		}
		return done;
	}

	private static void change(KeycloakSessionFactory sessions, String realmId, String groupId, String path,
			List<String> userIds, boolean join) {
		inTransaction(sessions, realmId, (session, realm) -> {
			GroupModel group = realm.getGroupById(groupId);
			UserCache cache = UserStorageUtil.userCache(session);
			for (String userId : userIds) {
				// local storage: read-only LDAP users can be changed, and LDAP is not asked for each of them
				UserModel user = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, userId);
				if (user == null || group == null) {
					continue;
				}
				if (join) {
					user.joinGroup(group);
				} else {
					user.leaveGroup(group);
				}
				if (cache != null) {
					cache.evict(realm, user);
				}
				EVENTS.membership(session, realm, user, group, join);
				LOG.infof("%s user '%s' (%s) %s group %s", join ? "Added" : "Removed", user.getUsername(), userId,
						join ? "to" : "from", path);
			}
			return null;
		});
	}

	private static <T> T inTransaction(KeycloakSessionFactory sessions, String realmId,
			BiFunction<KeycloakSession, RealmModel, T> work) {
		return KeycloakModelUtils.runJobInTransactionWithResult(sessions, session -> {
			RealmModel realm = session.realms().getRealm(realmId);
			session.getContext().setRealm(realm);
			return work.apply(session, realm);
		});
	}

	private static EntityManager entityManager(KeycloakSession session) {
		return session.getProvider(JpaConnectionProvider.class).getEntityManager();
	}

	private static boolean isTrue(ComponentModel config, String name) {
		return Boolean.parseBoolean(config.get(name));
	}

	private static int maxRemovalPercent(ComponentModel config) {
		String value = config.get(MAX_REMOVAL_PERCENT);
		if (value == null || value.isBlank()) {
			return DEFAULT_MAX_REMOVAL_PERCENT;
		}
		try {
			int percent = Integer.parseInt(value.trim());
			if (percent >= 0 && percent <= 100) {
				return percent;
			}
		} catch (NumberFormatException e) {
			// reported below
		}
		throw new IllegalArgumentException("'" + value + "' is not a whole number from 0 to 100.");
	}
}
