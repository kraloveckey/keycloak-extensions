package io.github.kraloveckey.keycloak.googleworkspace.group;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;
import org.keycloak.models.cache.UserCache;
import org.keycloak.models.utils.KeycloakModelUtils;
import org.keycloak.provider.ProviderConfigProperty;
import org.keycloak.storage.UserStoragePrivateUtil;
import org.keycloak.storage.UserStorageUtil;

import io.github.kraloveckey.keycloak.googleworkspace.AbstractSyncFactory;
import io.github.kraloveckey.keycloak.googleworkspace.ChangeRecorder;
import io.github.kraloveckey.keycloak.googleworkspace.SyncReport;
import io.github.kraloveckey.keycloak.googleworkspace.google.GoogleDirectory;
import io.github.kraloveckey.keycloak.googleworkspace.google.GoogleException;

/**
 * Makes the members of Keycloak groups those of Google groups, nested groups included.
 * <p>
 * People are matched by their Google user ID, the one stored in the identity provider link. Nothing is removed from
 * a group unless all its Google groups were read completely and the safeguard allows it.
 */
public class GroupSyncFactory extends AbstractSyncFactory {

	public static final String ID = "google-group-sync";

	public static final String MAPPINGS = "groupMappings";
	public static final String PATTERN = "groupPattern";
	public static final String PARENT = "groupParent";
	public static final String NAMING = "groupNaming";
	public static final String MAX_REMOVAL_PERCENT = "maxRemovalPercent";
	public static final String ALWAYS_ALLOWED_REMOVALS = "alwaysAllowedRemovals";

	public static final String APPROVED_REMOVALS = "approvedRemovals";

	static final String NAMING_LOCAL_PART = "name before @";
	static final String NAMING_ADDRESS = "whole address";

	/** Attribute of the groups created by the rule: ID of the Google group, which survives a change of address. */
	static final String GOOGLE_GROUP_ID = "google-group-id";

	private static final int QUERY_SIZE = 500;
	private static final int DEFAULT_MAX_REMOVAL_PERCENT = 20;
	private static final int DEFAULT_ALWAYS_ALLOWED_REMOVALS = 5;

	private static final ChangeRecorder EVENTS = new ChangeRecorder(ID);

	private static final Logger LOG = Logger.getLogger(GroupSyncFactory.class);

	/** @param groupId {@code null} while the Keycloak group does not exist */
	private record Target(String path, String groupId, List<String> googleGroups, GoogleDirectory.Group toCreate) {
	}

	@Override
	public String getId() {
		return ID;
	}

	@Override
	public String getHelpText() {
		return "Syncs the members of Google Workspace groups, nested groups included, to Keycloak groups.";
	}

	@Override
	public List<ProviderConfigProperty> getConfigProperties() {
		return dryRunSetting(googleSettings()
				.property().name(MAPPINGS).label("googleGroupSyncMappings").helpText("googleGroupSyncMappingsHelp")
				.type(ProviderConfigProperty.MULTIVALUED_STRING_TYPE).add()
				.property().name(PATTERN).label("googleGroupSyncPattern").helpText("googleGroupSyncPatternHelp")
				.type(ProviderConfigProperty.STRING_TYPE).add()
				.property().name(PARENT).label("googleGroupSyncParent").helpText("googleGroupSyncParentHelp")
				.type(ProviderConfigProperty.STRING_TYPE).add()
				.property().name(NAMING).label("googleGroupSyncNaming").helpText("googleGroupSyncNamingHelp")
				.type(ProviderConfigProperty.LIST_TYPE).options(NAMING_LOCAL_PART, NAMING_ADDRESS)
				.defaultValue(NAMING_LOCAL_PART).add()
				.property().name(MAX_REMOVAL_PERCENT).label("googleGroupSyncMaxRemoval")
				.helpText("googleGroupSyncMaxRemovalHelp").type(ProviderConfigProperty.STRING_TYPE)
				.defaultValue(String.valueOf(DEFAULT_MAX_REMOVAL_PERCENT)).add()
				.property().name(ALWAYS_ALLOWED_REMOVALS).label("googleGroupSyncAlwaysAllowed")
				.helpText("googleGroupSyncAlwaysAllowedHelp").type(ProviderConfigProperty.STRING_TYPE)
				.defaultValue(String.valueOf(DEFAULT_ALWAYS_ALLOWED_REMOVALS)).add()
				.property().name(APPROVED_REMOVALS).label("googleGroupSyncApproved")
				.helpText("googleGroupSyncApprovedHelp").type(ProviderConfigProperty.MULTIVALUED_STRING_TYPE).add())
				.build();
	}

