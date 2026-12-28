package io.github.kraloveckey.keycloak.usercleanup;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import jakarta.persistence.EntityManager;

import org.jboss.logging.Logger;
import org.keycloak.common.util.Time;
import org.keycloak.component.ComponentModel;
import org.keycloak.component.ComponentValidationException;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.events.EventStoreProvider;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.AuthDetails;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.cache.UserCache;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.models.utils.StorageUnavailableUserModelDelegate;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.provider.ProviderConfigurationBuilder;
import org.keycloak.provider.ProviderFactory;
import org.keycloak.services.managers.BruteForceProtector;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.storage.UserStorageProvider;
import org.keycloak.storage.UserStorageProviderFactory;
import org.keycloak.storage.UserStorageProviderModel;
import org.keycloak.storage.UserStorageUtil;
import org.keycloak.storage.user.ImportSynchronization;
import org.keycloak.storage.user.ImportedUserValidation;
import org.keycloak.storage.user.SynchronizationResult;
import org.keycloak.util.JsonSerialization;

/**
 * Takes roles, groups and identity provider links away from disabled users, except the realm's defaults.
 * <p>
 * Being an {@link ImportSynchronization} makes Keycloak show the periodic settings, schedule the runs and let only one
 * cluster node execute them, exactly as for LDAP.
 */
public class UserCleanupFactory implements UserStorageProviderFactory<NoLookupProvider>, ImportSynchronization {

	public static final String ID = "disabled-user-cleanup";

	public static final String CHECK_STORAGE = "checkUserStorage";
	public static final String REMOVE_ROLES = "removeRoles";
	public static final String REMOVE_GROUPS = "removeGroups";
	public static final String REMOVE_LINKS = "removeLinks";
	public static final String KEEP_ROLES = "keepRoles";
	public static final String KEEP_GROUPS = "keepGroups";
	public static final String SKIP_USERS = "skipUsers";
	public static final String WAIT_DAYS = "waitDays";
	public static final String MAX_USERS = "maxUsers";
	public static final String GIVE_DEFAULT_ROLE = "giveDefaultRole";
	public static final String DRY_RUN = "dryRun";

	/** When the cleanup first saw the user disabled (ms); only written if there is a waiting time. */
	static final String DISABLED_SINCE = "user-cleanup.disabled-since";

	private static final String MSAD_MAPPER = "msad-user-account-control-mapper";

	private static final int DEFAULT_MAX_USERS = 50;
	private static final int BATCH = 100;
	private static final int QUERY_SIZE = 500;

	private static final Logger LOG = Logger.getLogger(UserCleanupFactory.class);

	private final Set<String> running = ConcurrentHashMap.newKeySet();

	/** @param inStorage found by asking the user storage, where the user is disabled or gone */
	private record Disabled(String userId, String username, boolean inStorage) {
	}

	private record Task(Disabled user, CleanupPlan plan) {
	}

	@Override
	public String getId() {
		return ID;
	}

	@Override
	public String getHelpText() {
		return "Removes roles, groups and identity provider links of disabled users, except the realm's defaults.";
	}

	@Override
	public NoLookupProvider create(KeycloakSession session, ComponentModel model) {
		return new NoLookupProvider();
	}

	@Override
	public List<ProviderConfigProperty> getConfigProperties() {
		ProviderConfigurationBuilder builder = ProviderConfigurationBuilder.create();
		property(builder, CHECK_STORAGE, ProviderConfigProperty.BOOLEAN_TYPE, true);
		property(builder, REMOVE_ROLES, ProviderConfigProperty.BOOLEAN_TYPE, true);
		property(builder, REMOVE_GROUPS, ProviderConfigProperty.BOOLEAN_TYPE, true);
		property(builder, REMOVE_LINKS, ProviderConfigProperty.BOOLEAN_TYPE, true);
		property(builder, KEEP_ROLES, ProviderConfigProperty.MULTIVALUED_STRING_TYPE, null);
		property(builder, KEEP_GROUPS, ProviderConfigProperty.MULTIVALUED_STRING_TYPE, null);
		property(builder, SKIP_USERS, ProviderConfigProperty.MULTIVALUED_STRING_TYPE, null);
		property(builder, WAIT_DAYS, ProviderConfigProperty.STRING_TYPE, "3");
		property(builder, MAX_USERS, ProviderConfigProperty.STRING_TYPE, String.valueOf(DEFAULT_MAX_USERS));
		property(builder, GIVE_DEFAULT_ROLE, ProviderConfigProperty.BOOLEAN_TYPE, false);
		property(builder, DRY_RUN, ProviderConfigProperty.BOOLEAN_TYPE, true);
		return builder.build();
	}

