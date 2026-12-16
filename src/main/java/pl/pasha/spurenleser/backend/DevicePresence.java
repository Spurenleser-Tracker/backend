package pl.pasha.spurenleser.backend;

import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.bson.Document;

final class DevicePresence {
    private DevicePresence() { }

    static Map<String, Object> describe(Date lastSeen, Document data, Instant now) {
        Map<String, Object> result = new LinkedHashMap<>();
        long interval = interval(data);
        result.put("expected_send_seconds", interval);
        result.put("last_seen_at", Objects.isNull(lastSeen) ? null : lastSeen.toInstant().toString());
        if (Objects.isNull(lastSeen)) {
            result.put("connectivity", "never_seen");
            result.put("offline_after", null);
        } else {
            Instant deadline = lastSeen.toInstant().plusSeconds(interval > 0 ? 3 * interval : 3600);
            result.put("connectivity", now.isBefore(deadline) ? "online" : "offline");
            result.put("offline_after", deadline.toString());
        }
        String mode = Objects.isNull(data) ? "" : Objects.toString(data.get("tracking_mode"), "");
        result.put("tracking_mode", mode);
        return result;
    }

    private static long interval(Document data) {
        if (Objects.isNull(data)) {
            return 0;
        }
        for (String key : new String[]{"send_seconds", "cycle_seconds"}) {
            Object value = data.get(key);
            if (value instanceof Number number && number.doubleValue() == number.longValue()
                    && number.longValue() > 0 && number.longValue() <= 86400) {
                return number.longValue();
            }
        }
        return 0;
    }
}