	@Override
	protected void validate(ComponentModel config) throws GoogleException {
		Map<String, List<String>> mappings = GroupMapping.parse(config.getConfig().get(MAPPINGS));
		Pattern pattern = pattern(config);
		if (mappings.isEmpty() && pattern == null) {
			throw new GoogleException("Set at least one group mapping or a pattern.");
		}
		if (pattern != null && text(config, PARENT) == null) {
			throw new GoogleException("The pattern needs a parent group for the groups it creates.");
		}
		number(config, MAX_REMOVAL_PERCENT, DEFAULT_MAX_REMOVAL_PERCENT, 100);
		number(config, ALWAYS_ALLOWED_REMOVALS, DEFAULT_ALWAYS_ALLOWED_REMOVALS, Integer.MAX_VALUE);
	}

	private static Pattern pattern(ComponentModel config) throws GoogleException {
		String pattern = text(config, PATTERN);
		try {
			return pattern == null ? null : Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
		} catch (PatternSyntaxException e) {
			throw new GoogleException("The pattern is not a valid regular expression: " + e.getDescription() + ".");
		}
	}

	@Override
	protected void sync(KeycloakSessionFactory sessions, String realmId, ComponentModel config, SyncReport report)
			throws GoogleException {
		boolean dryRun = isTrue(config, DRY_RUN);
		String alias = text(config, IDENTITY_PROVIDER);
		Map<String, List<String>> mappings = GroupMapping.parse(config.getConfig().get(MAPPINGS));
		Pattern pattern = pattern(config);
		int maxPercent = number(config, MAX_REMOVAL_PERCENT, DEFAULT_MAX_REMOVAL_PERCENT, 100);
		int alwaysAllowed = number(config, ALWAYS_ALLOWED_REMOVALS, DEFAULT_ALWAYS_ALLOWED_REMOVALS, Integer.MAX_VALUE);

		try (KeycloakSession http = sessions.create()) {
			GoogleDirectory directory = directory(http, config, pattern == null
					? List.of(GoogleDirectory.SCOPE_MEMBERS)
					: List.of(GoogleDirectory.SCOPE_MEMBERS, GoogleDirectory.SCOPE_GROUPS));
			List<GoogleDirectory.Group> matching = pattern == null ? List.of() : directory.groups().stream()
					.filter(group -> pattern.matcher(group.email()).matches())
					.sorted(Comparator.comparing(GoogleDirectory.Group::email))
					.toList();

			GoogleException[] missing = new GoogleException[1];
			Map<String, Set<String>> usersByGoogleId = new HashMap<>();
			List<Target> targets = inTransaction(sessions, realmId, (session, realm) -> {
				try {
					requireIdentityProvider(session, alias);
				} catch (GoogleException e) {
					missing[0] = e;
					return List.<Target>of();
				}
				for (Object[] link : links(session, realm, alias)) {
					usersByGoogleId.computeIfAbsent((String) link[1], id -> new HashSet<>()).add((String) link[0]);
				}
				List<Target> found = mappedTargets(session, realm, mappings, report);
				if (pattern != null) {
					found.addAll(ruleTargets(session, realm, config, mappings, matching, report));
				}
				return found;
			});
			if (missing[0] != null) {
				throw missing[0];
			}

			Set<String> unknown = new HashSet<>();
			for (Target target : targets) {
				syncGroup(sessions, realmId, directory, target, usersByGoogleId, unknown, config, maxPercent,
						alwaysAllowed, dryRun, report);
			}
			report.note(targets.size() + " groups");
			if (!unknown.isEmpty()) {
				report.note(unknown.size() + " people in Google groups have no linked Keycloak user");
			}
		}
	}