	private static void property(ProviderConfigurationBuilder builder, String name, String type, Object defaultValue) {
		String key = "userCleanup" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
		builder.property().name(name).label(key).helpText(key + "Help").type(type).defaultValue(defaultValue).add();
	}

	@Override
	public void validateConfiguration(KeycloakSession session, RealmModel realm, ComponentModel config)
			throws ComponentValidationException {
		number(config, WAIT_DAYS, 0);
		number(config, MAX_USERS, DEFAULT_MAX_USERS);
		if (!isTrue(config, REMOVE_ROLES) && !isTrue(config, REMOVE_GROUPS) && !isTrue(config, REMOVE_LINKS)
				&& !isTrue(config, GIVE_DEFAULT_ROLE)) {
			throw invalid("Nothing to do: turn on at least one of roles, groups, links or the default role.");
		}
		// a typo here would take away what somebody meant to keep
		Set<String> roles = values(config, KEEP_ROLES);
		if (!roles.isEmpty()) {
			for (String label : roles) {
				boolean known = realm.getRole(label) != null || realm.getClientsStream()
						.filter(client -> label.startsWith(client.getClientId() + "/"))
						.anyMatch(client -> client.getRole(label.substring(client.getClientId().length() + 1)) != null);
				if (!known) {
					throw invalid("Role to keep '" + label + "' does not exist. Write client roles as client-id/role.");
				}
			}
		}
		for (String path : values(config, KEEP_GROUPS)) {
			if (KeycloakModelUtils.findGroupByPath(session, realm, path) == null) {
				throw invalid("Group to keep '" + path + "' does not exist. Write the whole path, e.g. /Staff/HR.");
			}
		}
	}

	@Override
	public SynchronizationResult sync(KeycloakSessionFactory sessions, String realmId, UserStorageProviderModel model) {
		CleanupReport report = new CleanupReport(isTrue(model, DRY_RUN));
		// Keycloak's own lock expires after 30 s for providers without a period
		if (!running.add(model.getId())) {
			return SynchronizationResult.ignored();
		}
		try {
			run(sessions, realmId, model, report);
		} catch (RuntimeException e) {
			// Keycloak would swallow it and report "0 users added" as success
			LOG.errorf(e, "Cleanup '%s' failed", model.getName());
			report.problem("Unexpected error, see the server log: " + e);
		} finally {
			running.remove(model.getId());
		}
		LOG.infof("Cleanup '%s': %s", model.getName(), report.getStatus());
		report.problems().forEach(problem -> LOG.warnf("Cleanup '%s': %s", model.getName(), problem));
		return report;
	}

	@Override
	public SynchronizationResult syncSince(Date lastSync, KeycloakSessionFactory sessions, String realmId,
			UserStorageProviderModel model) {
		return sync(sessions, realmId, model);
	}

