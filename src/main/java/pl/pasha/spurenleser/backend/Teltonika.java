package pl.pasha.spurenleser.backend;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class Teltonika {
    private static final int MAX_PACKET = 65536;

    private Teltonika() {
    }

    static void serve(DataInputStream in, DataOutputStream out, TrackerSession session) throws IOException {
        int length = in.readUnsignedShort();
        if (length != 15) {
            throw new IOException("Invalid Teltonika IMEI length");
        }
        byte[] identity = new byte[length];
        in.readFully(identity);
        String imei = new String(identity, StandardCharsets.US_ASCII);
        if (!imei.matches("[0-9]{15}")) {
            throw new IOException("Invalid Teltonika IMEI");
        }
        boolean accepted = session.login(imei);
        out.writeByte(accepted ? 1 : 0);
        out.flush();
        if (!accepted) {
            return;
        }

        while (true) {
            int first = in.read();
            if (first < 0) {
                return;
            }
            int preamble = (first << 24) | (in.readUnsignedByte() << 16)
                    | (in.readUnsignedByte() << 8) | in.readUnsignedByte();
            if (preamble != 0) {
                throw new IOException("Invalid Teltonika preamble");
            }
            int size = in.readInt();
            if (size < 3 || size > MAX_PACKET) {
                throw new IOException("Invalid Teltonika packet length");
            }
            byte[] data = new byte[size];
            in.readFully(data);
            int crc = in.readInt();
            if (crc != crc16(data)) {
                throw new IOException("Invalid Teltonika CRC");
            }
            List<TrackerFix> fixes = decode(data);
            session.save(fixes);
            out.writeInt(fixes.size());
            out.flush();
        }
    }

    static List<TrackerFix> decode(byte[] data) throws IOException {
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(data));
        int codec = input.readUnsignedByte();
        boolean extended = codec == 0x8e;
        if (!extended && codec != 0x08) {
            throw new IOException("Unsupported Teltonika codec");
        }
        int count = input.readUnsignedByte();
        if (count == 0) {
            throw new IOException("Empty Teltonika packet");
        }
        List<TrackerFix> fixes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            fixes.add(readFix(input, extended));
        }
        if (input.readUnsignedByte() != count || input.available() != 0) {
            throw new IOException("Invalid Teltonika record count");
        }
        return fixes;
    }

    private static TrackerFix readFix(DataInputStream input, boolean extended) throws IOException {
        long timestamp = input.readLong();
        if (timestamp < 0) {
            throw new IOException("Invalid Teltonika timestamp");
        }
        int priority = input.readUnsignedByte();
        double longitude = input.readInt() / 10000000.0;
        double latitude = input.readInt() / 10000000.0;
        int altitude = input.readShort();
        int course = input.readUnsignedShort();
        int satellites = input.readUnsignedByte();
        int speed = input.readUnsignedShort();
        boolean valid = satellites > 0 && Math.abs(latitude) <= 90 && Math.abs(longitude) <= 180;
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("altitude_m", altitude);
        extra.put("satellites", satellites);
        extra.put("priority", priority);
        extra.put("event_id", readNumber(input, extended));
        int total = readNumber(input, extended);
        int seen = 0;
        for (int width : new int[] {1, 2, 4, 8}) {
            int elements = readNumber(input, extended);
            seen += elements;
            if (seen > total) {
                throw new IOException("Invalid Teltonika IO count");
            }
            for (int i = 0; i < elements; i++) {
                int id = readNumber(input, extended);
                if (width == 1) {
                    int value = input.readUnsignedByte();
                    if ((id == 239 || id == 240) && value <= 1) {
                        extra.put(id == 239 ? "ignition" : "movement", value == 1);
                    } else if (id == 113 && value <= 100) {
                        extra.put("battery_percent", value);
                    }
                } else if (width == 2 && (id == 66 || id == 67)) {
                    extra.put(id == 66 ? "external_mv" : "battery_mv", input.readUnsignedShort());
                } else {
                    input.skipNBytes(width);
                }
            }
        }
        if (extended) {
            int elements = input.readUnsignedShort();
            seen += elements;
            if (seen > total) {
                throw new IOException("Invalid Teltonika IO count");
            }
            for (int i = 0; i < elements; i++) {
                input.readUnsignedShort();
                int size = input.readUnsignedShort();
                if (input.skipBytes(size) != size) {
                    throw new EOFException("Incomplete Teltonika IO value");
                }
            }
        }
        if (seen != total) {
            throw new IOException("Invalid Teltonika IO count");
        }
        return new TrackerFix(Instant.ofEpochMilli(timestamp), valid, latitude, longitude, speed, course, extra);
    }

    private static int readNumber(DataInputStream input, boolean extended) throws IOException {
        return extended ? input.readUnsignedShort() : input.readUnsignedByte();
    }

    static int crc16(byte[] data) {
        int crc = 0;
        for (byte value : data) {
            crc ^= value & 0xff;
            for (int i = 0; i < 8; i++) {
                crc = (crc & 1) != 0 ? (crc >>> 1) ^ 0xa001 : crc >>> 1;
            }
        }
        return crc;
    }
}