	/** Explicitly mapped groups have to exist: a typo must not create a group. */
	private static List<Target> mappedTargets(KeycloakSession session, RealmModel realm,
			Map<String, List<String>> mappings, SyncReport report) {
		List<Target> targets = new ArrayList<>();
		mappings.forEach((path, addresses) -> {
			GroupModel group = KeycloakModelUtils.findGroupByPath(session, realm, path);
			if (group == null) {
				report.problem("Keycloak group " + path + " does not exist.");
			} else {
				targets.add(new Target(path, group.getId(), addresses, null));
			}
		});
		return targets;
	}

	private static List<Target> ruleTargets(KeycloakSession session, RealmModel realm, ComponentModel config,
			Map<String, List<String>> mappings, List<GoogleDirectory.Group> matching, SyncReport report) {
		String parentPath = text(config, PARENT);
		GroupModel parent = KeycloakModelUtils.findGroupByPath(session, realm, parentPath);
		if (parent == null) {
			report.problem("Parent group " + parentPath + " does not exist.");
			return List.of();
		}
		boolean wholeAddress = NAMING_ADDRESS.equals(config.get(NAMING));
		Set<String> mappedAddresses = mappings.values().stream().flatMap(List::stream).collect(Collectors.toSet());

		Map<String, GroupModel> byGoogleId = new HashMap<>();
		Map<String, GroupModel> byName = new HashMap<>();
		parent.getSubGroupsStream().forEach(group -> {
			byName.put(group.getName(), group);
			String googleId = group.getFirstAttribute(GOOGLE_GROUP_ID);
			if (googleId != null) {
				byGoogleId.put(googleId, group);
			}
		});

		Map<String, Target> targets = new LinkedHashMap<>();
		for (GoogleDirectory.Group google : matching) {
			GroupModel known = byGoogleId.remove(google.id());
			if (mappedAddresses.contains(google.email())) {
				continue;
			}
			String name = known != null ? known.getName()
					: wholeAddress ? google.email() : google.email().substring(0, google.email().indexOf('@'));
			String path = KeycloakModelUtils.buildGroupPath(parent) + "/" + name;
			GroupModel sameName = byName.get(name);
			if (targets.containsKey(name) || known == null && sameName != null) {
				report.problem("Google group " + google.email() + " needs the Keycloak group " + path
						+ ", which exists already and does not belong to it.");
				continue;
			}
			targets.put(name, new Target(path, known == null ? null : known.getId(), List.of(google.id()),
					known == null ? google : null));
		}
		byGoogleId.values().forEach(gone -> report.problem("The Google group of "
				+ KeycloakModelUtils.buildGroupPath(gone) + " no longer exists or does not match the pattern."
				+ " Its members were left as they are: delete the Keycloak group if it is not needed."));
		return copy(targets.values());
	}

