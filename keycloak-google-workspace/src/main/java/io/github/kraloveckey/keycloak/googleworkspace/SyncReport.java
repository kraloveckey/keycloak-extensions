package io.github.kraloveckey.keycloak.googleworkspace;

import java.util.ArrayList;
import java.util.List;

import org.keycloak.storage.user.SynchronizationResult;

/**
 * Result of one sync run.
 * <p>
 * The admin console knows two outcomes: counters in a green message, or, for an "ignored" result, its status text in
 * a yellow one. Dry runs and runs with problems are reported as "ignored" to get their text shown.
 */
public class SyncReport extends SynchronizationResult {

	private static final int SHOWN_PROBLEMS = 3;

	private final boolean dryRun;
	private final List<String> problems = new ArrayList<>();
	private final List<String> notes = new ArrayList<>();

	public SyncReport(boolean dryRun) {
		this.dryRun = dryRun;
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
				.append(getAdded()).append(" added, ")
				.append(getUpdated()).append(" updated, ")
				.append(getRemoved()).append(" removed");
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
