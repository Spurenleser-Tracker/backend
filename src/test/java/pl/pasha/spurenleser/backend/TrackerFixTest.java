package pl.pasha.spurenleser.backend;

import java.time.Instant;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class TrackerFixTest {
    private static final Instant NOW = Instant.parse("2026-01-02T03:04:05Z");

    @Test
    void keepsDistinctFixesInTheSameSecondAndRecognizesDelayedRetries() {
        TrackerFix fix = new TrackerFix(NOW, true, 52, 21, 40, 100, Map.of());
        Document event = fix.event("123456789abc", "gt06", NOW);
        Document retry = fix.event("123456789abc", "gt06", NOW.plusSeconds(600));
        assertEquals(event.get("_id"), retry.get("_id"));
        assertEquals(event.get("hash"), retry.get("hash"));
        TrackerFix other = new TrackerFix(NOW, true, 52, 21.01, 40, 100, Map.of());
        assertNotEquals(event.get("_id"), other.event("123456789abc", "gt06", NOW).get("_id"));
    }

    @Test
    void invalidFixesAndBadClocksCannotMoveTheMap() {
        for (TrackerFix fix : new TrackerFix[] {
                new TrackerFix(NOW, false, 52, 21, 0, 0, Map.of()),
                new TrackerFix(NOW.plusSeconds(301), true, 52, 21, 0, 0, Map.of()),
                new TrackerFix(Instant.EPOCH, true, 52, 21, 0, 0, Map.of())}) {
            Document event = fix.event("123456789abc", "teltonika", NOW);
            assertEquals("tracker_status", event.get("type"));
            assertFalse(event.get("data", Document.class).containsKey("latitude"));
        }
    }
}
