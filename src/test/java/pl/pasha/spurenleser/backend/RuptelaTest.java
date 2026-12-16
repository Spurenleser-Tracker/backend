package pl.pasha.spurenleser.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

class RuptelaTest {
    static final String STANDARD = "002900007048860ddf790100016553f1000000d3e542f6184a37820929465a09002a0c0700011d3a0c0000e6db";
    private static final String EXTENDED = "002c00007048860ddf794400016553f100000000d3e542f6184a37820929465a09002a0c00070001001d3a0c0000da0d";

    @Test
    void decodesBothRecordFormatsAndAcknowledgesEachPacket() throws IOException {
        TrackerSession session = mock(TrackerSession.class);
        when(session.login("123456789012345")).thenReturn(true);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        serve(STANDARD + EXTENDED, output, session);
        verify(session, times(2)).login("123456789012345");
        verify(session, times(2)).save(argThat(fixes -> {
            if (fixes.size() != 1) {
                return false;
            }
            TrackerFix fix = fixes.getFirst();
            return fix.time().equals(Instant.ofEpochSecond(1700000000)) && fix.valid()
                    && Math.abs(fix.latitude() - 40.7517058) < 0.0000001
                    && Math.abs(fix.longitude() + 73.9949834) < 0.0000001
                    && fix.speedKph() == 42 && fix.course() == 180
                    && fix.extra().get("altitude_m").equals(234.5);
        }));
        assertArrayEquals(HexFormat.of().parseHex("0002640113bc0002640113bc"), output.toByteArray());
    }

    @Test
    void rejectsCorruptionAndTruncationWithoutAcknowledging() throws IOException {
        TrackerSession session = mock(TrackerSession.class);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertThrows(IOException.class, () -> serve(STANDARD.substring(0, STANDARD.length() - 2) + "00", output, session));
        assertThrows(IOException.class, () -> serve(STANDARD.substring(0, STANDARD.length() - 4), output, session));
        assertThrows(IOException.class, () -> serve("ffff", output, session));
        verify(session, never()).login("123456789012345");
        assertEquals(0, output.size());
    }

    @Test
    void rejectsUnknownDeviceBeforeSaving() throws IOException {
        TrackerSession session = mock(TrackerSession.class);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        assertThrows(IOException.class, () -> serve(STANDARD, output, session));
        verify(session, never()).save(argThat(fixes -> true));
        assertTrue(output.size() == 0);
    }

    private static void serve(String hex, ByteArrayOutputStream output, TrackerSession session) throws IOException {
        byte[] bytes = HexFormat.of().parseHex(hex);
        Ruptela.serve(new DataInputStream(new ByteArrayInputStream(bytes)), new DataOutputStream(output), session);
    }
}
