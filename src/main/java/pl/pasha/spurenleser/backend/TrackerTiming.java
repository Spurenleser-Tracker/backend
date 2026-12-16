package pl.pasha.spurenleser.backend;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.bson.Document;

final class TrackerTiming {
    record Field(String command, String key, long min, long max) {
    }

    // Ranges match the firmware's power_timing_valid().
    static final List<Field> FIELDS = List.of(
            new Field("EXT_RECORD", "ext_record", 5, 3600),
            new Field("EXT_MOVING_RECORD", "ext_moving_record", 2, 600),
            new Field("EXT_SEND", "ext_send", 30, 86400),
            new Field("BAT_RECORD", "bat_record", 60, 86400),
            new Field("BAT_SEND_EVERY", "bat_send_every", 1, 96),
            new Field("LOW_RECORD", "low_record", 60, 86400),
            new Field("LOW_SEND_EVERY", "low_send_every", 1, 96),
            new Field("LOW_BATTERY", "low_battery", 1, 99));

    private TrackerTiming() {
    }

    static boolean accepts(String command, String value) {
        for (Field field : FIELDS) {
            if (field.command().equals(command)) {
                if (!value.matches("[0-9]{1,5}")) {
                    return false;
                }
                long number = Long.parseLong(value);
                return number >= field.min() && number <= field.max();
            }
        }
        return false;
    }

    static Document parse(Object input) {
        if (!(input instanceof Map<?, ?> values) || values.size() != FIELDS.size()) {
            throw Api.error(400, "invalid_profile");
        }
        Document timing = new Document();
        for (Field field : FIELDS) {
            Object value = values.get(field.key());
            long number;
            try {
                number = Api.number(value);
            } catch (IllegalArgumentException exception) {
                throw Api.error(400, "invalid_profile");
            }
            if (number < field.min() || number > field.max()) {
                throw Api.error(400, "invalid_profile");
            }
            timing.append(field.key(), (int) number);
        }
        return timing;
    }

    static String command(Document timing) {
        List<String> parts = new ArrayList<>();
        parts.add("SET");
        for (Field field : FIELDS) {
            Object value = timing.get(field.key());
            if (Objects.isNull(value)) {
                throw new IllegalArgumentException("Incomplete timing");
            }
            parts.add(field.command());
            parts.add(value.toString());
        }
        return String.join(" ", parts);
    }

    static Document work() {
        return values(30, 10, 600, 300, 4, 900, 4, 50);
    }

    static Document liveTracking() {
        return values(5, 2, 30, 60, 2, 300, 1, 50);
    }

    static Document legacyDebug() {
        return values(30, 5, 120, 60, 2, 300, 1, 50);
    }

    private static Document values(int... numbers) {
        Document timing = new Document();
        for (int i = 0; i < FIELDS.size(); i++) {
            timing.append(FIELDS.get(i).key(), numbers[i]);
        }
        return timing;
    }
}
