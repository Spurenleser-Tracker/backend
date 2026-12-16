package pl.pasha.spurenleser.backend;

import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

/** Named tracker timing presets of one account, applied to a device as a single SET command. */
@RestController
public final class ProfileController {
    private static final int MAX_PROFILES = 32;
    private final Store store;
    private final AuthService auth;
    private final CommandController commands;

    public ProfileController(Store store, AuthService auth, CommandController commands) {
        this.store = store;
        this.auth = auth;
        this.commands = commands;
    }

    @GetMapping("/v1/profiles")
    public ResponseEntity<Object> list(HttpServletRequest request) {
        String user = auth.user(request);
        seed(user);
        List<Document> profiles = new ArrayList<>();
        for (Document profile : store.collection("profiles").find(new Document("owner_id", user))
                .sort(new Document("created_at", 1).append("_id", 1))) {
            profiles.add(publicProfile(upgradePreset(profile)));
        }
        return Api.response(200, new Document("profiles", profiles));
    }

    @PostMapping("/v1/profiles")
    public ResponseEntity<Object> create(HttpServletRequest request) {
        String user = auth.user(request);
        Map<String, Object> input = Api.body(request, 2048, "name", "timing");
        seed(user);
        if (store.collection("profiles").countDocuments(new Document("owner_id", user)) >= MAX_PROFILES) {
            throw Api.error(409, "too_many_profiles");
        }
        Date now = new Date();
        Document profile = new Document("_id", new ObjectId().toHexString()).append("owner_id", user)
                .append("name", name(input)).append("timing", TrackerTiming.parse(input.get("timing")))
                .append("created_at", now).append("updated_at", now);
        store.collection("profiles").insertOne(profile);
        return Api.response(201, publicProfile(profile));
    }

    @PutMapping("/v1/profiles/{profile}")
    public ResponseEntity<Object> update(HttpServletRequest request, @PathVariable String profile) {
        String user = auth.user(request);
        Map<String, Object> input = Api.body(request, 2048, "name", "timing");
        Document changes = new Document("name", name(input)).append("timing", TrackerTiming.parse(input.get("timing")))
                .append("updated_at", new Date());
        Document filter = new Document("_id", profile).append("owner_id", user);
        if (store.collection("profiles").updateOne(filter, new Document("$set", changes)).getMatchedCount() == 0) {
            throw Api.error(404, "profile_not_found");
        }
        return Api.response(200, publicProfile(store.collection("profiles").find(filter).first()));
    }

    @DeleteMapping("/v1/profiles/{profile}")
    public ResponseEntity<Object> delete(HttpServletRequest request, @PathVariable String profile) {
        String user = auth.user(request);
        if (store.collection("profiles").deleteOne(new Document("_id", profile).append("owner_id", user)).getDeletedCount() == 0) {
            throw Api.error(404, "profile_not_found");
        }
        return Api.response(204, null);
    }

    @PostMapping("/v1/devices/{device}/profile")
    public ResponseEntity<Object> apply(HttpServletRequest request, @PathVariable String device) {
        String user = auth.user(request);
        String id = Api.text(Api.body(request, 256, "profile_id"), "profile_id");
        Document profile = store.collection("profiles").find(new Document("_id", id).append("owner_id", user)).first();
        if (Objects.isNull(profile)) {
            throw Api.error(404, "profile_not_found");
        }
        profile = upgradePreset(profile);
        Document command = commands.queue(user, device, TrackerTiming.command(profile.get("timing", Document.class)));
        store.collection("devices").updateOne(new Document("_id", device).append("owner_id", user),
                new Document("$set", new Document("profile", new Document("id", id).append("name", profile.getString("name"))
                        .append("command_id", command.getString("id")).append("applied_at", new Date()))));
        return Api.response(201, command);
    }

    private Document upgradePreset(Document profile) {
        // Only the original second seed has a creation time one millisecond after its update time.
        if (!"Debug".equals(profile.getString("name")) || !TrackerTiming.legacyDebug().equals(profile.get("timing"))
                || profile.getDate("created_at").getTime() != profile.getDate("updated_at").getTime() + 1) {
            return profile;
        }
        Document changes = new Document("name", "Live Tracking").append("timing", TrackerTiming.liveTracking())
                .append("updated_at", new Date());
        Document filter = new Document("_id", profile.get("_id")).append("owner_id", profile.get("owner_id"));
        store.collection("profiles").updateOne(new Document(filter).append("updated_at", profile.get("updated_at")),
                new Document("$set", changes));
        Document current = store.collection("profiles").find(filter).first();
        if (Objects.isNull(current)) {
            throw Api.error(404, "profile_not_found");
        }
        return current;
    }

    private void seed(String user) {
        // Each account gets the two built-in profiles once; deleting them later is the owner's choice.
        Document claim = new Document("_id", user).append("profiles_seeded", new Document("$ne", true));
        if (store.collection("users").updateOne(claim, new Document("$set", new Document("profiles_seeded", true)))
                .getModifiedCount() == 0) {
            return;
        }
        Date now = new Date();
        store.collection("profiles").insertMany(List.of(
                new Document("_id", new ObjectId().toHexString()).append("owner_id", user).append("name", "Work")
                        .append("timing", TrackerTiming.work()).append("created_at", now).append("updated_at", now),
                new Document("_id", new ObjectId().toHexString()).append("owner_id", user).append("name", "Live Tracking")
                        .append("timing", TrackerTiming.liveTracking()).append("created_at", new Date(now.getTime() + 1))
                        .append("updated_at", now)));
    }

    private static String name(Map<String, Object> input) {
        String name = Api.text(input, "name").strip();
        if (name.isEmpty() || name.length() > 40) {
            throw Api.error(400, "invalid_profile");
        }
        return name;
    }

    private static Document publicProfile(Document profile) {
        return new Document("id", profile.getString("_id")).append("name", profile.getString("name"))
                .append("timing", profile.get("timing")).append("created_at", profile.get("created_at"))
                .append("updated_at", profile.get("updated_at"));
    }
}
