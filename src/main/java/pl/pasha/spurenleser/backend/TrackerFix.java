package pl.pasha.spurenleser.backend;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.bson.Document;

record TrackerFix(Instant time, boolean valid, double latitude, double longitude, double speedKph,
                  int course, Map<String, Object> extra) {
    Document battery(String device, String protocol, Instant now) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("battery_percent", extra.getOrDefault("battery_percent", -1));
        if (extra.containsKey("battery_mv")) {
            data.put("battery_mv", extra.get("battery_mv"));
        }
        data.put("fix", usable(now));
        return normalize(device, protocol, now, "battery", data);
    }

    private boolean usable(Instant now) {
        return valid && !time.isBefore(MIN_TIME) && !time.isAfter(now.plusSeconds(300))
                && Math.abs(latitude) <= 90 && Math.abs(longitude) <= 180;
    }

    private static final Instant MIN_TIME = Instant.parse("2000-01-01T00:00:00Z");

    Document event(String device, String protocol, Instant now) {
        Map<String, Object> data = new LinkedHashMap<>(extra);
        boolean position = usable(now);
        data.put("valid", position);
        if (position) {
            data.put("latitude", latitude);
            data.put("longitude", longitude);
            data.put("speed_kmh", speedKph);
            data.put("course_deg", course);
        }
        return normalize(device, protocol, now, position ? "position" : "tracker_status", data);
    }

    private Document normalize(String device, String protocol, Instant now, String type, Map<String, Object> data) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("v", 1);
        row.put("device", device);
        row.put("source", protocol);
        row.put("type", type);
        row.put("seq", Math.max(0L, time.toEpochMilli()));
        row.put("uptime_ms", 0);
        row.put("utc", time.isBefore(MIN_TIME) ? null : time.toString());
        row.put("data", data);
        // Hash the canonical record before adding its synthetic boot ID so retries survive regrouping.
        row.put("boot", Api.eventHash(row).substring(0, 32));
        return TelemetryController.normalize(row, device, now);
    }
}
