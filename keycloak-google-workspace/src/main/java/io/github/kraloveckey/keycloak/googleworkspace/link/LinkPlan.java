package io.github.kraloveckey.keycloak.googleworkspace.link;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import io.github.kraloveckey.keycloak.googleworkspace.google.GoogleDirectory;

/**
 * Decides which users get which Google account. A link lets the owner of the Google account sign in as the user, so
 * everything ambiguous is refused.
 *
 * @param changes   links to create or replace
 * @param conflicts users that cannot be linked, with the reason
 * @param notFound  usernames whose address is unknown to Google Workspace
 * @param suspended usernames whose Google account is suspended
 * @param noAddress number of users without any address
 */
record LinkPlan(List<Change> changes, List<String> conflicts, List<String> notFound, List<String> suspended,
		int noAddress) {

	/** @param attributeMail value of the mail attribute, {@code null} when empty */
	record Candidate(String userId, String username, String attributeMail, String email) {
	}

	record Link(String userId, String googleId) {
	}

	/** @param replacedGoogleId the user's present link that is replaced, {@code null} if there is none */
	record Change(String userId, String username, String googleId, String googleAddress, String replacedGoogleId) {
	}

	private record Match(Candidate user, GoogleDirectory.User google, boolean byAttribute) {
	}

	/**
	 * @param useEmail use the user's e-mail when the mail attribute is empty; such a match only creates links, it
	 *                 never replaces one
	 * @param replace  replace links that point to another Google account than the mail attribute says
	 */
	static LinkPlan of(List<Candidate> candidates, List<Link> links, Collection<GoogleDirectory.User> googleUsers,
			boolean useEmail, boolean replace) {
		LinkPlan plan = new LinkPlan(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>(),
				0);
		Map<String, GoogleDirectory.User> byAddress = new HashMap<>();
		googleUsers.forEach(user -> user.addresses().forEach(address -> byAddress.put(address, user)));
		Map<String, String> linkOf = new HashMap<>();
		Map<String, Set<String>> ownersOf = new HashMap<>();
		for (Link link : links) {
			linkOf.put(link.userId(), link.googleId());
			ownersOf.computeIfAbsent(link.googleId(), id -> new HashSet<>()).add(link.userId());
		}

		int noAddress = 0;
		Map<String, List<Match>> matches = new HashMap<>();
		List<Match> ordered = new ArrayList<>();
		for (Candidate user : candidates) {
			String attribute = normalize(user.attributeMail());
			String address = attribute != null ? attribute : useEmail ? normalize(user.email()) : null;
			if (address == null) {
				noAddress++;
				continue;
			}
			GoogleDirectory.User google = byAddress.get(address);
			if (google == null) {
				plan.notFound.add(user.username());
				continue;
			}
			Match match = new Match(user, google, attribute != null);
			ordered.add(match);
			matches.computeIfAbsent(google.id(), id -> new ArrayList<>()).add(match);
		}

		for (Match match : ordered) {
			Candidate user = match.user();
			String googleId = match.google().id();
			String present = linkOf.get(user.userId());
			if (googleId.equals(present)) {
				if (ownersOf.get(googleId).size() > 1) {
					plan.conflicts.add(user.username() + ": Google account " + match.google().primaryEmail()
							+ " is linked to several users of the realm, nobody can sign in with it");
				}
				continue;
			}
			if (match.google().suspended()) {
				plan.suspended.add(user.username());
				continue;
			}
			if (matches.get(googleId).size() > 1) {
				plan.conflicts.add(user.username() + ": Google account " + match.google().primaryEmail()
						+ " matches several users: " + matches.get(googleId).stream().map(m -> m.user().username()).toList());
				continue;
			}
			if (ownersOf.containsKey(googleId)) {
				plan.conflicts.add(user.username() + ": Google account " + match.google().primaryEmail()
						+ " is already linked to the user with ID " + String.join(", ", ownersOf.get(googleId)));
				continue;
			}
			if (present != null && !match.byAttribute()) {
				continue;
			}
			if (present != null && !replace) {
				plan.conflicts.add(user.username() + ": is linked to another Google account than "
						+ match.google().primaryEmail() + ", and replacing links is off");
				continue;
			}
			plan.changes.add(new Change(user.userId(), user.username(), googleId, match.google().primaryEmail(), present));
		}
		return new LinkPlan(plan.changes, plan.conflicts, plan.notFound, plan.suspended, noAddress);
	}

	private static String normalize(String address) {
		return address == null || address.isBlank() ? null : address.trim().toLowerCase(Locale.ROOT);
	}
}
