package pl.pasha.spurenleser.backend;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

final class Ruptela {
    private static final int MAX_PACKET = 1024;

    private Ruptela() {
    }

    static void serve(DataInputStream in, DataOutputStream out, TrackerSession session) throws IOException {
        int first;
        while ((first = in.read()) != -1) {
            int length = (first << 8) | in.readUnsignedByte();
            if (length < 11 || length > MAX_PACKET) {
                throw new IOException("Invalid Ruptela packet length");
            }
            byte[] data = new byte[length];
            in.readFully(data);
            int checksum = in.readUnsignedShort();
            if (crc(data) != checksum) {
                throw new IOException("Invalid Ruptela checksum");
            }
            ByteBuffer packet = ByteBuffer.wrap(data);
            long identity = packet.getLong();
            if (identity <= 0 || identity > 999_999_999_999_999L) {
                throw new IOException("Invalid Ruptela identity");
            }
            int command = unsignedByte(packet);
            if (command != 1 && command != 68) {
                throw new IOException("Unsupported Ruptela command");
            }
            unsignedByte(packet); // Remaining records on the tracker
            int count = unsignedByte(packet);
            if (count == 0) {
                throw new IOException("Invalid Ruptela record count");
            }
            List<TrackerFix> fixes = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                fixes.add(record(packet, command == 68));
            }
            if (packet.hasRemaining()) {
                throw new IOException("Unexpected Ruptela packet data");
            }
            if (!session.login(String.format(java.util.Locale.ROOT, "%015d", identity))) {
                throw new IOException("Unknown Ruptela device");
            }
            session.save(fixes);
            out.write(new byte[] {0, 2, 100, 1, 0x13, (byte) 0xbc});
            out.flush();
        }
    }

    private static TrackerFix record(ByteBuffer packet, boolean extended) throws IOException {
        require(packet, extended ? 26 : 24);
        long seconds = Integer.toUnsignedLong(packet.getInt());
        int sequence = unsignedByte(packet);
        int part = extended ? unsignedByte(packet) : 0;
        int priority = unsignedByte(packet);
        double longitude = packet.getInt() / 10_000_000.0;
        double latitude = packet.getInt() / 10_000_000.0;
        double altitude = packet.getShort() / 10.0;
        double angle = Short.toUnsignedInt(packet.getShort()) / 100.0;
        int satellites = unsignedByte(packet);
        int speed = Short.toUnsignedInt(packet.getShort());
        int hdop = unsignedByte(packet);
        int event = extended ? Short.toUnsignedInt(packet.getShort()) : unsignedByte(packet);
        Map<String, Object> io = new HashMap<>();
        for (int width : new int[] {1, 2, 4, 8}) {
            int size = unsignedByte(packet);
            require(packet, size * (width + (extended ? 2 : 1)));
            for (int i = 0; i < size; i++) {
                int id = extended ? Short.toUnsignedInt(packet.getShort()) : unsignedByte(packet);
                Object value = switch (width) {
                    case 1 -> unsignedByte(packet);
                    case 2 -> Short.toUnsignedInt(packet.getShort());
                    case 4 -> Integer.toUnsignedLong(packet.getInt());
                    default -> {
                        byte[] bytes = new byte[8];
                        packet.get(bytes);
                        yield HexFormat.of().formatHex(bytes);
                    }
                };
                io.put(Integer.toString(id), value);
            }
        }
        Map<String, Object> extra = new HashMap<>();
        extra.put("altitude_m", altitude);
        extra.put("satellites", satellites);
        extra.put("hdop", hdop / 10.0);
        extra.put("priority", priority);
        extra.put("event_id", event);
        extra.put("timestamp_extension", sequence);
        extra.put("record_extension", part);
        extra.put("io", io);
        boolean valid = satellites > 0 && hdop != 254 && Math.abs(latitude) <= 90 && Math.abs(longitude) <= 180;
        return new TrackerFix(Instant.ofEpochSecond(seconds), valid, latitude, longitude, speed, (int) angle, extra);
    }

    private static int unsignedByte(ByteBuffer packet) throws IOException {
        require(packet, 1);
        return Byte.toUnsignedInt(packet.get());
    }

    private static void require(ByteBuffer packet, int length) throws IOException {
        if (packet.remaining() < length) {
            throw new IOException("Truncated Ruptela record");
        }
    }

    private static int crc(byte[] data) {
        int result = 0;
        for (byte value : data) {
            result ^= Byte.toUnsignedInt(value);
            for (int bit = 0; bit < 8; bit++) {
                result = (result & 1) == 0 ? result >>> 1 : (result >>> 1) ^ 0x8408;
            }
        }
        return result;
    }
}
