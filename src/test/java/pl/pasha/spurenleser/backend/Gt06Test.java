package pl.pasha.spurenleser.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
import org.mockito.InOrder;

class Gt06Test {
    static final String LOGIN = "78780d01012345678901234500018cdd0d0a";
    static final String LOCATION = "78781f120b081d112e10cc027ac7eb0c46584900148f01cc00287d001fb8000373770d0a";
    static final String HEARTBEAT = "78780a134b04030001000241550d0a";

    @Test
    void acceptsLoginAndStoresLocationBeforeAcknowledgingHeartbeat() throws IOException {
        TrackerSession session = mock(TrackerSession.class);
        when(session.login("123456789012345")).thenReturn(true);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Gt06.serve(input(LOGIN + LOCATION + HEARTBEAT), new DataOutputStream(output), session);

        InOrder order = inOrder(session);
        order.verify(session).login("123456789012345");
        order.verify(session).save(argThat(fixes -> fixes.size() == 1
                && fixes.getFirst().time().equals(Instant.parse("2011-08-29T17:46:16Z"))
                && fixes.getFirst().valid()
                && Math.abs(fixes.getFirst().latitude() - 0x027ac7eb / 1_800_000.0) < 0.000001
                && Math.abs(fixes.getFirst().longitude() - 0x0c465849 / 1_800_000.0) < 0.000001
                && fixes.getFirst().speedKph() == 0
                && fixes.getFirst().course() == 143));
        assertArrayEquals(hex("787805010001d9dc0d0a787805130002db6a0d0a"), output.toByteArray());
    }

    @Test
    void rejectsUnknownDeviceWithoutAcknowledgingOrSaving() throws IOException {
        TrackerSession session = mock(TrackerSession.class);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Gt06.serve(input(LOGIN + LOCATION), new DataOutputStream(output), session);
        assertArrayEquals(new byte[0], output.toByteArray());
        verify(session, never()).save(argThat(fixes -> true));
    }

    @Test
    void rejectsCorruptAndUnidentifiedFrames() {
        TrackerSession session = mock(TrackerSession.class);
        DataOutputStream out = new DataOutputStream(new ByteArrayOutputStream());
        assertThrows(IOException.class, () -> Gt06.serve(input(LOGIN.replace("8cdd", "8cdc")), out, session));
        assertThrows(IOException.class, () -> Gt06.serve(input(LOCATION), out, session));
        assertThrows(IOException.class, () -> Gt06.serve(input("7878ff01"), out, session));
    }

    private static DataInputStream input(String value) {
        return new DataInputStream(new ByteArrayInputStream(hex(value)));
    }

    private static byte[] hex(String value) {
        return HexFormat.of().parseHex(value);
    }
}
