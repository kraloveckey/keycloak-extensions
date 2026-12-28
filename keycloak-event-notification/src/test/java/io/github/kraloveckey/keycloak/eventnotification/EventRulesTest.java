package io.github.kraloveckey.keycloak.eventnotification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

public class EventRulesTest {

	@Test
	public void secretsAreMaskedAtAnyDepth() {
		String text = Representation.of("{\"clientId\":\"app\",\"secret\":\"s3cr3t\",\"config\":{\"bindCredential\":[\"s3cr3t\"],"
				+ "\"useJwksUrl\":\"true\"},\"credentials\":[{\"value\":\"s3cr3t\"}],\"list\":[{\"apiKey\":\"s3cr3t\"}],"
				+ "\"resetPasswordAllowed\":true}").text();
		assertFalse(text.contains("s3cr3t"), text);
		assertTrue(text.contains("\"useJwksUrl\":\"true\"") && text.contains("\"resetPasswordAllowed\":true"), text);
	}

	@Test
	public void namesComeFromListsAndObjects() {
		assertEquals(List.of("admin", "auditor"),
				Representation.of("[{\"id\":\"1\",\"name\":\"admin\"},{\"id\":\"2\",\"name\":\"auditor\"}]").names());
		assertEquals(List.of("/Staff/HR"), Representation.of("{\"name\":\"HR\",\"path\":\"/Staff/HR\"}").names());
		assertEquals(List.of(), Representation.of(null).names());
		assertEquals("(8 characters that are not JSON)", Representation.of("not json").text());
	}

	@Test
	public void longDataIsCut() {
		assertEquals(Representation.MAX_LENGTH + 4,
				Representation.of("{\"description\":\"" + "x".repeat(5000) + "\"}").text().length());
	}

	@Test
	public void urgentOrOldEntriesAreDue() {
		assertFalse(Entry.due(List.of(entry(1000, false), entry(2000, false)), 5999, 5000));
		assertTrue(Entry.due(List.of(entry(1000, false), entry(2000, false)), 6000, 5000));
		assertTrue(Entry.due(List.of(entry(1000, false), entry(2000, true)), 2001, 5000));
	}

	@Test
	public void aCutListLeavesItsLastMillisecondForLater() {
		List<Long> times = new ArrayList<>();
		for (long i = 1; i <= NotificationTask.READ_LIMIT; i++) {
			times.add(i);
		}
		assertEquals(NotificationTask.READ_LIMIT - 1L, NotificationTask.complete(times, Long::longValue, 99_999));
		assertEquals(99_999L, NotificationTask.complete(times.subList(1, 10), Long::longValue, 99_999));
	}

	private static Entry entry(long millis, boolean urgent) {
		return new Entry(millis, "", "", "", "", "", "", urgent);
	}
}
