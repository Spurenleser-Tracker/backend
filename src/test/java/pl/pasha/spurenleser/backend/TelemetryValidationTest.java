package pl.pasha.spurenleser.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.bson.Document;

class TelemetryValidationTest {
    @Test
    void parkingGroupsUseFixedAnchorsAndKeepVisits() {
        ParkingGroups groups = new ParkingGroups();
        int i = 0;
        for (double latitude : List.of(50.0, 50.0002, 50.0004, 50.0)) {
            String id = "start" + i;
            groups.accept(new Document("_id", id).append("recorded_at", new Date(i * 500_000L)));
            groups.accept(new Document("_id", "end" + i).append("recorded_at", new Date(i * 500_000L + (i == 3 ? 179_999 : 180_000)))
                    .append("stop", new Document("first", id).append("latitude", latitude).append("longitude", 20.0)));
            i++;
        }
        List<Document> spots = groups.finish();
        assertEquals(2, spots.size());
        assertEquals(2, spots.getFirst().getInteger("visit_count"));
        assertEquals(360_000L, spots.getFirst().getLong("total_ms"));
        assertEquals("end1", spots.getFirst().getList("visits", Document.class).getLast().getString("event_id"));
    }

    @Test
    void noisyStopNeedsRepeatedPoorGeometryAndNearbyEndpoints() {
        List<Document> fixes = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            double latitude = i >= 3 && i <= 5 ? 50.00032 : 50.0;
            Document data = new Document("latitude", latitude).append("longitude", 20.0);
            fixes.add(new Document("_id", "fix-" + i).append("recorded_at", new Date(i * 20000L)).append("data", data));
        }
        assertEquals(10, TCallHistory.page(fixes.iterator(), 10, "").size());
        for (int i = 0; i < 4; i++) {
            fixes.get(i).get("data", Document.class).put("hdop", 2.0);
        }
        assertEquals(10, TCallHistory.page(fixes.iterator(), 10, "").size());
        fixes.get(4).get("data", Document.class).put("hdop", 1.5);
        List<Document> stop = TCallHistory.page(fixes.iterator(), 10, "");
        assertEquals(2, stop.size());
        assertEquals("fix-0", stop.getLast().get("stop", Document.class).get("first"));
        fixes.getLast().get("data", Document.class).put("latitude", 50.00032);
        assertEquals(10, TCallHistory.page(fixes.iterator(), 10, "").size());
    }

    @Test
    void futureDiagnosticClockDoesNotBlockTelemetryAndOriginalTimeRemainsAuditable() {
        Instant now = Instant.parse("2026-12-09T12:00:00Z");
        String future = "2080-01-01T00:00:00Z";
        Map<String, Object> input = Map.of("v", 1, "device", "tracker", "boot", "0".repeat(32),
                "seq", 1, "uptime_ms", 1, "source", "device", "type", "battery", "utc", future,
                "data", Map.of("battery_percent", 75));
        Document event = TelemetryController.normalize(input, "tracker", now);
        assertEquals(null, event.get("recorded_at"));
        assertEquals(false, event.getBoolean("clock_valid"));
        assertEquals(future, event.getString("reported_utc"));
        assertEquals(java.util.Date.from(now), event.getDate("received_at"));
        assertEquals(event.getString("hash"), TelemetryController.normalize(input, "tracker", Instant.parse(future)).getString("hash"));
        Map<String, Object> position = new java.util.HashMap<>(input);
        position.put("type", "position");
        position.put("data", Map.of("valid", true, "latitude", 52, "longitude", 21));
        assertEquals("invalid_event", assertThrows(ApiException.class,
                () -> TelemetryController.normalize(position, "tracker", now)).code());
    }

    @Test
    void malformedCursorDoesNotReachDatabase() {
        String valid = "{\"device\":\"tracker\",\"boot\":\"0123456789abcdef0123456789abcdef\",\"seq\":0,\"at\":\"2026-01-01T00:00:00Z\"}";
        TelemetryController controller = new TelemetryController(mock(Store.class), mock(AuthService.class));
        for (String cursor : List.of(valid + " {}", valid.replace("2026-01-01", "0001-01-01"))) {
            HttpServletRequest request = mock(HttpServletRequest.class);
            when(request.getParameter("from")).thenReturn("2026-01-01T00:00:00Z");
            when(request.getParameter("to")).thenReturn("2026-01-02T00:00:00Z");
            when(request.getParameter("cursor")).thenReturn(Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(cursor.getBytes(StandardCharsets.UTF_8)));
            ApiException exception = assertThrows(ApiException.class, () -> controller.history(request, "tracker"));
            assertEquals("invalid_cursor", exception.getMessage());
        }
    }

    @Test
    void envelopeRequiresIntegerSyntaxWhileSmsDataAcceptsIntegralDecimals() throws Exception {
        ObjectMapper json = new ObjectMapper();
        String event = "{\"v\":1,\"device\":\"tracker\",\"boot\":\"0123456789abcdef0123456789abcdef\","
                + "\"seq\":1,\"uptime_ms\":1,\"source\":\"modem\",\"type\":\"sms_part\",\"data\":{"
                + "\"message_id\":\"" + "0".repeat(64) + "\",\"part\":0.0,\"total\":1e0,\"pdu\":\"00\"}}";
        Map<String, Object> input = json.readValue(event, new TypeReference<>() { });
        assertEquals(1L, TelemetryController.normalize(input, "tracker", Instant.now()).getLong("seq"));
        for (String field : List.of("v", "seq", "uptime_ms")) {
            for (String value : List.of("1.0", "1e0", "9223372036854775808")) {
                Map<String, Object> invalid = json.readValue(event.replace("\"" + field + "\":1", "\"" + field + "\":" + value),
                        new TypeReference<>() { });
                assertEquals("invalid_event", assertThrows(ApiException.class,
                        () -> TelemetryController.normalize(invalid, "tracker", Instant.now())).code());
            }
        }
    }

    @Test
    void nestedDataNumbersUseGoFloat64BsonRepresentation() throws Exception {
        String event = "{\"v\":1,\"device\":\"tracker\",\"boot\":\"0123456789abcdef0123456789abcdef\","
                + "\"seq\":1,\"uptime_ms\":1,\"source\":\"modem\",\"type\":\"status\",\"data\":{"
                + "\"nested\":[{\"large\":9223372036854775808,\"small\":1,\"nullable\":null}]}}";
        Map<String, Object> input = new ObjectMapper().readValue(event, new TypeReference<>() { });
        Document normalized = TelemetryController.normalize(input, "tracker", Instant.now());
        Document nested = normalized.get("data", Document.class).getList("nested", Document.class).getFirst();
        assertEquals(9223372036854775808.0, nested.getDouble("large"));
        assertEquals(1.0, nested.getDouble("small"));
        assertEquals(null, nested.get("nullable"));
    }

    @Test
    void modemTimestampsAreStrictAndTruncatedToMilliseconds() {
        assertEquals(Instant.parse("2026-12-06T12:34:56.123Z"), TelemetryController.eventTime("20261206123456.123456789"));
        assertEquals(Instant.parse("2026-12-06T12:34:56Z"), TelemetryController.eventTime("20261206123456"));
        assertThrows(DateTimeParseException.class, () -> TelemetryController.eventTime("20260230123456"));
    }
}