	private static void run(KeycloakSessionFactory sessions, String realmId, ComponentModel config, CleanupReport report) {
		boolean dryRun = isTrue(config, DRY_RUN);
		List<Disabled> disabled = inTransaction(sessions, realmId, (session, realm) -> entityManager(session)
				.createQuery("select u.id, u.username from UserEntity u where u.realmId = :realm and u.enabled = false"
						+ " and u.serviceAccountClientLink is null order by u.username", Object[].class)
				.setParameter("realm", realmId).getResultStream()
				.map(row -> new Disabled((String) row[0], (String) row[1], false))
				.collect(Collectors.toCollection(ArrayList::new)));
		Set<String> lockedOut = lockedOut(sessions, realmId, disabled);
		disabled.removeIf(user -> lockedOut.contains(user.userId()));
		if (isTrue(config, CHECK_STORAGE)) {
			List<Disabled> inStorage = disabledInStorage(sessions, realmId, lockedOut, report);
			inStorage.forEach(user -> lockedOut.remove(user.userId()));
			disabled.addAll(inStorage);
		}
		if (!lockedOut.isEmpty()) {
			report.note(lockedOut.size() + " locked out by brute force protection left alone");
		}
		Set<String> skip = values(config, SKIP_USERS).stream().map(name -> name.toLowerCase(Locale.ROOT))
				.collect(Collectors.toSet());
		disabled.removeIf(user -> skip.contains(user.username()));
		report.note(disabled.size() + " disabled users checked");

		List<Task> tasks = new ArrayList<>();
		for (List<Disabled> part : parts(disabled, QUERY_SIZE)) {
			tasks.addAll(inTransaction(sessions, realmId, (session, realm) -> plan(session, realm, config, part)));
		}
		int waitDays = number(config, WAIT_DAYS, 0);
		if (waitDays > 0) {
			tasks = due(sessions, realmId, tasks, disabled, waitDays, dryRun, report);
		}

		int maxUsers = number(config, MAX_USERS, DEFAULT_MAX_USERS);
		if (tasks.size() > maxUsers) {
			report.problem(tasks.size() + " users would lose something, more than the allowed " + maxUsers
					+ ". Nobody was cleaned up. Look at a dry run; if it is right, raise the limit for one run.");
			if (!dryRun) {
				tasks = List.of();
			}
		}
		if (dryRun) {
			tasks.forEach(task -> LOG.infof("Dry run: disabled user '%s' (%s) would lose %s", task.user().username(),
					task.user().userId(), task.plan()));
			report.cleaned(tasks.size());
		} else {
			report.cleaned(inBatches(sessions, realmId, tasks, UserCleanupFactory::clean, (task, e) -> {
				LOG.warnf(e, "Cleaning up user %s failed", task.user().userId());
				report.problem(task.user().username() + ": " + e.getMessage());
			}));
		}
		if (isTrue(config, GIVE_DEFAULT_ROLE)) {
			Set<String> ids = disabled.stream().map(Disabled::userId).collect(Collectors.toSet());
			giveDefaultRole(sessions, realmId, ids, dryRun, report);
		}
	}

