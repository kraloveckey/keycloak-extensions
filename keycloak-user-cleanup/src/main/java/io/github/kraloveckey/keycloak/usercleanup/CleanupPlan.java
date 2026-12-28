package io.github.kraloveckey.keycloak.usercleanup;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * What one disabled user loses.
 *
 * @param roles  roles granted directly
 * @param groups direct memberships
 * @param links  aliases of the linked identity providers
 */
record CleanupPlan(List<Role> roles, List<Group> groups, List<String> links) {

	/** @param clientId {@code null} for a realm role */
	record Role(String id, String name, String clientId) {

		/** The way roles are written in the settings: {@code role} or {@code client-id/role}. */
		String label() {
			return clientId == null ? name : clientId + "/" + name;
		}
	}

	record Group(String id, String path) {
	}

	/**
	 * What to keep.
	 *
	 * @param roleIds    the realm's default role and all roles in it
	 * @param roleLabels roles from the settings
	 * @param groupIds   the realm's default groups
	 * @param groupPaths groups from the settings
	 */
	record Keep(Set<String> roleIds, Set<String> roleLabels, Set<String> groupIds, Set<String> groupPaths) {
	}

	static CleanupPlan of(Collection<Role> roles, Collection<Group> groups, Collection<String> links, Keep keep) {
		return new CleanupPlan(
				roles.stream().filter(role -> !keep.roleIds().contains(role.id())
						&& !keep.roleLabels().contains(role.label())).toList(),
				groups.stream().filter(group -> !keep.groupIds().contains(group.id())
						&& !keep.groupPaths().contains(group.path())).toList(),
				new ArrayList<>(links));
	}

	boolean isEmpty() {
		return roles.isEmpty() && groups.isEmpty() && links.isEmpty();
	}

	@Override
	public String toString() {
		return "roles " + roles.stream().map(Role::label).toList() + ", groups " + groups.stream().map(Group::path).toList()
				+ ", links " + links;
	}
}
