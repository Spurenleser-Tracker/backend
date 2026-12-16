package pl.pasha.spurenleser.backend;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Locale;

enum TrackerProtocol {
    TELTONIKA(Teltonika::serve), GT06(Gt06::serve), RUPTELA(Ruptela::serve);

    interface Decoder {
        void serve(DataInputStream in, DataOutputStream out, TrackerSession session) throws IOException;
    }

    final Decoder decoder;

    TrackerProtocol(Decoder decoder) {
        this.decoder = decoder;
    }

    String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    String key(String imei, int port) {
        return Api.digest(id() + ":" + imei + ":" + port);
    }
}
