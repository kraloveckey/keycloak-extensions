package io.github.kraloveckey.keycloak.usercleanup;

import java.util.ArrayList;
import java.util.List;

import org.keycloak.storage.user.SynchronizationResult;

/**
 * Result of one run.
 * <p>
 * The admin console knows two outcomes: counters in a green message, or, for an "ignored" result, its status text in
 * a yellow one. Dry runs and runs with problems are reported as "ignored" to get their text shown.
 */
public class CleanupReport extends SynchronizationResult {

	private static final int SHOWN_PROBLEMS = 3;

	private final boolean dryRun;
	private int cleaned;
	private int givenDefaultRole;
	private final List<String> problems = new ArrayList<>();
	private final List<String> notes = new ArrayList<>();

	public CleanupReport(boolean dryRun) {
		this.dryRun = dryRun;
	}

	/** Counted as "updated": the admin console's "removed" would read as if the users were deleted. */
	public void cleaned(int users) {
		cleaned = users;
		setUpdated(cleaned + givenDefaultRole);
	}

	public void givenDefaultRole(int users) {
		givenDefaultRole = users;
		setUpdated(cleaned + givenDefaultRole);
	}

	/** Something an administrator has to look at. */
	public void problem(String text) {
		problems.add(text);
		increaseFailed();
	}

	/** Counted for information, needs no action. */
	public void note(String text) {
		notes.add(text);
	}

	public List<String> problems() {
		return problems;
	}

	@Override
	public boolean isIgnored() {
		return dryRun || !problems.isEmpty();
	}

	@Override
	public String getStatus() {
		StringBuilder text = new StringBuilder(dryRun ? "Dry run, nothing was changed. Would be: " : "Done: ")
				.append(cleaned).append(" disabled users cleaned up");
		if (givenDefaultRole > 0) {
			text.append(", ").append(givenDefaultRole).append(" enabled users given the default role");
		}
		notes.forEach(note -> text.append("; ").append(note));
		if (!problems.isEmpty()) {
			text.append(". Problems (").append(problems.size()).append("): ")
					.append(String.join(" | ", problems.subList(0, Math.min(SHOWN_PROBLEMS, problems.size()))));
			if (problems.size() > SHOWN_PROBLEMS) {
				text.append(" | more in the server log");
			}
		}
		return text.toString();
	}
}
