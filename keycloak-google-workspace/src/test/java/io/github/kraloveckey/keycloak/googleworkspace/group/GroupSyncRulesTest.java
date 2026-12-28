package io.github.kraloveckey.keycloak.googleworkspace.group;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import io.github.kraloveckey.keycloak.googleworkspace.google.GoogleException;

public class GroupSyncRulesTest {

	@Test
	public void parsesMappings() throws Exception {
		assertEquals(Map.of("/Staff/HR", List.of("hr@example.com", "hr-ext@example.com"), "/IT", List.of("it@example.com")),
				GroupMapping.parse(List.of("HR@example.com = /Staff/HR", "it@example.com=/IT", " ",
						"hr-ext@example.com = /Staff/HR", "hr@example.com = /Staff/HR")));
		assertTrue(GroupMapping.parse(null).isEmpty());
	}

	@Test
	public void refusesMalformedMappings() {
		for (String line : List.of("hr@example.com", "hr = /HR", "hr@example.com = HR", "hr@example.com = /",
				"= /HR", "hr@example.com = /HR/")) {
			assertThrows(GoogleException.class, () -> GroupMapping.parse(List.of(line)), line);
		}
	}

	@Test
	public void addsAndRemovesTheDifference() {
		MembershipPlan plan = MembershipPlan.of(Set.of("a", "b"), Set.of("b", "c"), 100, 0);
		assertEquals(List.of("a"), plan.add());
		assertEquals(List.of("c"), plan.remove());
		assertFalse(plan.removalBlocked());
	}

	@Test
	public void safeguardStopsLargeRemovalsButNotTheAdditions() {
		Set<String> current = users(100);
		assertEquals(20, MembershipPlan.of(users(80), current, 20, 5).remove().size());

		MembershipPlan blocked = MembershipPlan.of(Set.of("new"), current, 20, 5);
		assertTrue(blocked.removalBlocked());
		assertEquals(100, blocked.unwanted());
		assertEquals(List.of("new"), blocked.add());
		assertTrue(blocked.remove().isEmpty());
	}

	@Test
	public void smallRemovalsAreAlwaysAllowed() {
		assertEquals(5, MembershipPlan.of(Set.of(), users(5), 20, 5).remove().size());
		assertTrue(MembershipPlan.of(Set.of(), users(6), 20, 5).removalBlocked());
		assertTrue(MembershipPlan.of(Set.of(), users(1), 20, 0).removalBlocked());
	}

	private static Set<String> users(int count) {
		return IntStream.range(0, count).mapToObj(i -> "u" + i).collect(Collectors.toSet());
	}
}
