package io.github.kraloveckey.keycloak.googleworkspace.group;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * What has to change in one Keycloak group.
 *
 * @param add            user IDs to add
 * @param remove         user IDs to remove; empty when {@code removalBlocked}
 * @param unwanted       number of members that are not in the Google group
 * @param removalBlocked the safeguard stopped the removals
 */
record MembershipPlan(List<String> add, List<String> remove, int unwanted, boolean removalBlocked) {

	/**
	 * @param wanted        user IDs that belong into the group
	 * @param current       user IDs in the group now
	 * @param maxPercent    largest share of the current members one run may remove
	 * @param alwaysAllowed that many removals are fine whatever the share, for small groups
	 */
	static MembershipPlan of(Set<String> wanted, Set<String> current, int maxPercent, int alwaysAllowed) {
		List<String> add = new ArrayList<>(wanted);
		add.removeAll(current);
		List<String> remove = new ArrayList<>(current);
		remove.removeAll(wanted);
		int unwanted = remove.size();
		boolean blocked = unwanted > alwaysAllowed && unwanted * 100L > (long) maxPercent * current.size();
		return new MembershipPlan(add, blocked ? List.of() : remove, unwanted, blocked);
	}
}
