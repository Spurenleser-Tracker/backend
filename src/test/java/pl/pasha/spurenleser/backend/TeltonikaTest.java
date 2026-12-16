package pl.pasha.spurenleser.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class TeltonikaTest {
    @Test
    void calculatesCrc16Ibm() {
        assertEquals(0xbb3d, Teltonika.crc16("123456789".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void decodesBothCodecs() throws IOException {
        for (boolean extended : new boolean[] {false, true}) {
            List<TrackerFix> fixes = Teltonika.decode(packet(extended, 7));
            assertEquals(1, fixes.size());
            TrackerFix fix = fixes.getFirst();
            assertEquals(Instant.ofEpochMilli(1700000000000L), fix.time());
            assertTrue(fix.valid());
            assertEquals(52.1234567, fix.latitude(), 0.00000001);
            assertEquals(-21.1234567, fix.longitude(), 0.00000001);
            assertEquals(42.0, fix.speedKph());
            assertEquals(90, fix.course());
            assertEquals(true, fix.extra().get("ignition"));
            assertEquals(false, fix.extra().get("movement"));
            assertEquals(12500, fix.extra().get("external_mv"));
            assertEquals(3900, fix.extra().get("battery_mv"));
            assertEquals(75, fix.extra().get("battery_percent"));
        }
    }

    @Test
    void marksRecordsWithoutSatellitesInvalid() throws IOException {
        assertFalse(Teltonika.decode(packet(false, 0)).getFirst().valid());
    }

    @Test
    void rejectsTruncatedAndMismatchedPackets() throws IOException {
        byte[] packet = packet(true, 7);
        assertThrows(IOException.class, () -> Teltonika.decode(Arrays.copyOf(packet, packet.length - 1)));
        packet[packet.length - 1] = 2;
        assertThrows(IOException.class, () -> Teltonika.decode(packet));
        packet[0] = 0x07;
        assertThrows(IOException.class, () -> Teltonika.decode(packet));
    }

    static byte[] packet(boolean extended, int satellites) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(extended ? 0x8e : 0x08);
        out.writeByte(1);
        out.writeLong(1700000000000L);
        out.writeByte(1);
        out.writeInt(-211234567);
        out.writeInt(521234567);
        out.writeShort(123);
        out.writeShort(90);
        out.writeByte(satellites);
        out.writeShort(42);
        number(out, extended, 0);
        number(out, extended, extended ? 6 : 5);
        number(out, extended, 3);
        number(out, extended, 239);
        out.writeByte(1);
        number(out, extended, 240);
        out.writeByte(0);
        number(out, extended, 113);
        out.writeByte(75);
        number(out, extended, 2);
        number(out, extended, 66);
        out.writeShort(12500);
        number(out, extended, 67);
        out.writeShort(3900);
        number(out, extended, 0);
        number(out, extended, 0);
        if (extended) {
            out.writeShort(1);
            out.writeShort(385);
            out.writeShort(3);
            out.write(new byte[] {1, 2, 3});
        }
        out.writeByte(1);
        return bytes.toByteArray();
    }

    private static void number(DataOutputStream out, boolean extended, int value) throws IOException {
        if (extended) {
            out.writeShort(value);
        } else {
            out.writeByte(value);
        }
    }
}