	private void syncGroup(KeycloakSessionFactory sessions, String realmId, GoogleDirectory directory, Target target,
			Map<String, Set<String>> usersByGoogleId, Set<String> unknown, ComponentModel config, int maxPercent,
			int alwaysAllowed, boolean dryRun, SyncReport report) throws GoogleException {
		Set<String> wanted = new HashSet<>();
		Set<String> addresses = new HashSet<>();
		boolean complete = true;
		for (String googleGroup : target.googleGroups()) {
			try {
				GoogleDirectory.Members members = directory.members(googleGroup);
				for (String googleId : members.userIds()) {
					Set<String> users = usersByGoogleId.get(googleId);
					if (users == null) {
						unknown.add(googleId);
					} else {
						wanted.addAll(users);
					}
				}
				addresses.addAll(members.addresses());
				if (members.wholeOrganization()) {
					complete = false;
					report.problem(target.path() + ": " + googleGroup + " contains \"all users of the organization\","
							+ " which Google does not list. Nobody was removed.");
				}
			} catch (GoogleException e) {
				if (e.unavailable()) {
					throw e; // the remaining groups would fail as well, after waiting for each of them
				}
				complete = false;
				report.problem(target.path() + ": " + googleGroup + " could not be read, nobody was removed. "
						+ e.getMessage());
			}
		}

		String groupId = target.groupId();
		if (groupId == null) {
			report.increaseUpdated();
			if (!dryRun) {
				groupId = create(sessions, realmId, config, target);
			}
		}

		String existing = groupId;
		boolean mayRemove = complete;
		boolean approved = approvedRemovals(config).contains(target.path());
		MembershipPlan plan = inTransaction(sessions, realmId, (session, realm) -> {
			Set<String> current = existing == null ? new HashSet<>() : new HashSet<>(entityManager(session)
					.createQuery("select m.user.id from UserGroupMembershipEntity m where m.groupId = :group", String.class)
					.setParameter("group", existing).getResultList());
			Set<String> stay = new HashSet<>(wanted);
			if (mayRemove) {
				keepUnlinkedMembers(session, realm, config, current, stay, addresses, usersByGoogleId);
			} else {
				stay.addAll(current);
			}
			// whoever cleans up after disabled users must not find them back in their groups
			stay.removeAll(disabledUsers(session, realm, stay, current));
			return MembershipPlan.of(stay, current, approved ? 100 : maxPercent, alwaysAllowed);
		});

		if (plan.removalBlocked()) {
			report.problem(target.path() + ": " + plan.unwanted() + " members are no longer in the Google group, more"
					+ " than the allowed " + maxPercent + "%. Nobody was removed. If this is right, add " + target.path()
					+ " to \"Approved large removals\" and sync again.");
		}
		if (dryRun) {
			report.setAdded(report.getAdded() + plan.add().size());
			report.setRemoved(report.getRemoved() + plan.remove().size());
			if (!plan.add().isEmpty() || !plan.remove().isEmpty()) {
				LOG.infof("Dry run, %s: would add %s, remove %s", target.path(), usernames(sessions, realmId, plan.add()),
						usernames(sessions, realmId, plan.remove()));
			}
			return;
		}
		report.setAdded(report.getAdded() + change(sessions, realmId, existing, target.path(), plan.add(), true, report));
		report.setRemoved(
				report.getRemoved() + change(sessions, realmId, existing, target.path(), plan.remove(), false, report));
		if (approved && mayRemove) {
			withdrawApproval(sessions, realmId, config, target.path());
		}
	}

	private static Set<String> approvedRemovals(ComponentModel config) {
		return config.getConfig().getOrDefault(APPROVED_REMOVALS, List.of()).stream()
				.filter(path -> path != null && !path.isBlank()).map(String::trim).collect(Collectors.toSet());
	}

	/** An approval is for one run: the safeguard is back for the next one. */
	private static void withdrawApproval(KeycloakSessionFactory sessions, String realmId, ComponentModel config,
			String path) {
		inTransaction(sessions, realmId, (session, realm) -> {
			ComponentModel stored = realm.getComponent(config.getId());
			if (stored != null) {
				stored.getConfig().put(APPROVED_REMOVALS, stored.getConfig().getOrDefault(APPROVED_REMOVALS, List.of())
						.stream().filter(entry -> entry != null && !entry.trim().equals(path)).toList());
				realm.updateComponent(stored);
				LOG.infof("The approved large removal for group %s was used", path);
			}
			return null;
		});
	}

	/** Users to add that are disabled in Keycloak. Those who are members already are left to the group's Google side. */
	private static Set<String> disabledUsers(KeycloakSession session, RealmModel realm, Set<String> wanted,
			Set<String> current) {
		List<String> toAdd = wanted.stream().filter(id -> !current.contains(id)).toList();
		Set<String> disabled = new HashSet<>();
		for (int from = 0; from < toAdd.size(); from += QUERY_SIZE) {
			disabled.addAll(entityManager(session).createQuery("select u.id from UserEntity u where u.realmId = :realm"
					+ " and u.enabled = false and u.id in :ids", String.class)
					.setParameter("realm", realm.getId())
					.setParameter("ids", toAdd.subList(from, Math.min(from + QUERY_SIZE, toAdd.size())))
					.getResultList());
		}
		return disabled;
	}

