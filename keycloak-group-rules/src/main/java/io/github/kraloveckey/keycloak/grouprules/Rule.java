package io.github.kraloveckey.keycloak.grouprules;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code /Target = condition and not condition and ...}: users who meet all conditions belong into the target group.
 * Several rules for one group are alternatives.
 */
record Rule(String target, List<Condition> conditions) {

	enum Kind {
		EVERYONE(false), LDAP(false), LOCAL(false), GROUP(true), ATTRIBUTE(true), EMAIL(true), USERNAME(true);

		private final boolean argument;

		Kind(boolean argument) {
			this.argument = argument;
		}
	}

	/**
	 * @param name  attribute name, or group path; {@code null} for the other kinds
	 * @param value pattern for the value, {@code null} if there is nothing to compare
	 */
	record Condition(boolean negated, Kind kind, String name, Pattern value) {

		boolean matches(Person person) {
			boolean matches = switch (kind) {
				case EVERYONE -> true;
				case LDAP -> person.ldap();
				case LOCAL -> !person.ldap();
				case GROUP -> person.groups().contains(name);
				case ATTRIBUTE -> person.attributes().getOrDefault(name, List.of()).stream().anyMatch(this::fits);
				case EMAIL -> fits(person.email());
				case USERNAME -> fits(person.username());
			};
			return matches != negated;
		}

		private boolean fits(String text) {
			return text != null && value.matcher(text.trim()).matches();
		}
	}

	/** @param groups paths of the groups named in the rules that the user is in, directly or through a subgroup */
	record Person(String username, String email, boolean ldap, Set<String> groups, Map<String, List<String>> attributes) {
	}

	private static final String KINDS = "everyone|ldap|local|group|attribute|email|username";
	private static final Pattern AND = Pattern.compile("\\s+and\\s+(?=(?:not\\s+)?(?:" + KINDS + ")\\b)",
			Pattern.CASE_INSENSITIVE);
	private static final String SYNTAX = " Write rules as: /Group = ldap and attribute department = Sales* and not group /Other";

	boolean matches(Person person) {
		return conditions.stream().allMatch(condition -> condition.matches(person));
	}

	/** @return the rules by target group, in the order given */
	static Map<String, List<Rule>> parse(List<String> lines) {
		Map<String, List<Rule>> rules = new LinkedHashMap<>();
		if (lines != null) {
			for (String line : lines) {
				if (line != null && !line.isBlank()) {
					Rule rule = parse(line.trim());
					rules.computeIfAbsent(rule.target(), target -> new ArrayList<>()).add(rule);
				}
			}
		}
		return rules;
	}

	private static Rule parse(String line) {
		String[] sides = line.split("\\s*=\\s*", 2);
		if (sides.length < 2 || !sides[0].startsWith("/") || sides[1].isBlank()) {
			throw new IllegalArgumentException("Rule '" + line + "' has no group or no condition." + SYNTAX);
		}
		List<Condition> conditions = new ArrayList<>();
		for (String part : AND.split(sides[1])) {
			conditions.add(condition(part.trim(), line));
		}
		if (conditions.stream().allMatch(Condition::negated)) {
			// "not group /X" alone would add everybody else, service desk robots included: say so explicitly
			throw new IllegalArgumentException("Rule '" + line + "' only says who does not belong into the group."
					+ " Start with 'everyone' or 'ldap'.");
		}
		if (conditions.stream().anyMatch(condition -> condition.kind() == Kind.GROUP && condition.name().equals(sides[0]))) {
			throw new IllegalArgumentException("Rule '" + line + "' depends on the group it fills.");
		}
		return new Rule(sides[0], List.copyOf(conditions));
	}

	private static Condition condition(String text, String line) {
		boolean negated = text.toLowerCase(Locale.ROOT).startsWith("not ");
		String[] words = (negated ? text.substring(4).trim() : text).split("\\s+", 2);
		Kind kind;
		try {
			kind = Kind.valueOf(words[0].toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("'" + text + "' in rule '" + line + "' is not a condition. There are: "
					+ KINDS.replace("|", ", ") + "." + SYNTAX);
		}
		if (words.length > 1 != kind.argument) {
			throw new IllegalArgumentException("'" + text + "' in rule '" + line + "' "
					+ (kind.argument ? "needs a value." : "takes no value.") + SYNTAX);
		}
		return switch (kind) {
			case EVERYONE, LDAP, LOCAL -> new Condition(negated, kind, null, null);
			case GROUP -> {
				if (!words[1].startsWith("/")) {
					throw new IllegalArgumentException("'" + text + "' in rule '" + line + "' needs the path of a group.");
				}
				yield new Condition(negated, kind, words[1], null);
			}
			case EMAIL, USERNAME -> new Condition(negated, kind, null, wildcard(words[1]));
			case ATTRIBUTE -> {
				String[] comparison = words[1].split("\\s*=\\s*", 2);
				if (comparison.length < 2 || comparison[0].isBlank() || comparison[1].isBlank()) {
					throw new IllegalArgumentException("'" + text + "' in rule '" + line
							+ "' has to be: attribute name = value. The value * means: any.");
				}
				yield new Condition(negated, kind, comparison[0], wildcard(comparison[1]));
			}
		};
	}

	/** {@code *} stands for any text; case does not matter. */
	private static Pattern wildcard(String text) {
		StringBuilder regex = new StringBuilder();
		for (String literal : text.trim().split("\\*", -1)) {
			regex.append(regex.isEmpty() ? "" : ".*").append(literal.isEmpty() ? "(?:)" : Pattern.quote(literal));
		}
		return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.DOTALL);
	}
}
