package org.projectbuendia.models;

import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.junit.Test;
import org.projectbuendia.client.json.Datatype;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** toJson itself needs the real org.json (absent offline); the uuids on the wire are proven live (N1, N6). */
public class EncounterUuidsTest {
    private static final String UUID_RE = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final DateTime T = new DateTime(2026, 11, 25, 10, 0, DateTimeZone.UTC);

    private static Encounter noteWithoutUuids() {
        return new Encounter(null, "patient-1", "provider-1", T, new Obs[] {
            new Obs(null, null, "patient-1", "provider-1", "concept-1",
                Datatype.TEXT, T, null, "a note", null)
        });
    }

    @Test public void withClientUuidsFillsEncounterAndObs() {
        Encounter e = noteWithoutUuids().withClientUuids();
        // Model stores a null uuid as "", so check the shape, not only non-null.
        assertTrue(e.uuid, e.uuid.matches(UUID_RE));
        assertTrue(e.observations[0].uuid, e.observations[0].uuid.matches(UUID_RE));
        assertEquals(e.uuid, e.observations[0].encounterUuid);
    }

    @Test public void withClientUuidsKeepsExistingUuids() {
        Encounter e = noteWithoutUuids().withClientUuids();
        Encounter again = e.withClientUuids();
        assertEquals(e.uuid, again.uuid);
        assertEquals(e.observations[0].uuid, again.observations[0].uuid);
    }
}