	/**
	 * A member without an identity provider link cannot be matched by Google ID. If their address is in the Google
	 * group they belong there, so a lost link does not cost anybody their access.
	 */
	private static void keepUnlinkedMembers(KeycloakSession session, RealmModel realm, ComponentModel config,
			Set<String> current, Set<String> stay, Set<String> addresses, Map<String, Set<String>> usersByGoogleId) {
		Set<String> linked = usersByGoogleId.values().stream().flatMap(Set::stream).collect(Collectors.toSet());
		String mailAttribute = text(config, MAIL_ATTRIBUTE);
		for (String userId : current) {
			if (stay.contains(userId) || linked.contains(userId)) {
				continue;
			}
			UserModel user = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, userId);
			if (user == null) {
				continue;
			}
			String mail = mailAttribute == null ? null : user.getFirstAttribute(mailAttribute);
			if (mail == null || mail.isBlank()) {
				mail = user.getEmail();
			}
			if (mail != null && addresses.contains(mail.trim().toLowerCase(Locale.ROOT))) {
				stay.add(userId);
			}
		}
	}

	private static List<String> usernames(KeycloakSessionFactory sessions, String realmId, List<String> userIds) {
		List<String> usernames = new ArrayList<>();
		for (int from = 0; from < userIds.size(); from += BATCH) {
			List<String> ids = userIds.subList(from, Math.min(from + BATCH, userIds.size()));
			usernames.addAll(inTransaction(sessions, realmId, (session, realm) -> entityManager(session)
					.createQuery("select u.username from UserEntity u where u.id in :ids", String.class)
					.setParameter("ids", ids).getResultList()));
		}
		usernames.sort(null);
		return usernames;
	}

	private static String create(KeycloakSessionFactory sessions, String realmId, ComponentModel config, Target target) {
		return inTransaction(sessions, realmId, (session, realm) -> {
			GroupModel parent = Objects.requireNonNull(
					KeycloakModelUtils.findGroupByPath(session, realm, text(config, PARENT)));
			GroupModel group = realm.createGroup(target.path().substring(target.path().lastIndexOf('/') + 1), parent);
			group.setSingleAttribute(GOOGLE_GROUP_ID, target.toCreate().id());
			EVENTS.record(session, realm, OperationType.CREATE, ResourceType.GROUP, "groups/" + group.getId(),
					Map.of("id", group.getId(), "name", group.getName(), "path", target.path(), "googleGroup",
							target.toCreate().email()));
			LOG.infof("Created group %s for Google group %s", target.path(), target.toCreate().email());
			return group.getId();
		});
	}

	private static int change(KeycloakSessionFactory sessions, String realmId, String groupId, String path,
			List<String> userIds, boolean join, SyncReport report) {
		return inBatches(sessions, realmId, userIds, (session, realm, userId) -> {
			// local storage: read-only LDAP users can be changed, and LDAP is not asked for each of them
			UserModel user = UserStoragePrivateUtil.userLocalStorage(session).getUserById(realm, userId);
			GroupModel group = realm.getGroupById(groupId);
			if (user == null || group == null) {
				return;
			}
			if (join) {
				user.joinGroup(group);
			} else {
				user.leaveGroup(group);
			}
			UserCache cache = UserStorageUtil.userCache(session);
			if (cache != null) {
				cache.evict(realm, user);
			}
			EVENTS.membership(session, realm, user, group, join);
			LOG.infof("%s user '%s' (%s) %s group %s", join ? "Added" : "Removed", user.getUsername(), userId,
					join ? "to" : "from", path);
		}, (userId, e) -> {
			LOG.warnf(e, "Changing membership of user %s in group %s failed", userId, path);
			report.problem(path + ": changing the membership of user " + userId + " failed: " + e.getMessage());
		});
	}
}
