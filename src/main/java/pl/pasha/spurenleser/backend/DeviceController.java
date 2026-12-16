package pl.pasha.spurenleser.backend;

import com.mongodb.MongoWriteException;
import com.mongodb.client.ClientSession;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.bson.Document;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DeviceController {
    private final Store store;
    private final AuthService auth;
    private final TrackerEnrollment enrollment;
    private final SecureRandom random = new SecureRandom();

    public DeviceController(Store store, AuthService auth, TrackerEnrollment enrollment) {
        this.store = store;
        this.auth = auth;
        this.enrollment = enrollment;
    }

    @PostMapping("/v1/device/register")
    public ResponseEntity<Object> register(HttpServletRequest request) {
        auth.allow(request, "register-ip:" + auth.clientIp(request), 30);
        Map<String, Object> input = Api.body(request, 1024, "device_id", "claim_code");
        String id = Api.text(input, "device_id");
        String token = Api.bearer(request, "dev_");
        String claim = Api.text(input, "claim_code");
        if (!validDevice(id) || !token.matches("dev_[0-9a-f]{64}") || !claim.matches("claim_[0-9a-f]{32}")) {
            throw Api.error(400, "invalid_registration");
        }
        String tokenHash = Api.digest(token);
        Document device = store.collection("devices").find(new Document("_id", id)).first();
        if (Objects.isNull(device)) {
            if (Objects.nonNull(store.collection("retired_devices").find(new Document("_id", id)).first())) {
                throw Api.error(409, "registration_unavailable");
            }
            Document fresh = new Document("_id", id).append("owner_id", "").append("name", "")
                    .append("token_hash", tokenHash).append("claim_hash", Api.digest(claim))
                    .append("self_registered", true).append("created_at", new Date());
            try {
                store.collection("devices").insertOne(fresh);
                device = fresh;
            } catch (MongoWriteException exception) {
                if (exception.getError().getCode() != 11000) {
                    throw exception;
                }
                device = store.collection("devices").find(new Document("_id", id)).first();
            }
        }
        if (Objects.isNull(device) || Boolean.TRUE.equals(device.getBoolean("deleting"))
                || !tokenHash.equals(device.getString("token_hash"))) {
            throw Api.error(409, "registration_unavailable");
        }
        boolean claimed = !device.getString("owner_id").isEmpty();
        if (!claimed && !Api.digest(claim).equals(device.getString("claim_hash"))) {
            throw Api.error(409, "registration_unavailable");
        }
        return Api.response(200, Map.of("device_id", id, "claimed", claimed));
    }

    @GetMapping("/v1/devices/external/models")
    public ResponseEntity<Object> externalModels(HttpServletRequest request) {
        auth.user(request);
        List<Map<String, Object>> models = java.util.Arrays.stream(TrackerModel.values())
                .map(item -> item.describe(enrollment.available(item.protocol))).toList();
        return Api.response(200, Map.of("models", models));
    }

    @PostMapping("/v1/devices/external")
    public ResponseEntity<Object> external(HttpServletRequest request) {
        String user = auth.user(request);
        auth.allow(request, "external:" + user, 20);
        auth.allow(request, "external-ip:" + auth.clientIp(request), 60);
        Map<String, Object> input = Api.body(request, 1024, "model", "imei", "name");
        TrackerModel model = TrackerModel.resolve(Api.text(input, "model"));
        String imei = Api.text(input, "imei").trim();
        String name = Api.text(input, "name").trim();
        if (!imei.matches("[0-9]{15}") || !validName(name)) {
            throw Api.error(400, "invalid_external_device");
        }
        Document device = enrollment.add(user, model, imei, name);
        Map<String, Object> result = deviceWithPresence(device);
        enrollment.setup(device, result);
        return Api.response(200, result);
    }

    @GetMapping("/v1/devices")
    public ResponseEntity<Object> devices(HttpServletRequest request) {
        String user = auth.user(request);
        Document filter = AuthService.visibleDevices(user);
        String after = request.getParameter("after");
        if (Objects.nonNull(after) && !after.isEmpty()) {
            if (!validDevice(after)) {
                throw Api.error(400, "invalid_cursor");
            }
            filter.append("_id", new Document("$gt", after));
        }
        List<Document> rows = store.collection("devices").find(filter).sort(new Document("_id", 1))
                .limit(101).into(new ArrayList<>());
        String next = rows.size() > 100 ? rows.get(99).getString("_id") : "";
        List<Map<String, Object>> devices = rows.stream().limit(100).map(row -> {
            Map<String, Object> result = deviceWithPresence(row);
            if (!user.equals(row.getString("owner_id"))) {
                result.remove("sim_phone");
                result.put("access", "viewer");
            } else if (row.containsKey("model")) {
                enrollment.setup(row, result);
            }
            return result;
        }).toList();
        return Api.response(200, Map.of("devices", devices, "next_cursor", next));
    }

    @PostMapping("/v1/devices/claim")
    public ResponseEntity<Object> claim(HttpServletRequest request) {
        String user = auth.user(request);
        auth.allow(request, "claim:" + user, 20);
        Map<String, Object> input = Api.body(request, 4096, "device_id", "claim_code", "name");
        String id = Api.text(input, "device_id");
        String code = Api.text(input, "claim_code");
        String name = Api.text(input, "name").trim();
        if (!validDevice(id) || code.isEmpty() || AuthService.byteLength(code) > 128 || !validName(name)) {
            throw Api.error(400, "invalid_claim");
        }
        Document device = store.collection("devices").findOneAndUpdate(new Document("_id", id)
                        .append("owner_id", "").append("claim_hash", Api.digest(code)).append("deleting", new Document("$ne", true)),
                new Document("$set", new Document("owner_id", user).append("name", name))
                        .append("$unset", new Document("claim_hash", "")),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (Objects.isNull(device)) {
            throw Api.error(409, "claim_unavailable");
        }
        return Api.response(200, deviceWithPresence(device));
    }

    @PostMapping("/v1/devices/{device}/name")
    public ResponseEntity<Object> rename(HttpServletRequest request, @PathVariable String device) {
        String user = auth.user(request);
        String name = Api.text(Api.body(request, 4096, "name"), "name").trim();
        if (!validName(name)) {
            throw Api.error(400, "invalid_device_name");
        }
        Document updated = store.collection("devices").findOneAndUpdate(new Document("_id", device)
                        .append("owner_id", user).append("deleting", new Document("$ne", true)),
                new Document("$set", new Document("name", name)),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (Objects.isNull(updated)) {
            throw Api.error(404, "device_not_found");
        }
        AuthService.rememberViewers(request, updated);
        return Api.response(200, deviceWithPresence(updated));
    }

    @PostMapping("/v1/devices/challenge")
    public ResponseEntity<Object> challenge(HttpServletRequest request) {
        String user = auth.user(request);
        auth.allow(request, "ble-claim:" + user, 30);
        Map<String, Object> input = Api.body(request, 1024, "device_id");
        String id = Api.text(input, "device_id");
        if (!validDevice(id)) {
            throw Api.error(400, "invalid_device");
        }
        Document device = store.collection("devices").find(new Document("_id", id)
                .append("deleting", new Document("$ne", true))).first();
        if (Objects.isNull(device) || device.containsKey("protocol") || (!device.getString("owner_id").isEmpty() && !user.equals(device.getString("owner_id")))) {
            throw Api.error(409, "claim_unavailable");
        }
        byte[] entropy = new byte[32];
        random.nextBytes(entropy);
        String challenge = HexFormat.of().formatHex(entropy);
        try (ClientSession session = store.client.startSession()) {
            session.withTransaction(() -> {
                long count = store.collection("devices").updateOne(session, new Document("_id", id)
                                .append("owner_id", device.getString("owner_id")).append("deleting", new Document("$ne", true)),
                        new Document("$inc", new Document("write_revision", 1L))).getMatchedCount();
                if (count != 1) {
                    throw Api.error(409, "claim_unavailable");
                }
                store.collection("device_challenges").insertOne(session, new Document("_id", challenge)
                        .append("user", user).append("device", id).append("expires_at", Date.from(Instant.now().plusSeconds(300))));
                return null;
            });
        }
        return Api.response(200, Map.of("challenge", challenge));
    }

    @PostMapping("/v1/devices/claim-bluetooth")
    public ResponseEntity<Object> claimBluetooth(HttpServletRequest request) {
        String user = auth.user(request);
        auth.allow(request, "ble-proof:" + user, 30);
        Map<String, Object> input = Api.body(request, 4096, "device_id", "challenge", "proof", "name", "sim_phone");
        String id = Api.text(input, "device_id");
        String challenge = Api.text(input, "challenge");
        String proof = Api.text(input, "proof");
        String name = Api.text(input, "name").trim();
        String phone = Api.text(input, "sim_phone");
        if (!validDevice(id) || challenge.length() != 64 || proof.length() != 64 || !validName(name)
                || (!phone.isEmpty() && !phone.matches("\\+[1-9][0-9]{6,14}"))) {
            throw Api.error(400, "invalid_claim");
        }
        Document saved = store.collection("device_challenges").find(new Document("_id", challenge).append("user", user)
                .append("device", id).append("expires_at", new Document("$gt", new Date()))).first();
        if (Objects.isNull(saved)) {
            throw Api.error(409, "challenge_expired");
        }
        Document device = store.collection("devices").find(new Document("_id", id)
                .append("deleting", new Document("$ne", true))).first();
        if (Objects.isNull(device)) {
            throw Api.error(409, "claim_unavailable");
        }
        byte[] expected = deviceProof(device.getString("token_hash"), challenge).getBytes(StandardCharsets.US_ASCII);
        if (!MessageDigest.isEqual(expected, proof.getBytes(StandardCharsets.US_ASCII))) {
            throw Api.error(403, "invalid_device_proof");
        }
        if (user.equals(device.getString("owner_id"))) {
            return Api.response(200, deviceWithPresence(device));
        }
        device = store.collection("devices").findOneAndUpdate(new Document("_id", id).append("owner_id", "")
                        .append("deleting", new Document("$ne", true)),
                new Document("$set", new Document("owner_id", user).append("name", name).append("sim_phone", phone))
                        .append("$unset", new Document("claim_hash", "")),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (Objects.isNull(device)) {
            throw Api.error(409, "claim_unavailable");
        }
        return Api.response(200, deviceWithPresence(device));
    }

    static String deviceProof(String tokenHash, String challenge) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(HexFormat.of().parseHex(tokenHash), "HmacSHA256"));
            return HexFormat.of().formatHex(hmac.doFinal(("spurtrak-claim\n" + challenge).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HMAC unavailable", exception);
        }
    }

    static boolean validDevice(String id) {
        return id.matches("[0-9a-f]{12}");
    }

    private static boolean validName(String name) {
        return !name.isEmpty() && AuthService.byteLength(name) <= 100;
    }

    private Map<String, Object> deviceWithPresence(Document device) {
        String id = device.getString("_id");
        Date lastSeen = device.getDate("last_seen_at");
        if (Objects.isNull(lastSeen)) {
            Document latest = store.collection("events").find(new Document("device", id))
                    .sort(new Document("received_at", -1)).first();
            if (Objects.nonNull(latest)) {
                lastSeen = latest.getDate("received_at");
            }
        }
        Document policy = store.collection("events").find(new Document("device", id)
                        .append("type", new Document("$in", List.of("battery", "position"))))
                .sort(new Document("recorded_at", -1).append("received_at", -1)).first();
        Map<String, Object> result = publicDevice(device);
        result.putAll(DevicePresence.describe(lastSeen, Objects.isNull(policy) ? null : policy.get("data", Document.class), Instant.now()));
        return result;
    }

    static Map<String, Object> publicDevice(Document device) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", device.getString("_id"));
        result.put("name", device.getString("name"));
        result.put("created_at", device.getDate("created_at").toInstant().toString());
        if (device.containsKey("protocol")) {
            result.put("protocol", device.getString("protocol"));
            result.put("model", device.getString("model"));
        }
        String phone = device.getString("sim_phone");
        if (Objects.nonNull(phone) && !phone.isEmpty()) {
            result.put("sim_phone", phone);
        }
        return result;
    }
}
