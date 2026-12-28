package io.github.kraloveckey.keycloak.usercleanup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

public class CleanupPlanTest {

	private static final CleanupPlan.Role DEFAULT = new CleanupPlan.Role("1", "default-roles-x", null);
	private static final CleanupPlan.Role ADMIN = new CleanupPlan.Role("2", "admin", null);
	private static final CleanupPlan.Role APP_ADMIN = new CleanupPlan.Role("3", "admin", "https://app.example.com/x");
	private static final CleanupPlan.Group HR = new CleanupPlan.Group("4", "/Staff/HR");
	private static final CleanupPlan.Group ARCHIVE = new CleanupPlan.Group("5", "/Archive");

	@Test
	public void keepsDefaultsAndListedOnes() {
		CleanupPlan plan = CleanupPlan.of(List.of(DEFAULT, ADMIN, APP_ADMIN), List.of(HR, ARCHIVE), List.of("google"),
				new CleanupPlan.Keep(Set.of("1"), Set.of("https://app.example.com/x/admin"), Set.of(), Set.of("/Archive")));
		assertEquals(List.of(ADMIN), plan.roles());
		assertEquals(List.of(HR), plan.groups());
		assertEquals("roles [admin], groups [/Staff/HR], links [google]", plan.toString());
	}

	@Test
	public void nothingLeftToRemoveIsEmpty() {
		assertTrue(CleanupPlan.of(List.of(DEFAULT), List.of(ARCHIVE), List.of(),
				new CleanupPlan.Keep(Set.of("1"), Set.of(), Set.of("5"), Set.of())).isEmpty());
	}
}
