package io.github.kraloveckey.keycloak.googleworkspace.link;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.github.kraloveckey.keycloak.googleworkspace.google.GoogleDirectory;

public class LinkPlanTest {

	private static final List<GoogleDirectory.User> GOOGLE = List.of(
			new GoogleDirectory.User("1", "ann@example.com", Set.of("ann@example.com", "a.smith@example.com"), false),
			new GoogleDirectory.User("2", "bob@example.com", Set.of("bob@example.com"), false),
			new GoogleDirectory.User("3", "sus@example.com", Set.of("sus@example.com"), true));

	@Test
	public void attributeFirstThenEmail() {
		LinkPlan plan = plan(List.of(), user("u1", "Ann@Example.com", "bob@example.com"), user("u2", " ", "bob@example.com"));
		assertEquals(List.of("u1>1", "u2>2"), changes(plan));
	}

	@Test
	public void aFilledAttributeIsNotReplacedByTheEmail() {
		LinkPlan plan = plan(List.of(), user("u1", "typo@example.com", "bob@example.com"));
		assertTrue(plan.changes().isEmpty());
		assertEquals(List.of("u1"), plan.notFound());
	}

	@Test
	public void findsAliasesAndStoresThePrimaryAddress() {
		LinkPlan plan = plan(List.of(), user("u1", "a.smith@example.com", null));
		assertEquals("ann@example.com", plan.changes().get(0).googleAddress());
	}

	@Test
	public void keepsLinksThatAreRightOrUnknown() {
		LinkPlan plan = plan(List.of(new LinkPlan.Link("u1", "1"), new LinkPlan.Link("u2", "9")),
				user("u1", "ann@example.com", null), user("u2", "gone@example.com", null));
		assertTrue(plan.changes().isEmpty());
		assertTrue(plan.conflicts().isEmpty());
	}

	@Test
	public void replacesAWrongLinkOnlyByAttribute() {
		List<LinkPlan.Link> wrong = List.of(new LinkPlan.Link("u1", "9"));
		assertEquals("9", plan(wrong, user("u1", "ann@example.com", null)).changes().get(0).replacedGoogleId());
		assertTrue(plan(wrong, user("u1", null, "ann@example.com")).changes().isEmpty());

		LinkPlan off = LinkPlan.of(List.of(user("u1", "ann@example.com", null)), wrong, GOOGLE, true, false);
		assertTrue(off.changes().isEmpty());
		assertEquals(1, off.conflicts().size());
	}

	@Test
	public void refusesOneGoogleAccountForSeveralUsers() {
		LinkPlan both = plan(List.of(), user("u1", "ann@example.com", null), user("u2", null, "ann@example.com"));
		assertTrue(both.changes().isEmpty());
		assertEquals(2, both.conflicts().size());

		LinkPlan taken = plan(List.of(new LinkPlan.Link("other", "1")), user("u1", "ann@example.com", null));
		assertTrue(taken.changes().isEmpty());
		assertEquals(1, taken.conflicts().size());
	}

	@Test
	public void skipsSuspendedAccountsAndUsersWithoutAddress() {
		LinkPlan plan = plan(List.of(), user("u1", "sus@example.com", null), user("u2", null, null));
		assertTrue(plan.changes().isEmpty());
		assertEquals(List.of("u1"), plan.suspended());
		assertEquals(1, plan.noAddress());
	}

	private static LinkPlan plan(List<LinkPlan.Link> links, LinkPlan.Candidate... users) {
		return LinkPlan.of(List.of(users), links, GOOGLE, true, true);
	}

	private static LinkPlan.Candidate user(String id, String attributeMail, String email) {
		return new LinkPlan.Candidate(id, id, attributeMail, email);
	}

	private static List<String> changes(LinkPlan plan) {
		return plan.changes().stream().map(change -> change.userId() + ">" + change.googleId()).toList();
	}
}
