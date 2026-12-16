package pl.pasha.spurenleser.backend;

import java.util.HashMap;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrackerTimingTest {
    @Test
    void builtInProfilesProduceCommandsTheFirmwareAccepts() {
        String work = TrackerTiming.command(TrackerTiming.work());
        assertEquals("SET EXT_RECORD 30 EXT_MOVING_RECORD 10 EXT_SEND 600 BAT_RECORD 300 BAT_SEND_EVERY 4 LOW_RECORD 900 "
                + "LOW_SEND_EVERY 4 LOW_BATTERY 50", work);
        assertTrue(CommandController.valid(work));
        String live = TrackerTiming.command(TrackerTiming.liveTracking());
        assertEquals("SET EXT_RECORD 5 EXT_MOVING_RECORD 2 EXT_SEND 30 BAT_RECORD 60 BAT_SEND_EVERY 2 LOW_RECORD 300 "
                + "LOW_SEND_EVERY 1 LOW_BATTERY 50", live);
        assertTrue(CommandController.valid(live));
        assertTrue(CommandController.valid("GET TIMING"));
    }

    @Test
    void rangesMatchTheFirmware() {
        assertTrue(TrackerTiming.accepts("EXT_MOVING_RECORD", "2"));
        assertFalse(TrackerTiming.accepts("EXT_MOVING_RECORD", "1"));
        assertFalse(TrackerTiming.accepts("EXT_SEND", "29"));
        assertFalse(TrackerTiming.accepts("BAT_SEND_EVERY", "97"));
        assertFalse(TrackerTiming.accepts("LOW_BATTERY", "100"));
        assertFalse(TrackerTiming.accepts("LOW_BATTERY", "-1"));
        assertFalse(TrackerTiming.accepts("RECORD_INTERVAL", "30"));
        assertFalse(CommandController.valid("SET RECORD_INTERVAL 30"));
    }

    @Test
    void parseRequiresEveryFieldAsAnIntegerInRange() {
        Map<String, Object> input = new HashMap<>(TrackerTiming.work());
        Document parsed = TrackerTiming.parse(input);
        assertEquals(TrackerTiming.work(), parsed);
        input.put("ext_send", 30.5);
        assertThrows(ApiException.class, () -> TrackerTiming.parse(input));
        input.put("ext_send", "600");
        assertThrows(ApiException.class, () -> TrackerTiming.parse(input));
        input.remove("ext_send");
        assertThrows(ApiException.class, () -> TrackerTiming.parse(input));
        input.put("ext_send", 600);
        input.put("extra", 1);
        assertThrows(ApiException.class, () -> TrackerTiming.parse(input));
    }
}
