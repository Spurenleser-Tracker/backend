package pl.pasha.spurenleser.backend;

import java.io.IOException;
import java.util.List;

interface TrackerSession {
    boolean login(String imei) throws IOException;

    void heartbeat() throws IOException;

    void save(List<TrackerFix> fixes) throws IOException;
}