	/**
	 * Brute force protection disables users too, but they have not left. Keycloak notes the reason in an attribute,
	 * or, where the user storage does not allow that, only knows it from the failed sign-ins.
	 */
	private static Set<String> lockedOut(KeycloakSessionFactory sessions, String realmId, List<Disabled> disabled) {
		Set<String> lockedOut = new HashSet<>();
		for (List<Disabled> part : parts(disabled, BATCH)) {
			inTransaction(sessions, realmId, (session, realm) -> {
				BruteForceProtector protector = session.getProvider(BruteForceProtector.class);
				for (Disabled candidate : part) {
					UserModel user = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, candidate.userId());
					if (user != null && protector.isPermanentlyLockedOut(session, realm, user)) {
						lockedOut.add(user.getId());
					}
				}
				return null;
			});
		}
		return lockedOut;
	}

	/**
	 * Users Keycloak's database has as enabled, but who are disabled in LDAP (or another storage) or no longer there.
	 * Of those locked out by brute force protection only the ones who are gone: for the others it cannot be told
	 * whether the lockout or LDAP is the reason.
	 * The storage is asked directly: a normal lookup would delete users who are gone from it.
	 */
	private static List<Disabled> disabledInStorage(KeycloakSessionFactory sessions, String realmId,
			Set<String> lockedOut, CleanupReport report) {
		List<Object[]> users = inTransaction(sessions, realmId, (session, realm) -> entityManager(session)
				.createQuery("select u.id, u.username, u.federationLink, u.enabled from UserEntity u"
						+ " where u.realmId = :realm and u.federationLink is not null order by u.username", Object[].class)
				.setParameter("realm", realmId).getResultStream()
				.filter(row -> (Boolean) row[3] || lockedOut.contains((String) row[0])).toList());
		noteMissingMapper(sessions, realmId, report);
		List<Disabled> found = new ArrayList<>();
		Set<String> unavailable = new HashSet<>();
		for (List<Object[]> part : parts(users, BATCH)) {
			inTransaction(sessions, realmId, (session, realm) -> {
				Map<String, ImportedUserValidation> storages = new HashMap<>();
				for (Object[] row : part) {
					String storageId = (String) row[2];
					if (unavailable.contains(storageId)) {
						continue;
					}
					ImportedUserValidation storage = storages.computeIfAbsent(storageId, id -> storage(session, realm, id));
					UserModel local = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, (String) row[0]);
					if (storage == null || local == null) {
						continue;
					}
					try {
						UserModel user = storage.validate(realm, local);
						boolean disabled = user != null && !lockedOut.contains((String) row[0])
								&& !(user instanceof StorageUnavailableUserModelDelegate) && !user.isEnabled();
						if (user == null || disabled) {
							found.add(new Disabled((String) row[0], (String) row[1], true));
						}
					} catch (RuntimeException e) {
						// asking for each of the others would only wait for the same timeout
						unavailable.add(storageId);
						LOG.warnf(e, "User storage %s cannot be asked for user %s", storageId, row[1]);
						report.problem("The user storage '" + realm.getComponent(storageId).getName()
								+ "' cannot be asked, its users were only partly checked: " + e.getMessage());
					}
				}
				return null;
			});
		}
		return found;
	}

	/** Without it Keycloak does not read userAccountControl, so nobody is ever disabled in Active Directory. */
	private static void noteMissingMapper(KeycloakSessionFactory sessions, String realmId, CleanupReport report) {
		inTransaction(sessions, realmId, (session, realm) -> {
			realm.getComponentsStream(realmId, UserStorageProvider.class.getName())
					.filter(storage -> "ad".equals(storage.get("vendor"))
							&& new UserStorageProviderModel(storage).isEnabled()
							&& realm.getComponentsStream(storage.getId())
									.noneMatch(mapper -> MSAD_MAPPER.equals(mapper.getProviderId())))
					.toList()
					.forEach(storage -> report.problem("'" + storage.getName() + "' has no mapper '" + MSAD_MAPPER
							+ "', so users disabled in Active Directory are not recognized, only deleted ones."));
			return null;
		});
	}

	private static ImportedUserValidation storage(KeycloakSession session, RealmModel realm, String storageId) {
		ComponentModel component = realm.getComponent(storageId);
		if (component == null) {
			return null;
		}
		UserStorageProviderModel model = new UserStorageProviderModel(component);
		ProviderFactory<UserStorageProvider> factory = session.getKeycloakSessionFactory()
				.getProviderFactory(UserStorageProvider.class, model.getProviderId());
		if (!model.isEnabled() || !(factory instanceof UserStorageProviderFactory<?> storageFactory)) {
			return null;
		}
		UserStorageProvider provider = storageFactory.create(session, model);
		session.enlistForClose(provider);
		session.setAttribute(model.getId(), provider); // as Keycloak does it: LDAP mappers look for their provider there
		return provider instanceof ImportedUserValidation validation ? validation : null;
	}

	private static List<Task> plan(KeycloakSession session, RealmModel realm, ComponentModel config, List<Disabled> users) {
		List<String> ids = users.stream().map(Disabled::userId).toList();
		Map<String, List<CleanupPlan.Role>> roles = new HashMap<>();
		Map<String, List<CleanupPlan.Group>> groups = new HashMap<>();
		Map<String, List<String>> links = new HashMap<>();
		EntityManager em = entityManager(session);
		if (isTrue(config, REMOVE_ROLES)) {
			Map<String, CleanupPlan.Role> known = new HashMap<>();
			for (Object[] row : rows(em, "select m.user.id, m.roleId from UserRoleMappingEntity m where m.user.id in :ids", ids)) {
				CleanupPlan.Role role = known.computeIfAbsent((String) row[1], id -> role(realm, id));
				if (role != null) {
					roles.computeIfAbsent((String) row[0], id -> new ArrayList<>()).add(role);
				}
			}
		}
		if (isTrue(config, REMOVE_GROUPS)) {
			Map<String, CleanupPlan.Group> known = new HashMap<>();
			for (Object[] row : rows(em, "select m.user.id, m.groupId from UserGroupMembershipEntity m where m.user.id in :ids", ids)) {
				CleanupPlan.Group group = known.computeIfAbsent((String) row[1], id -> group(realm, id));
				if (group != null) {
					groups.computeIfAbsent((String) row[0], id -> new ArrayList<>()).add(group);
				}
			}
		}
		if (isTrue(config, REMOVE_LINKS)) {
			rows(em, "select f.user.id, f.identityProvider from FederatedIdentityEntity f where f.user.id in :ids", ids)
					.forEach(row -> links.computeIfAbsent((String) row[0], id -> new ArrayList<>()).add((String) row[1]));
		}

		CleanupPlan.Keep keep = keep(realm, config);
		return users.stream()
				.map(user -> new Task(user, CleanupPlan.of(roles.getOrDefault(user.userId(), List.of()),
						groups.getOrDefault(user.userId(), List.of()), links.getOrDefault(user.userId(), List.of()), keep)))
				.filter(task -> !task.plan().isEmpty())
				.toList();
	}

	private static List<Object[]> rows(EntityManager em, String query, List<String> ids) {
		return em.createQuery(query, Object[].class).setParameter("ids", ids).getResultList();
	}

	private static CleanupPlan.Role role(RealmModel realm, String id) {
		RoleModel role = realm.getRoleById(id);
		return role == null ? null : new CleanupPlan.Role(id, role.getName(), role.isClientRole()
				? realm.getClientById(role.getContainerId()).getClientId() : null);
	}

	private static CleanupPlan.Group group(RealmModel realm, String id) {
		GroupModel group = realm.getGroupById(id); // null for the groups Keycloak uses for organizations
		return group == null || group.getType() != GroupModel.Type.REALM ? null
				: new CleanupPlan.Group(id, KeycloakModelUtils.buildGroupPath(group));
	}

	private static CleanupPlan.Keep keep(RealmModel realm, ComponentModel config) {
		Set<String> roleIds = new HashSet<>();
		addWithComposites(realm.getDefaultRole(), roleIds);
		return new CleanupPlan.Keep(roleIds, values(config, KEEP_ROLES),
				realm.getDefaultGroupsStream().map(GroupModel::getId).collect(Collectors.toSet()),
				values(config, KEEP_GROUPS));
	}

	private static void addWithComposites(RoleModel role, Set<String> ids) {
		if (role != null && ids.add(role.getId()) && role.isComposite()) {
			role.getCompositesStream().toList().forEach(child -> addWithComposites(child, ids));
		}
	}

	/** Leaves the tasks whose user has been disabled long enough, and keeps the notes on the users up to date. */
	private static List<Task> due(KeycloakSessionFactory sessions, String realmId, List<Task> tasks,
			List<Disabled> disabled, int waitDays, boolean dryRun, CleanupReport report) {
		Map<String, Long> since = new HashMap<>();
		inTransaction(sessions, realmId, (session, realm) -> {
			entityManager(session).createQuery("select a.user.id, a.value from UserAttributeEntity a where a.name = :name"
					+ " and a.user.realmId = :realm", Object[].class)
					.setParameter("name", DISABLED_SINCE).setParameter("realm", realmId).getResultList()
					.forEach(row -> since.put((String) row[0], Long.valueOf((String) row[1])));
			return null;
		});
		long now = Time.currentTimeMillis();
		List<Task> due = new ArrayList<>();
		List<String> firstSeen = new ArrayList<>();
		int waiting = 0;
		for (Task task : tasks) {
			Long start = since.get(task.user().userId());
			if (start != null && now - start >= TimeUnit.DAYS.toMillis(waitDays)) {
				due.add(task);
				continue;
			}
			waiting++;
			if (start == null) {
				firstSeen.add(task.user().userId());
			}
		}
		if (waiting > 0) {
			report.note(waiting + " waiting for " + waitDays + " days to pass");
		}
		if (!dryRun) {
			Set<String> enabledAgain = new LinkedHashSet<>(since.keySet());
			disabled.forEach(user -> enabledAgain.remove(user.userId()));
			BiConsumer<String, RuntimeException> failed = (userId, e) -> report
					.problem("User " + userId + ": " + e.getMessage());
			inBatches(sessions, realmId, firstSeen, (session, realm, userId) -> setSince(session, realm, userId, now), failed);
			inBatches(sessions, realmId, List.copyOf(enabledAgain),
					(session, realm, userId) -> setSince(session, realm, userId, null), failed);
		}
		return due;
	}

	private static void setSince(KeycloakSession session, RealmModel realm, String userId, Long time) {
		UserModel user = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, userId);
		if (user != null) {
			if (time == null) {
				user.removeAttribute(DISABLED_SINCE);
			} else {
				user.setSingleAttribute(DISABLED_SINCE, String.valueOf(time));
			}
			evict(session, realm, user);
		}
	}

	private static void clean(KeycloakSession session, RealmModel realm, Task task) {
		// local storage: read-only LDAP users can be changed, and LDAP is not asked for each of them
		UserModel user = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, task.user().userId());
		if (user == null || user.isEnabled() && !task.user().inStorage()) {
			return; // deleted or enabled since the plan was made
		}
		if (user.isEnabled()) {
			// so that the other syncs see it too; the next LDAP sync enables a user who is enabled in LDAP
			user.setEnabled(false);
		}
		CleanupPlan plan = task.plan();
		plan.roles().forEach(planned -> {
			RoleModel role = realm.getRoleById(planned.id());
			if (role != null) {
				user.deleteRoleMapping(role);
			}
		});
		plan.groups().forEach(planned -> {
			GroupModel group = realm.getGroupById(planned.id());
			if (group != null) {
				user.leaveGroup(group);
			}
		});
		plan.links().forEach(alias -> session.users().removeFederatedIdentity(realm, user, alias));
		user.removeAttribute(DISABLED_SINCE);
		evict(session, realm, user);
		record(session, realm, user, plan);
		LOG.infof("Cleaned up disabled user '%s' (%s): removed %s", user.getUsername(), user.getId(), plan);
	}

	/** An admin event with everything that was removed, to look up or restore later. */
	private static void record(KeycloakSession session, RealmModel realm, UserModel user, CleanupPlan plan) {
		EventStoreProvider store = session.getProvider(EventStoreProvider.class);
		if (!realm.isAdminEventsEnabled() || store == null) {
			return;
		}
		Map<String, Object> removed = new LinkedHashMap<>();
		removed.put("username", user.getUsername());
		removed.put("removedRoles", plan.roles().stream().map(CleanupPlan.Role::label).toList());
		removed.put("removedGroups", plan.groups().stream().map(CleanupPlan.Group::path).toList());
		removed.put("removedIdentityProviderLinks", plan.links());
		AuthDetails actor = new AuthDetails();
		actor.setRealmId(realm.getId());
		AdminEvent event = new AdminEvent();
		event.setId(KeycloakModelUtils.generateId());
		event.setTime(Time.currentTimeMillis());
		event.setRealmId(realm.getId());
		event.setAuthDetails(actor);
		event.setOperationType(OperationType.UPDATE);
		event.setResourceType(ResourceType.USER);
		event.setResourcePath("users/" + user.getId());
		event.setDetails(Map.of("source", ID));
		try {
			event.setRepresentation(JsonSerialization.writeValueAsString(removed));
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
		store.onEvent(event, realm.isAdminEventsDetailsEnabled());
	}

	/** For users who lost the default role, e.g. to an earlier cleanup, and are enabled (again). */
	private static void giveDefaultRole(KeycloakSessionFactory sessions, String realmId, Set<String> disabled,
			boolean dryRun, CleanupReport report) {
		List<Object[]> users = inTransaction(sessions, realmId, (session, realm) -> entityManager(session)
				.createQuery("select u.id, u.username from UserEntity u where u.realmId = :realm and u.enabled = true"
						+ " and u.serviceAccountClientLink is null and not exists (select m from UserRoleMappingEntity m"
						+ " where m.user = u and m.roleId = :role)", Object[].class)
				.setParameter("realm", realmId).setParameter("role", realm.getDefaultRole().getId()).getResultList())
				.stream().filter(row -> !disabled.contains((String) row[0])).toList();
		if (dryRun) {
			users.forEach(row -> LOG.infof("Dry run: user '%s' (%s) would get the default role", row[1], row[0]));
			report.givenDefaultRole(users.size());
			return;
		}
		report.givenDefaultRole(inBatches(sessions, realmId, users, (session, realm, row) -> {
			UserModel user = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, (String) row[0]);
			if (user != null) {
				user.grantRole(realm.getDefaultRole());
				evict(session, realm, user);
				LOG.infof("Gave the default role to user '%s' (%s)", row[1], row[0]);
			}
		}, (row, e) -> report.problem(row[1] + ": " + e.getMessage())));
	}

	private static void evict(KeycloakSession session, RealmModel realm, UserModel user) {
		UserCache cache = UserStorageUtil.userCache(session);
		if (cache != null) {
			cache.evict(realm, user);
		}
	}

	private static <T> T inTransaction(KeycloakSessionFactory sessions, String realmId,
			BiFunction<KeycloakSession, RealmModel, T> work) {
		return KeycloakModelUtils.runJobInTransactionWithResult(sessions, session -> {
			RealmModel realm = session.realms().getRealm(realmId);
			session.getContext().setRealm(realm);
			return work.apply(session, realm);
		});
	}

	private interface ItemAction<T> {
		void apply(KeycloakSession session, RealmModel realm, T item);
	}

	/** {@value #BATCH} items per transaction; a failed batch is repeated one by one. Returns the number processed. */
	private static <T> int inBatches(KeycloakSessionFactory sessions, String realmId, List<T> items,
			ItemAction<T> action, BiConsumer<T, RuntimeException> failed) {
		int done = 0;
		for (List<T> batch : parts(items, BATCH)) {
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

	private static <T> void apply(KeycloakSessionFactory sessions, String realmId, List<T> items, ItemAction<T> action) {
		inTransaction(sessions, realmId, (session, realm) -> {
			items.forEach(item -> action.apply(session, realm, item));
			return null;
		});
	}

	private static <T> List<List<T>> parts(List<T> items, int size) {
		List<List<T>> parts = new ArrayList<>();
		for (int from = 0; from < items.size(); from += size) {
			parts.add(items.subList(from, Math.min(from + size, items.size())));
		}
		return parts;
	}

	private static EntityManager entityManager(KeycloakSession session) {
		return session.getProvider(JpaConnectionProvider.class).getEntityManager();
	}

	private static boolean isTrue(ComponentModel config, String name) {
		return Boolean.parseBoolean(config.get(name));
	}

	private static Set<String> values(ComponentModel config, String name) {
		return config.getConfig().getOrDefault(name, List.of()).stream()
				.filter(value -> value != null && !value.isBlank()).map(String::trim)
				.collect(Collectors.toCollection(LinkedHashSet::new));
	}

	private static int number(ComponentModel config, String name, int defaultValue) {
		String value = config.get(name);
		if (value == null || value.isBlank()) {
			return defaultValue;
		}
		try {
			int number = Integer.parseInt(value.trim());
			if (number >= 0) {
				return number;
			}
		} catch (NumberFormatException e) {
			// reported below
		}
		throw invalid("'" + value + "' is not a whole number of 0 or more.");
	}

	private static ComponentValidationException invalid(String text) {
		return new ComponentValidationException("userCleanupMessage", text);
	}
}
