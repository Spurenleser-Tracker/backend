package pl.pasha.spurenleser.backend;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrackerModelTest {
    @Test
    void modelHintsAreAvailableBeforeAndAfterEnrollment() {
        TrackerModel item = TrackerModel.resolve("TAT240");
        assertEquals("wake_window", item.describe(true).get("setup_hint"));
        Map<String, Object> output = new java.util.HashMap<>();
        item.setup(output, "gps.example.org", 21003);
        assertEquals("wake_window", output.get("setup_hint"));
    }

    @Test
    void allTeltonikaProfilesPreserveSmsPrefixAndExistingApn() {
        int count = 0;
        for (TrackerModel item : TrackerModel.values()) {
            if (item.protocol == TrackerProtocol.TELTONIKA) {
                count++;
                assertEquals("  getver", item.describe(true).get("query_sms"));
                List<String> sms = item.commands("gps.example.org", 21003);
                assertEquals(item == TrackerModel.resolve("FMC650") ? 7 : 3, sms.size());
                assertEquals("  setparam 2004:gps.example.org;2005:21003;2006:0", sms.get(sms.size() / 2));
                assertTrue(sms.stream().allMatch(body -> body.startsWith("  ") && body.length() <= 160));
                assertEquals(sms.subList(0, sms.size() / 2), sms.subList(sms.size() / 2 + 1, sms.size()));
                List<Map<String, String>> steps = item.steps("gps.example.org", 21003);
                int apn = index(steps, "APN");
                int server = index(steps, "SERVER");
                assertTrue(apn > 0 && apn < server);
                assertEquals("  setparam 2001:{apn}", steps.get(apn).get("command"));
                assertFalse(sms.contains(steps.get(apn).get("command")));
            }
        }
        assertTrue(count >= 14);
    }

    @Test
    void gt06SelectsAddressModeAndQueriesBeforeAndAfter() {
        for (String name : List.of("GT06N", "JM-VL03")) {
            TrackerModel item = TrackerModel.resolve(name);
            assertEquals("PARAM#", item.describe(true).get("query_sms"));
            assertEquals(List.of("GPRSSET#", "SERVER,1,gps.example.org,22002,0#", "GPRSSET#"),
                    item.commands("gps.example.org", 22002));
            assertEquals("SERVER,0,192.0.2.1,22002,0#", item.commands("192.0.2.1", 22002).get(1));
            assertEquals(Map.of("kind", "APN", "command", "APN,{apn}#"), item.steps("192.0.2.1", 22002).get(1));
        }
    }

    @Test
    void eco5UsesConfiguratorForDnsAndKeepsSecondaryServerWithIpv4() {
        TrackerModel item = TrackerModel.resolve("Eco5");
        assertEquals(" imei", item.describe(true).get("query_sms"));
        assertTrue(item.commands("gps.example.org", 23000).isEmpty());
        assertTrue(item.steps("gps.example.org", 23000).isEmpty());
        assertEquals(List.of(" getapn", " setconnection *old*,*old*,*old*,TCP,192.0.2.1,23000,*old*,*old*", " getapn"),
                item.commands("192.0.2.1", 23000));
        assertEquals(List.of("READ", "SERVER", "VERIFY"),
                item.steps("192.0.2.1", 23000).stream().map(step -> step.get("kind")).toList());
    }

    @Test
    void setupReturnsBothContractsAndRejectsUnsafeDestinations() {
        TrackerModel item = TrackerModel.resolve("FMC650");
        Map<String, Object> output = new java.util.HashMap<>();
        item.setup(output, "gps.example.org", 21003);
        assertEquals(item.commands("gps.example.org", 21003), output.get("setup_sms"));
        assertEquals(item.steps("gps.example.org", 21003), output.get("setup_steps"));
        assertEquals(List.of("READ", "READ", "READ", "APN", "SERVER", "VERIFY", "VERIFY", "VERIFY"),
                item.steps("gps.example.org", 21003).stream().map(step -> step.get("kind")).toList());
        assertThrows(IllegalArgumentException.class, () -> item.steps("bad;host", 21003));
        assertThrows(IllegalArgumentException.class, () -> item.steps("gps.example.org", 65536));
        assertThrows(ApiException.class, () -> TrackerModel.resolve("Unknown"));
    }

    private static int index(List<Map<String, String>> steps, String kind) {
        for (int i = 0; i < steps.size(); i++) {
            if (kind.equals(steps.get(i).get("kind"))) {
                return i;
            }
        }
        return -1;
    }
}
