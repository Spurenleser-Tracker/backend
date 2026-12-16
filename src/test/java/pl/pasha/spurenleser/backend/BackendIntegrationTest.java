package pl.pasha.spurenleser.backend;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.bson.Document;
import org.bson.types.Binary;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCrypt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "GOOGLE_CLIENT_ID=", "TRUSTED_PROXY_IP=192.0.2.254"})
@EnabledIfEnvironmentVariable(named = "TRACKER_TEST_MONGO_URI", matches = ".+")
class BackendIntegrationTest {
    private static final String DATABASE = "tracker_java_contract_" + UUID.randomUUID().toString().replace("-", "");
    private static final String OWNER = "usr_contract_owner";
    private static final String OTHER = "usr_contract_other";
    private static final String PASSWORD = "contract-password-12345";
    private static final String BOOT = "0123456789abcdef0123456789abcdef";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static MongoClient mongo;
    private static MongoDatabase database;
    private static String passwordHash;

    @Value("${local.server.port}")
    private int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("MONGO_URI", () -> System.getenv("TRACKER_TEST_MONGO_URI"));
        registry.add("MONGO_DATABASE", () -> DATABASE);
        registry.add("TRACKER_TCP_HOST", () -> "gps.example.org");
    }

    @BeforeAll
    static void openDatabase() {
        mongo = MongoClients.create(System.getenv("TRACKER_TEST_MONGO_URI"));
        database = mongo.getDatabase(DATABASE);
        passwordHash = BCrypt.hashpw(PASSWORD, BCrypt.gensalt(12));
    }

    @AfterAll
    static void cleanDatabase() {
        database.drop();
        mongo.close();
        HTTP.close();
    }

    @org.springframework.beans.factory.annotation.Autowired
    private TrackerServer server;

    @Test
    void externalCatalogAndEnrollmentRequireAnAccountAndEnabledListener() throws Exception {
        String path = "/v1/devices/external";
        call(401, "GET", path + "/models", "", null);
        List<Map<String, Object>> catalog = maps(call(200, "GET", path + "/models", OWNER, null).get("models"));
        assertEquals(17, catalog.size());
        assertTrue(catalog.stream().noneMatch(entry -> Boolean.TRUE.equals(entry.get("available"))));
        Map<String, String> form = Map.of("model", "FMC920", "imei", "123456789012345", "name", "Car");
        call(401, "POST", path, "", form);
        call(409, "POST", path, OWNER, form);
        call(400, "POST", path, OWNER, Map.of("model", "unknown", "imei", "123456789012345", "name", "Car"));
        call(400, "POST", path, OWNER, Map.of("model", "FMC920", "imei", "12345", "name", "Car"));
    }

    @Test
    void externalDeviceUsesAccountDestinationAndCommitsBeforeAck() throws Exception {
        String imei = "123456789012345";
        String add = "/v1/devices/external";
        Map<String, String> form = Map.of("name", "Car", "model", "FMC920", "imei", imei);
        try {
            int first = server.listen(TrackerProtocol.TELTONIKA, new InetSocketAddress("127.0.0.1", 0));
            server.listen(TrackerProtocol.TELTONIKA, new InetSocketAddress("127.0.0.1", 0));
            try (Socket socket = new Socket("127.0.0.1", first)) {
                socket.setSoTimeout(3000);
                new DataOutputStream(socket.getOutputStream()).writeUTF(imei);
                assertEquals(0, socket.getInputStream().read());
            }
            Map<String, Object> result = call(200, "POST", add, OWNER, form);
            String id = (String) result.get("id");
            String path = "/v1/devices/" + id;
            int tcp = ((Number) result.get("tcp_port")).intValue();
            assertEquals("teltonika", result.get("protocol"));
            assertEquals("gps.example.org", result.get("tcp_host"));
            assertTrue(((List<?>) result.get("setup_sms")).contains("  setparam 2004:gps.example.org;2005:" + tcp + ";2006:0"));
            assertFalse(result.containsKey("imei"));
            assertEquals(id, call(200, "POST", add, OWNER, form).get("id"));
            Map<String, Object> other = call(200, "POST", add, OTHER, form);
            assertFalse(other.get("tcp_port").equals(result.get("tcp_port")));
            assertFalse(other.get("id").equals(id));
            call(404, "GET", path + "/position", OTHER, null);
            call(409, "POST", path + "/commands", OWNER, Map.of("text", "STATUS"));
            try (Socket socket = new Socket("127.0.0.1", tcp);
                    DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                    DataInputStream in = new DataInputStream(socket.getInputStream())) {
                socket.setSoTimeout(5000);
                out.writeUTF(imei);
                assertEquals(1, in.read());
                byte[] packet = TeltonikaTest.packet(true, 7);
                for (int attempt = 0; attempt < 3; attempt++) {
                    out.writeInt(0);
                    out.writeInt(packet.length);
                    out.write(packet);
                    out.writeInt(Teltonika.crc16(packet));
                    if (attempt == 2) {
                        assertEquals(-1, in.read());
                        break;
                    }
                    assertEquals(1, in.readInt());
                    assertEquals(2, database.getCollection("events").countDocuments(new Document("device", id)));
                    Map<String, Object> power = call(200, "GET", path + "/battery", OWNER, null);
                    assertEquals(75.0, ((Map<?, ?>) power.get("data")).get("battery_percent"));
                    assertEquals("teltonika", call(200, "GET", path + "/position", OWNER, null).get("source"));
                    if (attempt == 1) {
                        assertEquals(0, database.getCollection("events").countDocuments(new Document("device", other.get("id"))));
                        call(204, "DELETE", path, OWNER, null);
                    }
                }
                assertEquals(0, database.getCollection("events").countDocuments(new Document("device", id)));
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void sharingNeverExposesTheOwnerSetupOrReassignsADeletedRoute() throws Exception {
        String add = "/v1/devices/external";
        Map<String, String> form = Map.of("name", "Car", "model", "JM-VL03", "imei", "123456789012345");
        try {
            server.listen(TrackerProtocol.GT06, new InetSocketAddress("127.0.0.1", 0));
            server.listen(TrackerProtocol.GT06, new InetSocketAddress("127.0.0.1", 0));
            Map<String, Object> device = call(200, "POST", add, OWNER, form);
            String base = "/v1/devices/" + device.get("id");
            Map<String, Object> invite = call(201, "POST", base + "/shares", OWNER, Map.of("email", "other@example.test"));
            call(200, "POST", "/v1/invitations/accept", OTHER, Map.of("token", invite.get("token")));
            Map<String, Object> viewer = maps(call(200, "GET", "/v1/devices", OTHER, null).get("devices")).getFirst();
            assertEquals("viewer", viewer.get("access"));
            for (String field : List.of("tcp_host", "tcp_port", "setup_sms", "imei", "external_key")) {
                assertFalse(viewer.containsKey(field));
            }
            Map<String, Object> owner = maps(call(200, "GET", "/v1/devices", OWNER, null).get("devices")).getFirst();
            assertEquals(device.get("setup_sms"), owner.get("setup_sms"));
            call(204, "DELETE", base, OWNER, null);
            assertFalse(device.get("tcp_port").equals(call(200, "POST", add, OTHER, form).get("tcp_port")));
            Map<String, Object> restored = call(200, "POST", add, OWNER, form);
            assertEquals(device.get("tcp_port"), restored.get("tcp_port"));
            assertFalse(device.get("id").equals(restored.get("id")));
        } finally {
            server.stop();
        }
    }

    @Test
    void otherProtocolsDeliverPositionsAndKeepIdentitiesSeparate() throws Exception {
        try {
            for (TrackerProtocol protocol : List.of(TrackerProtocol.GT06, TrackerProtocol.RUPTELA)) {
                int tcp = server.listen(protocol, new InetSocketAddress("127.0.0.1", 0));
                String model = protocol == TrackerProtocol.GT06 ? "GT06N" : "Eco5";
                Map<String, Object> result = call(200, "POST", "/v1/devices/external", OWNER,
                        Map.of("name", protocol.id(), "imei", "123456789012345", "model", model));
                String id = (String) result.get("id");
                assertEquals(tcp, result.get("tcp_port"));
                try (Socket socket = new Socket("127.0.0.1", tcp)) {
                    socket.setSoTimeout(5000);
                    boolean gt = protocol == TrackerProtocol.GT06;
                    String packet = gt ? Gt06Test.LOGIN + Gt06Test.LOCATION + Gt06Test.HEARTBEAT : RuptelaTest.STANDARD;
                    socket.getOutputStream().write(HexFormat.of().parseHex(packet));
                    String expected = gt ? "787805010001d9dc0d0a787805130002db6a0d0a" : "0002640113bc";
                    assertEquals(expected, HexFormat.of().formatHex(socket.getInputStream().readNBytes(expected.length() / 2)));
                    assertEquals(protocol.id(), call(200, "GET", "/v1/devices/" + id + "/position", OWNER, null).get("source"));
                }
            }
        } finally {
            server.stop();
        }
    }

    @BeforeEach
    void seedGoCompatibleAccounts() {
        for (String collection : database.listCollectionNames()) {
            database.getCollection(collection).deleteMany(new Document());
        }
        database.getCollection("users").insertOne(new Document("_id", "user_contract_owner")
                .append("email", "owner@example.test")
                .append("password_hash", new Binary(passwordHash.getBytes(StandardCharsets.UTF_8))));
        database.getCollection("users").insertOne(new Document("_id", "user_contract_other")
                .append("email", "other@example.test").append("auth_version", 1L)
                .append("password_hash", new Binary(passwordHash.getBytes(StandardCharsets.UTF_8))));
        legacySession(OWNER, "user_contract_owner", 0L);
        legacySession(OTHER, "user_contract_other", 1L);
    }

    @Test
    void savedPlacesBelongToOneAccount() throws Exception {
        String path = "/v1/places";
        Map<String, Object> place = Map.of("name", "Park", "address", "Warsaw", "latitude", 52.24, "longitude", 21);
        call(401, "GET", path, "", null);
        call(400, "POST", path, OWNER, Map.of("name", "Park", "latitude", 91, "longitude", 0));
        call(400, "POST", path + "/search", OWNER, Map.of("address", " "));
        String item = path + "/" + call(201, "POST", path, OWNER, place).get("id");
        assertTrue(maps(call(200, "GET", path, OTHER, null).get("places")).isEmpty());
        call(404, "PUT", item, OTHER, place);
        call(404, "DELETE", item, OTHER, null);
        call(200, "PUT", item, OWNER, Map.of("name", "Museum", "latitude", 0, "longitude", -180));
        assertEquals("Museum", maps(call(200, "GET", path, OWNER, null).get("places")).getFirst().get("name"));
        call(204, "DELETE", item, OWNER, null);
        assertTrue(maps(call(200, "GET", path, OWNER, null).get("places")).isEmpty());
    }

    @Test
    void sharingIsEmailBoundSingleUseRevocableAndReadOnly() throws Exception {
        Provisioned item = ownedDevice("aabbcc112233");
        String base = "/v1/devices/" + item.id();
        String path = base + "/shares";
        String accept = "/v1/invitations/accept";
        Map<String, String> email = Map.of("email", "OTHER@example.test");
        call(400, "POST", path, OWNER, Map.of("email", "owner@example.test"));
        Map<String, Object> invite = call(201, "POST", path, OWNER, email);
        Map<String, Object> body = Map.of("token", invite.get("token"));
        call(409, "POST", path, OWNER, email);
        call(404, "POST", accept, OWNER, body);
        call(404, "GET", base + "/position", OTHER, null);
        assertTrue(maps(call(200, "GET", "/v1/devices", OTHER, null).get("devices")).isEmpty());
        call(200, "POST", accept, OTHER, body);
        call(404, "POST", accept, OTHER, body);
        call(200, "POST", "/v1/telemetry", item.token(), batch(position(item.id(), 1, Instant.now().minusSeconds(1))));
        Map<String, Object> visible = maps(call(200, "GET", "/v1/devices", OTHER, null).get("devices")).getFirst();
        assertEquals("viewer", visible.get("access"));
        assertFalse(visible.containsKey("sim_phone"));
        call(200, "GET", base + "/position", OTHER, null);
        String range = "/history?from=" + Instant.now().minusSeconds(60) + "&to=" + Instant.now();
        assertEquals(1, maps(call(200, "GET", base + range, OTHER, null).get("events")).size());
        for (String endpoint : List.of("/commands", "/shares", "/sms", "/diagnostics")) {
            call(404, "GET", base + endpoint, OTHER, null);
        }
        call(404, "POST", path, OTHER, email);
        call(404, "POST", base + "/name", OTHER, Map.of("name", "Changed"));
        call(409, "POST", base + "/commands", OTHER, Map.of("text", "STATUS"));
        call(404, "DELETE", base, OTHER, null);
        call(404, "DELETE", path + "/" + invite.get("id"), OTHER, null);
        call(204, "DELETE", path + "/" + invite.get("id"), OWNER, null);
        call(404, "GET", base + "/position", OTHER, null);
        call(404, "GET", base + range, OTHER, null);
        call(200, "GET", base + "/position", OWNER, null);
    }

    @Test
    void inviteBeforeSignupAndCancelPendingInvitation() throws Exception {
        String path = "/v1/devices/" + ownedDevice("ab1234567890").id() + "/shares";
        Map<String, String> recipient = Map.of("email", "new@example.test");
        Map<String, Object> cancelled = call(201, "POST", path, OWNER, recipient);
        call(204, "DELETE", path + "/" + cancelled.get("id"), OWNER, null);
        Map<String, Object> invite = call(201, "POST", path, OWNER, recipient);
        call(201, "POST", "/v1/auth/register", "", Map.of("email", "new@example.test", "password", PASSWORD));
        String token = (String) call(200, "POST", "/v1/auth/login", "", Map.of(
                "email", "new@example.test", "password", PASSWORD)).get("access_token");
        call(404, "POST", "/v1/invitations/accept", token, Map.of("token", cancelled.get("token")));
        call(200, "POST", "/v1/invitations/accept", token, Map.of("token", invite.get("token")));
    }

    private static final class LiveMessages implements java.net.http.WebSocket.Listener {
        private final java.util.concurrent.BlockingQueue<String> messages = new java.util.concurrent.LinkedBlockingQueue<>();
        private final java.util.concurrent.BlockingQueue<Integer> closed = new java.util.concurrent.LinkedBlockingQueue<>();
        private final StringBuilder pending = new StringBuilder();

        @Override
        public java.util.concurrent.CompletionStage<?> onText(java.net.http.WebSocket socket, CharSequence data, boolean last) {
            pending.append(data);
            if (last) {
                messages.add(pending.toString());
                pending.setLength(0);
            }
            socket.request(1);
            return null;
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onClose(java.net.http.WebSocket socket, int code, String reason) {
            closed.add(code);
            return null;
        }

        String next() throws Exception {
            String message = messages.poll(5, java.util.concurrent.TimeUnit.SECONDS);
            assertNotNull(message, "Expected a WebSocket notification");
            return JSON.readTree(message).path("type").asText();
        }
    }

    private java.net.http.WebSocket live(String token, LiveMessages listener) {
        java.net.http.WebSocket socket = HTTP.newWebSocketBuilder()
                .buildAsync(URI.create("ws://127.0.0.1:" + port + "/v1/live"), listener).join();
        socket.sendText(Api.json(Map.of("type", "authenticate", "token", token)), true).join();
        return socket;
    }

    @Test
    void liveUpdatesAreOwnerScopedAndReconnectResynchronizes() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        LiveMessages owner = new LiveMessages();
        LiveMessages other = new LiveMessages();
        java.net.http.WebSocket ownerSocket = live(OWNER, owner);
        java.net.http.WebSocket otherSocket = live(OTHER, other);
        try {
            assertEquals("ready", owner.next());
            assertEquals("ready", other.next());
            call(200, "POST", "/v1/telemetry", device.token(), batch(position(device.id(), 1, Instant.now().minusSeconds(1))));
            assertEquals("changed", owner.next());
            assertEquals(null, other.messages.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS));
            assertEquals(1, ((Number) call(200, "GET", "/v1/devices/" + device.id() + "/position", OWNER, null).get("seq")).intValue());
            call(201, "POST", "/v1/devices/" + device.id() + "/commands", OWNER, Map.of("text", "STATUS"));
            assertEquals("changed", owner.next());
            ownerSocket.sendClose(1000, "reconnect").join();
            LiveMessages resumed = new LiveMessages();
            ownerSocket = live(OWNER, resumed);
            assertEquals("ready", resumed.next());
            database.getCollection("sessions").deleteOne(new Document("_id", Api.digest(OWNER)));
            call(200, "POST", "/v1/telemetry", device.token(), batch(position(device.id(), 2, Instant.now())));
            assertEquals(4401, resumed.closed.poll(5, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(resumed.messages.isEmpty());
        } finally {
            ownerSocket.abort();
            otherSocket.abort();
        }
    }

    @Test
    void liveRejectsInvalidAndDeviceTokens() throws Exception {
        for (String token : List.of("usr_invalid", "dev_invalid")) {
            LiveMessages listener = new LiveMessages();
            java.net.http.WebSocket socket = live(token, listener);
            try {
                assertEquals(4401, listener.closed.poll(5, java.util.concurrent.TimeUnit.SECONDS));
                assertTrue(listener.messages.isEmpty());
            } finally {
                socket.abort();
            }
        }
    }

    @Test
    void futureDiagnosticInTheSameBatchDoesNotBlockValidPositionsOrChangeReplayIdentity() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        Map<String, Object> diagnostic = position(device.id(), 300, Instant.parse("2080-01-01T00:00:00Z"));
        diagnostic.put("type", "diagnostics");
        diagnostic.put("source", "device");
        diagnostic.put("data", Map.of("stage", "upload"));
        Map<String, Object> fix = position(device.id(), 301, Instant.now().minusSeconds(10));
        call(200, "POST", "/v1/telemetry", device.token(), batch(diagnostic, fix));
        call(200, "POST", "/v1/telemetry", device.token(), batch(diagnostic, fix));
        assertEquals(2, database.getCollection("events").countDocuments(new Document("device", device.id())));
        Document saved = database.getCollection("events").find(new Document("_id", eventId(device.id(), 300))).first();
        assertNotNull(saved);
        assertEquals(null, saved.get("recorded_at"));
        assertEquals(false, saved.getBoolean("clock_valid"));
        assertEquals("2080-01-01T00:00:00Z", saved.getString("reported_utc"));
        assertEquals(301, ((Number) call(200, "GET", "/v1/devices/" + device.id() + "/position", OWNER, null).get("seq")).intValue());
    }

    @Test
    void concurrentRegistrationCreatesOneIdentityAndInvalidRequestsAreRateLimited() throws Exception {
        String token = "dev_" + "f".repeat(64);
        Map<String, Object> input = Map.of("device_id", "aabbcc778899", "claim_code", "claim_" + "d".repeat(32));
        List<Callable<Integer>> attempts = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            attempts.add(() -> request("POST", "/v1/device/register", token, input).statusCode());
        }
        assertTrue(concurrent(attempts).stream().allMatch(status -> status == 200));
        assertEquals(1, database.getCollection("devices").countDocuments());
        for (int i = 8; i < 30; i++) {
            call(400, "POST", "/v1/device/register", "", input);
        }
        call(429, "POST", "/v1/device/register", token, input);
    }

    @Test
    void boardRegistrationIsIdempotentAndCannotReplaceOrResurrectAnIdentity() throws Exception {
        String id = "aabbcc112233";
        String token = "dev_" + "a".repeat(64);
        String claim = "claim_" + "b".repeat(32);
        Map<String, Object> input = Map.of("device_id", id, "claim_code", claim);
        call(400, "POST", "/v1/device/register", "", input);
        call(400, "POST", "/v1/device/register", token, Map.of("device_id", id, "claim_code", "claim_short"));
        assertEquals(false, call(200, "POST", "/v1/device/register", token, input).get("claimed"));
        assertEquals(false, call(200, "POST", "/v1/device/register", token, input).get("claimed"));
        Document stored = database.getCollection("devices").find(new Document("_id", id)).first();
        assertNotNull(stored);
        assertEquals(digest(token), stored.getString("token_hash"));
        assertEquals(digest(claim), stored.getString("claim_hash"));
        assertFalse(stored.toJson().contains(claim));
        call(409, "POST", "/v1/device/register", "dev_" + "c".repeat(64), input);
        call(409, "POST", "/v1/device/register", token, Map.of("device_id", id, "claim_code", "claim_" + "d".repeat(32)));
        call(403, "GET", "/v1/device/commands/next", token, null);
        call(200, "POST", "/v1/devices/claim", OWNER, Map.of("device_id", id, "claim_code", claim, "name", "New board"));
        assertEquals(true, call(200, "POST", "/v1/device/register", token, input).get("claimed"));
        call(409, "POST", "/v1/devices/claim", OTHER, Map.of("device_id", id, "claim_code", claim, "name", "Other"));
        assertFalse(database.getCollection("devices").find(new Document("_id", id)).first().containsKey("claim_hash"));
        call(204, "DELETE", "/v1/devices/" + id, OWNER, null);
        call(409, "POST", "/v1/device/register", token, input);
        call(409, "POST", "/v1/device/register", "dev_" + "e".repeat(64), input);
        assertEquals(0, database.getCollection("devices").countDocuments(new Document("_id", id)));
    }

    @Test
    void automaticallyRegisteredBoardSupportsBluetoothClaimAndDuplicateTokenIsRejected() throws Exception {
        String id = "aabbcc445566";
        String token = "dev_" + "a".repeat(64);
        String claim = "claim_" + "b".repeat(32);
        call(200, "POST", "/v1/device/register", token, Map.of("device_id", id, "claim_code", claim));
        call(409, "POST", "/v1/device/register", token, Map.of("device_id", "aabbcc445577", "claim_code", claim));
        String challenge = (String) call(200, "POST", "/v1/devices/challenge", OWNER, Map.of("device_id", id)).get("challenge");
        call(200, "POST", "/v1/devices/claim-bluetooth", OWNER, Map.of("device_id", id, "challenge", challenge,
                "proof", DeviceController.deviceProof(digest(token), challenge), "name", "Bluetooth board"));
        assertEquals(true, call(200, "POST", "/v1/device/register", token, Map.of("device_id", id, "claim_code", claim)).get("claimed"));
    }

    @Test
    void existingGoAccountsSessionsAndPasswordRevocationRemainCompatible() throws Exception {
        call(200, "GET", "/v1/devices", OWNER, null);
        Map<String, Object> login = call(200, "POST", "/v1/auth/login", "",
                Map.of("email", " OWNER@example.test ", "password", PASSWORD));
        assertEquals("user_contract_owner", login.get("user_id"));
        String token = (String) login.get("access_token");
        call(401, "POST", "/v1/auth/password", token, Map.of("new_password", "replacement-password-123"));
        Map<String, Object> changed = call(200, "POST", "/v1/auth/password", token,
                Map.of("current_password", PASSWORD, "new_password", "replacement-password-123"));
        call(401, "GET", "/v1/devices", OWNER, null);
        call(401, "GET", "/v1/devices", token, null);
        call(200, "GET", "/v1/devices", (String) changed.get("access_token"), null);
        call(401, "POST", "/v1/auth/login", "", Map.of("email", "owner@example.test", "password", PASSWORD));
        Document account = database.getCollection("users").find(new Document("_id", "user_contract_owner")).first();
        assertNotNull(account);
        assertTrue(account.get("password_hash") instanceof Binary);
        String newHash = new String(((Binary) account.get("password_hash")).getData(), StandardCharsets.UTF_8);
        assertTrue(BCrypt.checkpw("replacement-password-123", newHash));
        call(204, "POST", "/v1/auth/logout", (String) changed.get("access_token"), null);
        call(401, "GET", "/v1/devices", (String) changed.get("access_token"), null);
        database.getCollection("sessions").updateOne(new Document("_id", digest(OTHER)),
                new Document("$set", new Document("expires_at", Date.from(Instant.now().minusSeconds(1)))));
        call(401, "GET", "/v1/devices", OTHER, null);
    }

    @Test
    void registrationAndJsonContractArePreserved() throws Exception {
        call(200, "GET", "/healthz", "", null);
        call(200, "GET", "/readyz", "", null);
        Map<String, Object> credentials = Map.of("email", "new@example.test", "password", PASSWORD);
        call(201, "POST", "/v1/auth/register", "", credentials);
        call(409, "POST", "/v1/auth/register", "", credentials);
        call(200, "POST", "/v1/auth/login", "", credentials);
        call(401, "POST", "/v1/auth/login", "",
                Map.of("email", "new@example.test", "password", "wrong-password-12345"));
        call(400, "POST", "/v1/auth/register", "",
                Map.of("email", "bad", "password", PASSWORD));
        call(400, "POST", "/v1/auth/register", "",
                Map.of("email", "valid@example.test", "password", PASSWORD, "unexpected", true));
        HttpRequest request = HttpRequest.newBuilder(uri("/v1/auth/login"))
                .header("Content-Type", "text/plain").POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        assertEquals(415, HTTP.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        HttpRequest multiple = HttpRequest.newBuilder(uri("/v1/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{} {}"))
                .build();
        assertEquals(400, HTTP.send(multiple, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void atomicClaimAndBluetoothProofAreAccountScoped() throws Exception {
        Provisioned device = provision("000000000001");
        call(403, "POST", "/v1/telemetry", device.token(), batch(position(device.id(), 1, Instant.now().minusSeconds(60))));
        call(409, "POST", "/v1/devices/claim", OWNER,
                Map.of("device_id", device.id(), "claim_code", "wrong", "name", "Tracker"));
        List<Integer> statuses = concurrent(List.of(
                () -> request("POST", "/v1/devices/claim", OWNER, claimBody(device)).statusCode(),
                () -> request("POST", "/v1/devices/claim", OTHER, claimBody(device)).statusCode()));
        assertEquals(1, statuses.stream().filter(status -> status == 200).count());
        assertEquals(1, statuses.stream().filter(status -> status == 409).count());

        Provisioned bluetooth = provision("000000000002");
        String challenge = (String) call(200, "POST", "/v1/devices/challenge", OWNER,
                Map.of("device_id", bluetooth.id())).get("challenge");
        Map<String, Object> proof = new HashMap<>(Map.of("device_id", bluetooth.id(), "challenge", challenge,
                "proof", proof(bluetooth.token(), challenge), "name", "BLE tracker", "sim_phone", "+12025550123"));
        call(409, "POST", "/v1/devices/claim-bluetooth", OTHER, proof);
        String correctProof = (String) proof.put("proof", "0".repeat(64));
        call(403, "POST", "/v1/devices/claim-bluetooth", OWNER, proof);
        proof.put("proof", correctProof);
        assertEquals("+12025550123", call(200, "POST", "/v1/devices/claim-bluetooth", OWNER, proof).get("sim_phone"));
        call(200, "POST", "/v1/devices/claim-bluetooth", OWNER, proof);
        database.getCollection("device_challenges").updateOne(new Document("_id", challenge),
                new Document("$set", new Document("expires_at", Date.from(Instant.now().minusSeconds(1)))));
        call(409, "POST", "/v1/devices/claim-bluetooth", OWNER, proof);
        Map<String, Object> owned = call(200, "GET", "/v1/devices", OWNER, null);
        for (Map<String, Object> listed : maps(owned.get("devices"))) {
            assertFalse(listed.containsKey("token_hash") || listed.containsKey("claim_hash") || listed.containsKey("owner_id"));
        }
    }

    @Test
    void connectionUsesDeviceContactAndReportedUploadInterval() throws Exception {
        assertTrue(maps(call(200, "GET", "/v1/operators", "", null).get("profiles")).stream()
                .anyMatch(profile -> "ua-kyivstar".equals(profile.get("id"))));
        Provisioned device = ownedDevice("000000000001");
        assertEquals("never_seen", maps(call(200, "GET", "/v1/devices", OWNER, null).get("devices")).getFirst().get("connectivity"));
        Map<String, Object> event = position(device.id(), 1, Instant.now().minusSeconds(7200));
        event.put("data", Map.of("send_seconds", 900, "cycle_seconds", 10, "tracking_mode", "stationary"));
        event.put("type", "battery");
        call(200, "POST", "/v1/telemetry", device.token(), batch(event));
        Map<String, Object> fresh = maps(call(200, "GET", "/v1/devices", OWNER, null).get("devices")).getFirst();
        assertEquals("online", fresh.get("connectivity"));
        assertEquals(900, ((Number) fresh.get("expected_send_seconds")).intValue());
        Date old = Date.from(Instant.now().minusSeconds(2701));
        database.getCollection("devices").updateOne(new Document("_id", device.id()),
                new Document("$set", new Document("last_seen_at", old)));
        assertEquals("offline", maps(call(200, "GET", "/v1/devices", OWNER, null).get("devices")).getFirst().get("connectivity"));
        assertEquals(old, database.getCollection("devices").find(new Document("_id", device.id())).first().getDate("last_seen_at"));
        call(204, "GET", "/v1/device/commands/next", device.token(), null);
        assertEquals("online", maps(call(200, "GET", "/v1/devices", OWNER, null).get("devices")).getFirst().get("connectivity"));
    }

    @Test
    void ownerCanRenameDeviceWithoutChangingIdentityOrTelemetry() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        String path = "/v1/devices/" + device.id();
        call(200, "POST", "/v1/telemetry", device.token(), batch(position(device.id(), 1, Instant.now().minusSeconds(1))));

        Map<String, Object> input = Map.of("name", "  " + "é".repeat(50) + "  ");
        Map<String, Object> renamed = call(200, "POST", path + "/name", OWNER, input);
        assertEquals(device.id(), renamed.get("id"));
        assertEquals("é".repeat(50), renamed.get("name"));
        assertFalse(renamed.containsKey("token_hash") || renamed.containsKey("owner_id"));
        assertEquals(renamed, maps(call(200, "GET", "/v1/devices", OWNER, null).get("devices")).getFirst());
        assertEquals(1L, ((Number) call(200, "GET", path + "/position", OWNER, null).get("seq")).longValue());
        call(200, "POST", "/v1/telemetry", device.token(), batch(position(device.id(), 2, Instant.now().minusSeconds(1))));
    }

    @Test
    void rejectsInvalidAndUnauthorizedDeviceRenames() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        String path = "/v1/devices/" + device.id() + "/name";
        Map<String, Object> input = Map.of("name", "Changed");
        call(401, "POST", path, device.token(), input);
        call(404, "POST", path, OTHER, input);
        call(404, "POST", "/v1/devices/000000000002/name", OWNER, input);
        call(400, "POST", path, OWNER, Map.of("name", "   "));
        call(400, "POST", path, OWNER, Map.of("name", "x".repeat(101)));
        call(400, "POST", path, OWNER, Map.of("name", "é".repeat(51)));
        assertEquals("Contract tracker", maps(call(200, "GET", "/v1/devices", OWNER, null).get("devices")).getFirst().get("name"));
        database.getCollection("devices").updateOne(new Document("_id", device.id()),
                new Document("$set", new Document("deleting", true)));
        call(404, "POST", path, OWNER, input);
    }

    @Test
    void telemetryDeduplicatesAndPagesByEventTimeWithTenantIsolation() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        Provisioned other = provision("000000000002");
        call(200, "POST", "/v1/devices/claim", OTHER, claimBody(other));
        Instant recent = Instant.now().minusSeconds(3600).truncatedTo(ChronoUnit.MILLIS);
        Map<String, Object> event = position(device.id(), 1, recent);
        call(401, "POST", "/v1/telemetry", OWNER, batch(event));
        call(401, "GET", "/v1/devices", device.token(), null);
        call(400, "POST", "/v1/telemetry", other.token(), batch(event));
        call(404, "GET", "/v1/devices/" + device.id() + "/position", OTHER, null);
        call(200, "POST", "/v1/telemetry", device.token(), batch(event, event));
        Map<String, Object> changed = position(device.id(), 1, recent);
        map(changed.get("data")).put("latitude", 51.0);
        call(409, "POST", "/v1/telemetry", device.token(), batch(changed));
        call(200, "POST", "/v1/telemetry", device.token(), batch(position(device.id(), 2, recent.minusSeconds(7200))));
        call(200, "POST", "/v1/telemetry", device.token(), batch(position(device.id(), 3, recent)));
        assertEquals(3L, ((Number) call(200, "GET", "/v1/devices/" + device.id() + "/position", OWNER, null).get("seq")).longValue());
        String range = "/v1/devices/" + device.id() + "/history?from=" + encode(recent.minusSeconds(10000).toString())
                + "&to=" + encode(Instant.now().toString()) + "&limit=1";
        List<Long> sequences = new ArrayList<>();
        String cursor = "";
        for (int page = 0; page < 4; page++) {
            Map<String, Object> result = call(200, "GET", range + "&cursor=" + encode(cursor), OWNER, null);
            for (Map<String, Object> row : maps(result.get("events"))) {
                sequences.add(((Number) row.get("seq")).longValue());
            }
            cursor = (String) result.get("next_cursor");
            if (cursor.isEmpty()) {
                break;
            }
        }
        assertEquals(List.of(2L, 1L, 3L), sequences);
        call(400, "GET", "/v1/devices/" + device.id() + "/history?from=bad", OWNER, null);
        Map<String, Object> invalid = position(device.id(), 5, recent);
        map(invalid.get("data")).put("latitude", 100.0);
        call(400, "POST", "/v1/telemetry", device.token(), batch(position(device.id(), 6, recent), invalid));
        assertEquals(0, database.getCollection("events").countDocuments(new Document("seq", 6L)));
        Map<String, Object> replay = position(device.id(), 4, recent);
        List<Callable<Integer>> attempts = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            attempts.add(() -> request("POST", "/v1/telemetry", device.token(), batch(replay)).statusCode());
        }
        assertTrue(concurrent(attempts).stream().allMatch(status -> status == 200));
        assertEquals(1, database.getCollection("events").countDocuments(new Document("_id", eventId(device.id(), 4))));
    }

    @Test
    void replayOfExistingGoEventUsesTheSameCanonicalHash() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        Instant recorded = Instant.parse("2026-12-03T12:34:56.123Z");
        Map<String, Object> event = position(device.id(), 1, recorded);
        map(event.get("data")).put("diagnostic", Map.of("html", "<>&\u2028", "small", 1e-7, "huge", 1e21, "voltage", 12.5));
        Document existing = new Document("_id", eventId(device.id(), 1))
                .append("hash", "c61858fd1ab30d310754e34e61ed6dca637e6f3945aa6bca61c50e5c01681537")
                .append("v", 1).append("device", device.id()).append("boot", BOOT).append("seq", 1L)
                .append("uptime_ms", 10000L).append("recorded_at", Date.from(recorded))
                .append("received_at", Date.from(Instant.now().minusSeconds(60)))
                .append("source", "gnss").append("type", "position").append("data", new Document(map(event.get("data"))));
        database.getCollection("events").insertOne(existing);
        call(200, "POST", "/v1/telemetry", device.token(), batch(event));
        assertEquals(1, database.getCollection("events").countDocuments(new Document("_id", eventId(device.id(), 1))));
        Map<String, Object> latest = call(200, "GET", "/v1/devices/" + device.id() + "/position", OWNER, null);
        assertEquals("<>&\u2028", map(map(latest.get("data")).get("diagnostic")).get("html"));
        assertEquals(recorded, Instant.parse((String) latest.get("recorded_at")));
        assertFalse(latest.containsKey("hash") || latest.containsKey("_id"));
    }

    @Test
    void batteryWithoutGpsIsDurableAndOwnerScoped() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        String path = "/v1/devices/" + device.id() + "/battery";
        call(404, "GET", path, OWNER, null);
        Map<String, Object> battery = position(device.id(), 900, Instant.now().minusSeconds(60));
        battery.put("type", "battery");
        battery.put("source", "device");
        battery.put("utc", null);
        battery.put("data", Map.of("battery_mv", 3850, "battery_percent", 60, "cycle_seconds", 300, "fix", false));
        call(200, "POST", "/v1/telemetry", device.token(), batch(battery));
        call(200, "POST", "/v1/telemetry", device.token(), batch(battery));
        call(401, "GET", path, "", null);
        call(401, "GET", path, device.token(), null);
        call(404, "GET", path, OTHER, null);
        Map<String, Object> data = map(call(200, "GET", path, OWNER, null).get("data"));
        assertEquals(60, ((Number) data.get("battery_percent")).intValue());
        assertEquals(3850, ((Number) data.get("battery_mv")).intValue());
    }

    @Test
    void queuedCommandsKeepProofOfExecutionAndRedactSecrets() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        String path = "/v1/devices/" + device.id() + "/commands";
        call(401, "GET", "/v1/device/commands/next", OWNER, null);
        call(409, "POST", path, OTHER, Map.of("text", "STATUS"));
        for (String text : List.of("GET BLEKEY", "SET RECORD_INTERVAL 300", "SET SEND_INTERVAL 900", "SET BT OFF RECORD_INTERVAL 300")) {
            call(400, "POST", path, OWNER, Map.of("text", text));
        }
        String obsoleteId = new ObjectId().toHexString();
        database.getCollection("devices").updateOne(new Document("_id", device.id()),
                new Document("$push", new Document("commands", new Document("id", obsoleteId)
                        .append("text", "SET RECORD_INTERVAL 15 PIN 87654321").append("state", "queued")
                        .append("created_at", new Date()))));
        call(204, "GET", "/v1/device/commands/next", device.token(), null);
        Map<String, Object> obsolete = maps(call(200, "GET", path, OWNER, null).get("commands")).getFirst();
        assertEquals("failed", obsolete.get("state"));
        assertFalse(((String) obsolete.get("text")).contains("87654321"));
        Map<String, Object> first = call(201, "POST", path, OWNER, Map.of("text", "GET SETTINGS"));
        assertEquals(first.get("id"), call(201, "POST", path, OWNER, Map.of("text", "GET SETTINGS")).get("id"));
        assertEquals(first.get("id"), call(200, "GET", "/v1/device/commands/next", device.token(), null).get("id"));
        assertEquals(first.get("id"), call(200, "GET", "/v1/device/commands/next", device.token(), null).get("id"));
        String result = "OK settings=1 rev=3 record=300 send=300 power=auto battery_percent=60";
        String firstAck = "/v1/device/commands/" + first.get("id") + "/result";
        call(204, "POST", firstAck, device.token(), Map.of("result", result));
        String text = "SET APN MyAPN APN_USER CaseUser APN_PASS SecretCase PIN 87654321";
        Map<String, Object> second = call(201, "POST", path, OWNER, Map.of("text", text));
        assertFalse(((String) second.get("text")).contains("SecretCase"));
        assertEquals(text, call(200, "GET", "/v1/device/commands/next", device.token(), null).get("text"));
        call(204, "POST", "/v1/device/commands/" + second.get("id") + "/result", device.token(), Map.of("result", result));
        call(204, "POST", firstAck, device.token(), Map.of("result", result));
        call(409, "POST", firstAck, device.token(), Map.of("result", "ERR DIFFERENT"));
        Map<String, Object> snapshot = map(call(200, "GET", path, OWNER, null).get("settings"));
        assertEquals(second.get("id"), snapshot.get("command_id"));
        assertEquals(result, snapshot.get("result"));
        Document stored = database.getCollection("devices").find(new Document("_id", device.id())).first();
        assertNotNull(stored);
        for (Document command : stored.getList("commands", Document.class)) {
            assertFalse(command.getString("text").contains("SecretCase") || command.getString("text").contains("87654321"));
        }
        call(404, "GET", path, OTHER, null);
    }

    private static Map<String, Object> fix(String device, long seq, Instant at, double latitude, double speed) {
        Map<String, Object> event = position(device, seq, at);
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) event.get("data");
        data.put("latitude", latitude);
        data.put("speed_kmh", speed);
        return event;
    }

    @Test
    void tCallKeepsRawFixesAndPaginatesAcrossNoiseAndDeparture() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        database.getCollection("devices").updateOne(new Document("_id", device.id()),
                new Document("$set", new Document("firmware.board_id", TCallHistory.BOARD)));
        Instant start = Instant.now().minusSeconds(3600);
        call(200, "POST", "/v1/telemetry", device.token(), batch(
                fix(device.id(), 1, start, 50, 0), fix(device.id(), 2, start.plusSeconds(60), 50, 0),
                fix(device.id(), 3, start.plusSeconds(120), 50, 0), fix(device.id(), 4, start.plusSeconds(180), 50, 0),
                fix(device.id(), 5, start.plusSeconds(190), 50.0012, 70), fix(device.id(), 6, start.plusSeconds(200), 50.0015, 58),
                fix(device.id(), 7, start.plusSeconds(210), 50.0001, 16), fix(device.id(), 8, start.plusSeconds(220), 50.0011, 0),
                fix(device.id(), 9, start.plusSeconds(230), 50.0012, 0), fix(device.id(), 10, start.plusSeconds(240), 50.0013, 0),
                fix(device.id(), 11, start.plusSeconds(250), 50, 0), fix(device.id(), 12, start.plusSeconds(2100), 50, 0)));
        String path = "/v1/devices/" + device.id() + "/history?from=" + encode(start.minusSeconds(1).toString())
                + "&to=" + encode(start.plusSeconds(3600).toString());
        List<Map<String, Object>> route = maps(call(200, "GET", path, OWNER, null).get("events"));
        assertEquals(List.of(1, 7, 8, 9, 10, 11, 12), route.stream().map(event -> event.get("seq")).toList());
        assertEquals(route.getFirst().get("event_id"), map(route.get(1).get("stop")).get("first"));
        assertEquals(0, map(route.get(1).get("data")).get("speed_kmh"));
        assertEquals(50.0, map(route.get(1).get("data")).get("latitude"));
        Map<String, Object> summary = call(200, "GET", path + "&limit=1&parking=1", OWNER, null);
        assertEquals(1, maps(summary.get("events")).size());
        Map<String, Object> spot = maps(summary.get("parking")).getFirst();
        assertEquals(210000, spot.get("total_ms"));
        assertEquals(route.get(1).get("event_id"), maps(spot.get("visits")).getFirst().get("event_id"));
        for (int limit : List.of(1, 2, 3)) {
            List<Map<String, Object>> paged = new ArrayList<>();
            String cursor = "";
            do {
                Map<String, Object> page = call(200, "GET", path + "&limit=" + limit + "&cursor=" + cursor, OWNER, null);
                assertFalse(page.containsKey("parking"));
                paged.addAll(maps(page.get("events")));
                assertTrue(paged.size() <= route.size());
                cursor = (String) page.get("next_cursor");
            } while (!cursor.isEmpty());
            assertEquals(route, paged);
        }
        List<Map<String, Object>> raw = maps(call(200, "GET", path + "&view=raw", OWNER, null).get("events"));
        assertEquals(12, raw.size());
        assertEquals(70.0, map(raw.get(4).get("data")).get("speed_kmh"));
    }

    @Test
    void aStopIsStoredAsItsFirstAndLatestPositionAcrossUploads() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        Instant start = Instant.now().minusSeconds(3600);
        double near = 50.0001;
        call(200, "POST", "/v1/telemetry", device.token(), batch(fix(device.id(), 1, start, 49.99, 40),
                fix(device.id(), 2, start.plusSeconds(60), 50.0, 0), fix(device.id(), 3, start.plusSeconds(120), near, 0.5)));
        Map<String, Object> second = fix(device.id(), 4, start.plusSeconds(180), 50.0, 0);
        call(200, "POST", "/v1/telemetry", device.token(), batch(second, fix(device.id(), 5, start.plusSeconds(240), near, 1)));
        call(200, "POST", "/v1/telemetry", device.token(), batch(second));
        String path = "/v1/devices/" + device.id() + "/history?from=" + encode(start.minusSeconds(1).toString())
                + "&to=" + encode(start.plusSeconds(3600).toString());
        assertEquals(List.of(1, 2, 5), maps(call(200, "GET", path, OWNER, null).get("events")).stream()
                .map(event -> ((Number) event.get("seq")).intValue()).toList());
        assertEquals(2, database.getCollection("events").countDocuments(new Document("device", device.id())
                .append("type", StopCompaction.COMPACTED).append("data", new Document("$exists", false))));
        call(200, "POST", "/v1/telemetry", device.token(), batch(fix(device.id(), 6, start.plusSeconds(300), 50.01, 0),
                fix(device.id(), 7, start.plusSeconds(360), 50.01, 0), fix(device.id(), 8, start.plusSeconds(420), 50.01, 0)));
        assertEquals(List.of(1, 2, 5, 6, 8), maps(call(200, "GET", path, OWNER, null).get("events")).stream()
                .map(event -> ((Number) event.get("seq")).intValue()).toList());
        assertEquals(8, ((Number) call(200, "GET", "/v1/devices/" + device.id() + "/position", OWNER, null).get("seq")).intValue());
    }

    @Test
    void onlyOriginalDebugPresetIsUpgradedInPlace() throws Exception {
        List<Map<String, Object>> profiles = maps(call(200, "GET", "/v1/profiles", OWNER, null).get("profiles"));
        Object id = profiles.get(1).get("id");
        database.getCollection("profiles").updateOne(new Document("_id", id),
                new Document("$set", new Document("name", "Debug").append("timing", TrackerTiming.legacyDebug())
                        .append("created_at", new Date(101)).append("updated_at", new Date(100))));
        call(201, "POST", "/v1/profiles", OWNER, Map.of("name", "Debug", "timing", TrackerTiming.legacyDebug()));
        List<Map<String, Object>> result = maps(call(200, "GET", "/v1/profiles", OWNER, null).get("profiles"));
        assertEquals(id, result.getFirst().get("id"));
        assertEquals("Live Tracking", result.getFirst().get("name"));
        assertEquals(TrackerTiming.liveTracking(), TrackerTiming.parse(result.getFirst().get("timing")));
        assertEquals("Debug", result.get(2).get("name"));
    }

    @Test
    void timingProfilesAreSeededOncePerAccountAndApplyAsOneSetCommand() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        List<Map<String, Object>> profiles = maps(call(200, "GET", "/v1/profiles", OWNER, null).get("profiles"));
        assertEquals(List.of("Work", "Live Tracking"), profiles.stream().map(profile -> profile.get("name")).toList());
        assertEquals(600, ((Number) map(profiles.getFirst().get("timing")).get("ext_send")).intValue());
        assertEquals(0, maps(call(200, "GET", "/v1/profiles", OTHER, null).get("profiles")).stream()
                .filter(profile -> profiles.getFirst().get("id").equals(profile.get("id"))).count());
        Map<String, Object> timing = new HashMap<>(map(profiles.get(1).get("timing")));
        timing.put("bat_record", 120);
        Map<String, Object> custom = call(201, "POST", "/v1/profiles", OWNER, Map.of("name", "Trip", "timing", timing));
        timing.put("ext_moving_record", 1);
        call(400, "POST", "/v1/profiles", OWNER, Map.of("name", "Broken", "timing", timing));
        timing.put("ext_moving_record", 5);
        timing.remove("low_battery");
        call(400, "PUT", "/v1/profiles/" + custom.get("id"), OWNER, Map.of("name", "Trip", "timing", timing));
        timing.put("low_battery", 40);
        call(404, "PUT", "/v1/profiles/" + custom.get("id"), OTHER, Map.of("name", "Trip", "timing", timing));
        assertEquals(40, ((Number) map(call(200, "PUT", "/v1/profiles/" + custom.get("id"), OWNER,
                Map.of("name", "Trip", "timing", timing)).get("timing")).get("low_battery")).intValue());
        call(404, "POST", "/v1/devices/" + device.id() + "/profile", OTHER, Map.of("profile_id", custom.get("id")));
        Map<String, Object> command = call(201, "POST", "/v1/devices/" + device.id() + "/profile", OWNER,
                Map.of("profile_id", custom.get("id")));
        assertEquals("SET EXT_RECORD 5 EXT_MOVING_RECORD 5 EXT_SEND 30 BAT_RECORD 120 BAT_SEND_EVERY 2 LOW_RECORD 300 "
                + "LOW_SEND_EVERY 1 LOW_BATTERY 40", command.get("text"));
        assertEquals(command.get("id"), call(200, "GET", "/v1/device/commands/next", device.token(), null).get("id"));
        Document stored = database.getCollection("devices").find(new Document("_id", device.id())).first();
        assertNotNull(stored);
        assertEquals("Trip", stored.get("profile", Document.class).getString("name"));
        call(204, "DELETE", "/v1/profiles/" + profiles.getFirst().get("id"), OWNER, null);
        call(404, "DELETE", "/v1/profiles/" + profiles.getFirst().get("id"), OWNER, null);
        assertEquals(List.of("Live Tracking", "Trip"), maps(call(200, "GET", "/v1/profiles", OWNER, null).get("profiles")).stream()
                .map(profile -> profile.get("name")).toList());
        call(201, "POST", "/v1/devices/" + device.id() + "/commands", OWNER, Map.of("text", "set ext_send 600 bat_send_every 4"));
        call(400, "POST", "/v1/devices/" + device.id() + "/commands", OWNER, Map.of("text", "SET EXT_SEND 29"));
        call(201, "POST", "/v1/devices/" + device.id() + "/commands", OWNER, Map.of("text", "GET TIMING"));
    }

    @Test
    void settingsSnapshotsJoinAcrossBatchesAndNeverRevertToOlderCommand() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        String path = "/v1/devices/" + device.id() + "/commands";
        Map<String, Object> command = call(201, "POST", path, OWNER, Map.of("text", "GET SETTINGS"));
        String previous = "OK settings=1 rev=4 record=300 send=300";
        database.getCollection("devices").updateOne(new Document("_id", device.id()),
                new Document("$set", new Document("settings", new Document("result", previous).append("received_at", new Date()))));
        String result = "OK settings=1 rev=5 record=30 send=120 bt=1 roaming=1 owner_set=1 pin_set=1 apn=internet pass_set=1";
        List<Map<String, Object>> parts = settingsEvents(device.id(), result, 5, 100);
        call(200, "POST", "/v1/telemetry", device.token(), batch(parts.getLast()));
        assertEquals(previous, map(call(200, "GET", path, OWNER, null).get("settings")).get("result"));
        call(200, "POST", "/v1/telemetry", device.token(), batch(parts.getLast()));
        call(200, "POST", "/v1/telemetry", device.token(), Map.of("events", parts.subList(0, parts.size() - 1)));
        assertEquals(result, map(call(200, "GET", path, OWNER, null).get("settings")).get("result"));
        call(204, "POST", "/v1/device/commands/" + command.get("id") + "/result", device.token(), Map.of("result", previous));
        assertEquals(result, map(call(200, "GET", path, OWNER, null).get("settings")).get("result"));
        call(200, "POST", "/v1/telemetry", device.token(), Map.of("events", settingsEvents(device.id(), previous, 4, 200)));
        assertEquals(result, map(call(200, "GET", path, OWNER, null).get("settings")).get("result"));
        List<Map<String, Object>> corrupt = settingsEvents(device.id(), "OK settings=1 rev=6 record=300", 6, 300);
        map(corrupt.getFirst().get("data")).put("chunk", "00");
        call(200, "POST", "/v1/telemetry", device.token(), Map.of("events", corrupt));
        assertEquals(result, map(call(200, "GET", path, OWNER, null).get("settings")).get("result"));
        assertEquals(parts.size() + 2, database.getCollection("events").countDocuments(new Document("device", device.id())));
    }

    private static List<Map<String, Object>> settingsEvents(String device, String result, long revision, long sequence) {
        byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
        int total = (bytes.length + 47) / 48;
        List<Map<String, Object>> events = new ArrayList<>();
        for (int part = 0; part < total; part++) {
            Map<String, Object> event = position(device, sequence + part, Instant.now().minusSeconds(1));
            event.put("type", "settings_part");
            event.put("source", "config");
            event.put("data", new HashMap<>(Map.of("snapshot", digest(result), "revision", revision, "part", part,
                    "total", total, "chunk", HexFormat.of().formatHex(bytes, part * 48, Math.min(bytes.length, (part + 1) * 48)))));
            events.add(event);
        }
        return events;
    }

    @Test
    void smsFragmentsRemainPrivateAndDecodeAfterCompleteDelivery() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        String pdu = "00000B912120550521F30008621220210000000C041F04400438043204350442";
        String messageId = digest(pdu);
        Map<String, Object> first = position(device.id(), 800, Instant.now().minusSeconds(60));
        first.put("type", "sms_part");
        first.put("source", "modem");
        first.put("utc", null);
        first.put("data", Map.of("message_id", messageId, "part", 0, "total", 2, "pdu", pdu.substring(0, 30)));
        call(200, "POST", "/v1/telemetry", device.token(), batch(first));
        String path = "/v1/devices/" + device.id() + "/sms";
        call(404, "GET", path, OTHER, null);
        assertEquals(false, maps(call(200, "GET", path, OWNER, null).get("messages")).getFirst().get("complete"));
        Map<String, Object> second = new HashMap<>(first);
        second.put("seq", 801);
        second.put("data", Map.of("message_id", messageId, "part", 1, "total", 2, "pdu", pdu.substring(30)));
        call(200, "POST", "/v1/telemetry", device.token(), batch(second));
        call(200, "POST", "/v1/telemetry", device.token(), batch(second));
        List<Map<String, Object>> messages = maps(call(200, "GET", path, OWNER, null).get("messages"));
        assertEquals(1, messages.size());
        assertEquals("Привет", messages.getFirst().get("text"));
        assertEquals("+12025550123", messages.getFirst().get("sender"));
        assertEquals(true, messages.getFirst().get("complete"));
    }

    @Test
    void deletionFencesConcurrentIngestionAndRevokesCredentials() throws Exception {
        Provisioned device = ownedDevice("000000000001");
        Map<String, Object> event = position(device.id(), 1, Instant.now().minusSeconds(60));
        call(200, "POST", "/v1/telemetry", device.token(), batch(event));
        call(201, "POST", "/v1/devices/" + device.id() + "/commands", OWNER, Map.of("text", "STATUS"));
        call(404, "DELETE", "/v1/devices/" + device.id(), OTHER, null);
        List<Callable<Integer>> attempts = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            attempts.add(() -> request("POST", "/v1/telemetry", device.token(), batch(event)).statusCode());
        }
        attempts.add(() -> request("DELETE", "/v1/devices/" + device.id(), OWNER, null).statusCode());
        List<Integer> statuses = concurrent(attempts);
        assertEquals(204, statuses.getLast());
        for (Integer status : statuses.subList(0, 8)) {
            assertTrue(status == 200 || status == 401, "ingestion raced deletion: " + status);
        }
        call(401, "POST", "/v1/telemetry", device.token(), batch(event));
        call(401, "GET", "/v1/device/commands/next", device.token(), null);
        assertEquals(0, database.getCollection("devices").countDocuments(new Document("_id", device.id())));
        assertEquals(0, database.getCollection("events").countDocuments(new Document("device", device.id())));
        assertEquals(0, database.getCollection("device_challenges").countDocuments(new Document("device", device.id())));
    }

    @Test
    void untrustedForwardedHeadersCannotBypassPersistentAuthenticationLimit() throws Exception {
        for (int i = 0; i < 30; i++) {
            assertEquals(400, forgedLogin(i).statusCode());
        }
        HttpResponse<String> limited = forgedLogin(31);
        assertEquals(429, limited.statusCode());
        assertTrue(limited.headers().firstValue("Retry-After").isPresent());
        assertTrue(limited.body().contains("rate_limited"));
    }

    private HttpResponse<String> forgedLogin(int client) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/v1/auth/login"))
                .header("Content-Type", "application/json")
                .header("X-Forwarded-For", "192.0.2." + client)
                .header("X-Tracker-Client-IP", "192.0.2." + client)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void legacySession(String token, String user, long version) {
        database.getCollection("sessions").insertOne(new Document("_id", digest(token))
                .append("user_id", user).append("auth_version", version).append("method", "password")
                .append("created_at", new Date()).append("expires_at", Date.from(Instant.now().plusSeconds(3600))));
    }

    private Provisioned provision(String id) {
        Provisioned result = new Provisioned(id, "dev_contract_" + id, "claim_contract_" + id);
        database.getCollection("devices").insertOne(new Document("_id", id).append("owner_id", "")
                .append("name", "").append("token_hash", digest(result.token()))
                .append("claim_hash", digest(result.claim())).append("created_at", new Date()));
        return result;
    }

    private Provisioned ownedDevice(String id) throws Exception {
        Provisioned result = provision(id);
        call(200, "POST", "/v1/devices/claim", OWNER, claimBody(result));
        return result;
    }

    private static Map<String, Object> claimBody(Provisioned device) {
        return Map.of("device_id", device.id(), "claim_code", device.claim(), "name", "Contract tracker");
    }

    private static Map<String, Object> position(String device, long seq, Instant instant) {
        Map<String, Object> event = new HashMap<>();
        event.put("v", 1);
        event.put("device", device);
        event.put("boot", BOOT);
        event.put("seq", seq);
        event.put("uptime_ms", seq * 10000);
        event.put("utc", instant.toString());
        event.put("source", "gnss");
        event.put("type", "position");
        event.put("data", new HashMap<>(Map.of("latitude", 50.0, "longitude", 20.0, "valid", true)));
        return event;
    }

    @SafeVarargs
    private static Map<String, Object> batch(Map<String, Object>... events) {
        return Map.of("events", List.of(events));
    }

    private HttpResponse<String> request(String method, String path, String token, Object body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json");
        if (!token.isEmpty()) {
            request.header("Authorization", "Bearer " + token);
        }
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> call(int status, String method, String path, String token, Object body) throws Exception {
        HttpResponse<String> response = request(method, path, token, body);
        assertEquals(status, response.statusCode(), () -> method + " " + path + ": " + response.body());
        if (status == 204) {
            assertEquals("", response.body());
            return Map.of();
        }
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        Map<String, Object> result = JSON.readValue(response.body(), new TypeReference<>() { });
        if (status >= 400) {
            assertTrue(result.get("error") instanceof String);
        }
        return result;
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String eventId(String device, long seq) {
        return device + ":" + BOOT + ":" + seq;
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    private static String proof(String token, String challenge) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(HexFormat.of().parseHex(digest(token)), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(("spurtrak-claim\n" + challenge).getBytes(StandardCharsets.UTF_8)));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> maps(Object value) {
        return (List<Map<String, Object>>) value;
    }

    private static List<Integer> concurrent(List<Callable<Integer>> attempts) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> attempt : attempts) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return attempt.call();
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get());
            }
            return statuses;
        }
    }

    private record Provisioned(String id, String token, String claim) { }
}
