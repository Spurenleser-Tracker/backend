package pl.pasha.spurenleser.backend;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

final class Gt06 {
    private Gt06() {
    }

    static void serve(DataInputStream in, DataOutputStream out, TrackerSession session) throws IOException {
        boolean loggedIn = false;
        int marker;
        while ((marker = in.read()) != -1) {
            int second = in.readUnsignedByte();
            if ((marker != 0x78 && marker != 0x79) || second != marker) {
                throw new IOException("Invalid GT06 frame marker");
            }
            boolean extended = marker == 0x79;
            int length = extended ? in.readUnsignedShort() : in.readUnsignedByte();
            if (length < 5 || length > 2048) {
                throw new IOException("Invalid GT06 frame length");
            }
            byte[] body = new byte[length];
            in.readFully(body);
            if (in.readUnsignedShort() != 0x0d0a) {
                throw new IOException("Invalid GT06 frame ending");
            }
            ByteArrayOutputStream checked = new ByteArrayOutputStream();
            if (extended) {
                checked.write(length >> 8);
            }
            checked.write(length);
            checked.write(body, 0, length - 2);
            int expected = ((body[length - 2] & 0xff) << 8) | (body[length - 1] & 0xff);
            if (crc(checked.toByteArray()) != expected) {
                throw new IOException("Invalid GT06 checksum");
            }
            int protocol = body[0] & 0xff;
            int serial = ((body[length - 4] & 0xff) << 8) | (body[length - 3] & 0xff);
            byte[] payload = java.util.Arrays.copyOfRange(body, 1, length - 4);
            if (protocol == 0x01) {
                if (loggedIn || payload.length < 8) {
                    throw new IOException("Invalid GT06 login");
                }
                String imei = imei(payload);
                if (!session.login(imei)) {
                    return;
                }
                loggedIn = true;
                acknowledge(out, protocol, serial);
            } else {
                if (!loggedIn) {
                    throw new IOException("GT06 login required");
                }
                if (protocol == 0x12 || protocol == 0x22) {
                    session.save(List.of(location(payload)));
                } else if (protocol == 0x13) {
                    if (payload.length < 3) {
                        throw new IOException("Invalid GT06 heartbeat");
                    }
                    session.heartbeat();
                    acknowledge(out, protocol, serial);
                }
            }
        }
    }

    private static String imei(byte[] payload) throws IOException {
        StringBuilder digits = new StringBuilder(16);
        for (int i = 0; i < 8; i++) {
            int value = payload[i] & 0xff;
            if ((value >> 4) > 9 || (value & 15) > 9) {
                throw new IOException("Invalid GT06 device identity");
            }
            digits.append(value >> 4).append(value & 15);
        }
        if (digits.charAt(0) != '0') {
            throw new IOException("Invalid GT06 device identity");
        }
        return digits.substring(1);
    }

    private static TrackerFix location(byte[] payload) throws IOException {
        if (payload.length < 18) {
            throw new IOException("Invalid GT06 location");
        }
        ByteBuffer data = ByteBuffer.wrap(payload);
        int year = 2000 + Byte.toUnsignedInt(data.get());
        int month = Byte.toUnsignedInt(data.get());
        int day = Byte.toUnsignedInt(data.get());
        int hour = Byte.toUnsignedInt(data.get());
        int minute = Byte.toUnsignedInt(data.get());
        int second = Byte.toUnsignedInt(data.get());
        int satellites = data.get() & 15;
        long latitude = Integer.toUnsignedLong(data.getInt());
        long longitude = Integer.toUnsignedLong(data.getInt());
        int speed = Byte.toUnsignedInt(data.get());
        int flags = Short.toUnsignedInt(data.getShort());
        int course = flags & 0x03ff;
        if (latitude > 162_000_000L || longitude > 324_000_000L || course > 360) {
            throw new IOException("Invalid GT06 coordinates or course");
        }
        double lat = latitude / 1_800_000.0 * ((flags & 0x0400) != 0 ? 1 : -1);
        double lon = longitude / 1_800_000.0 * ((flags & 0x0800) != 0 ? -1 : 1);
        try {
            return new TrackerFix(LocalDateTime.of(year, month, day, hour, minute, second)
                    .toInstant(ZoneOffset.UTC), (flags & 0x1000) != 0, lat, lon, speed, course,
                    Map.of("satellites", satellites));
        } catch (DateTimeException exception) {
            throw new IOException("Invalid GT06 timestamp", exception);
        }
    }

    private static void acknowledge(DataOutputStream out, int protocol, int serial) throws IOException {
        byte[] checked = {5, (byte) protocol, (byte) (serial >> 8), (byte) serial};
        out.writeShort(0x7878);
        out.write(checked);
        out.writeShort(crc(checked));
        out.writeShort(0x0d0a);
        out.flush();
    }

    private static int crc(byte[] bytes) {
        int value = 0xffff;
        for (byte b : bytes) {
            value ^= b & 0xff;
            for (int bit = 0; bit < 8; bit++) {
                value = (value >>> 1) ^ ((value & 1) != 0 ? 0x8408 : 0);
            }
        }
        return (~value) & 0xffff;
    }
}
