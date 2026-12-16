package pl.pasha.spurenleser.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.time.Instant;
import java.util.Date;
import org.bson.Document;
import org.junit.jupiter.api.Test;

class DevicePresenceTest {
    @Test
    void threeMissedUploadsAndUnknownInterval() {
        Instant contact = Instant.parse("2026-12-09T12:00:00Z");
        Document policy = new Document("send_seconds", 900).append("cycle_seconds", 10);
        assertEquals("online", DevicePresence.describe(Date.from(contact), policy, contact.plusSeconds(2699)).get("connectivity"));
        assertEquals("offline", DevicePresence.describe(Date.from(contact), policy, contact.plusSeconds(2700)).get("connectivity"));
        assertEquals("online", DevicePresence.describe(Date.from(contact), null, contact.plusSeconds(3599)).get("connectivity"));
        assertEquals("offline", DevicePresence.describe(Date.from(contact), null, contact.plusSeconds(3600)).get("connectivity"));
        assertEquals("never_seen", DevicePresence.describe(null, policy, contact).get("connectivity"));
    }
}
