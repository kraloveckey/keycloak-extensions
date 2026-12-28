package io.github.kraloveckey.keycloak.grouprules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

public class RuleTest {

	private static final Rule.Person ANN = new Rule.Person("ann", "ann@example.com", true, Set.of("/A and B"),
			Map.of("department", List.of("Research and Development", "IT")));

	@Test
	public void allConditionsHaveToMatch() {
		assertTrue(matches("/X = ldap and email *@example.com and not group /Other"));
		assertFalse(matches("/X = ldap and local"));
		assertFalse(matches("/X = everyone and not ldap"));
		assertTrue(matches("/X = username ANN"));
		assertFalse(matches("/X = username an"));
	}

	@Test
	public void valuesMayContainAnd() {
		assertTrue(matches("/X = attribute department = research and development AND NOT username bob"));
		assertTrue(matches("/X = group /A and B and ldap"));
	}

	@Test
	public void wildcards() {
		assertTrue(matches("/X = attribute department = *and*"));
		assertTrue(matches("/X = attribute department = *"));
		assertFalse(matches("/X = attribute missing = *"));
		assertFalse(matches("/X = attribute department = I.*"));
	}

	@Test
	public void rulesOfOneGroupAreCollected() {
		assertEquals(2, Rule.parse(List.of("/X = ldap", " ", "/Y = local", "/X = username bob")).get("/X").size());
	}

	@Test
	public void refusesMalformedRules() {
		for (String line : List.of("X = ldap", "/X", "/X =", "/X = ldap yes", "/X = group", "/X = group A",
				"/X = attribute department", "/X = colour red", "/X = not ldap", "/X = ldap and not group /X")) {
			assertThrows(IllegalArgumentException.class, () -> Rule.parse(List.of(line)), line);
		}
	}

	private static boolean matches(String line) {
		return Rule.parse(List.of(line)).values().iterator().next().get(0).matches(ANN);
	}
}
