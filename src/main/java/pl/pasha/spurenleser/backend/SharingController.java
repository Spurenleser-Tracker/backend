package pl.pasha.spurenleser.backend;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SharingController {
    private final Store store;
    private final AuthService auth;
    private final Realtime realtime;
    private final InvitationMail mail;

    public SharingController(Store store, AuthService auth, Realtime realtime, InvitationMail mail) {
        this.mail = mail;
        this.store = store;
        this.auth = auth;
        this.realtime = realtime;
    }

    private static Document owned(String device, String owner) {
        return new Document("_id", device).append("owner_id", owner).append("deleting", new Document("$ne", true));
    }

    private static Document describe(Document share) {
        Document result = new Document("id", share.getString("id")).append("email", share.getString("email"));
        if (share.containsKey("user")) {
            return result.append("status", "active");
        }
        Date expiry = share.getDate("expires");
        return result.append("status", expiry.after(new Date()) ? "pending" : "expired")
                .append("expires_at", expiry.toInstant().toString());
    }

    @GetMapping("/v1/devices/{device}/shares")
    public ResponseEntity<Object> list(HttpServletRequest request, @PathVariable String device) {
        Document row = auth.owned(request, device);
        return Api.response(200, Map.of("smtp", mail.available(), "shares", row.getList("shares", Document.class, List.of())
                .stream().map(SharingController::describe).toList()));
    }

    @PostMapping("/v1/devices/{device}/shares")
    public ResponseEntity<Object> invite(HttpServletRequest request, @PathVariable String device) {
        Document owner = auth.authenticate(request);
        String user = owner.getString("_id");
        auth.allow(request, "invite:" + user, 20);
        auth.owned(request, device);
        Map<String, Object> input = Api.body(request, 1024, "email", "send", "language");
        boolean send = Boolean.TRUE.equals(input.get("send"));
        String email = AuthService.normalizeEmail(Api.text(input, "email"));
        if (send && !mail.available()) {
            throw Api.error(503, "mail_failed");
        }
        if (!AuthService.validEmail(email) || email.equals(owner.getString("email"))) {
            throw Api.error(400, "invalid_recipient");
        }
        if (send) {
            auth.allow(request, "invite-ip:" + auth.clientIp(request), 20);
            auth.allow(request, "invite-to:" + Api.digest(email), 5);
        }
        String token = Api.secret("invite_");
        Document share = new Document("id", new ObjectId().toHexString()).append("email", email)
                .append("hash", Api.digest(token)).append("expires", Date.from(Instant.now().plus(7, ChronoUnit.DAYS)));
        Document filter = owned(device, user).append("shares.email", new Document("$ne", email))
                .append("shares.99", new Document("$exists", false));
        if (store.collection("devices").updateOne(filter, new Document("$push", new Document("shares", share)))
                .getMatchedCount() == 0) {
            throw Api.error(409, "share_conflict");
        }
        if (send) {
            try {
                mail.send(email, token, Objects.toString(input.get("language"), "en"));
            } catch (org.springframework.mail.MailException exception) {
                store.collection("devices").updateOne(owned(device, user),
                        new Document("$pull", new Document("shares", new Document("hash", share.get("hash")))));
                throw Api.error(502, "mail_failed");
            }
            return Api.response(201, describe(share));
        }
        return Api.response(201, describe(share).append("token", token));
    }

    @PostMapping("/v1/invitations/accept")
    public ResponseEntity<Object> accept(HttpServletRequest request) {
        Document account = auth.authenticate(request);
        String user = account.getString("_id");
        auth.allow(request, "accept:" + user, 30);
        String token = Api.text(Api.body(request, 1024, "token"), "token");
        Document pending = new Document("hash", Api.digest(token)).append("email", account.getString("email"))
                .append("expires", new Document("$gt", new Date()));
        Document filter = new Document("shares", new Document("$elemMatch", pending))
                .append("deleting", new Document("$ne", true)).append("owner_id", new Document("$ne", user));
        Document row = store.collection("devices").findOneAndUpdate(filter,
                new Document("$set", new Document("shares.$.user", user))
                        .append("$unset", new Document("shares.$.hash", "").append("shares.$.expires", "")));
        if (Objects.isNull(row)) {
            throw Api.error(404, "invitation_unavailable");
        }
        realtime.changed(row.getString("owner_id"));
        realtime.changed(user);
        return Api.response(200, Map.of("device", row.getString("_id")));
    }

    @DeleteMapping("/v1/devices/{device}/shares/{id}")
    public ResponseEntity<Object> revoke(HttpServletRequest request, @PathVariable String device, @PathVariable String id) {
        Document row = store.collection("devices").findOneAndUpdate(owned(device, auth.user(request)).append("shares.id", id),
                new Document("$pull", new Document("shares", new Document("id", id))));
        if (Objects.isNull(row)) {
            throw Api.error(404, "share_not_found");
        }
        row.getList("shares", Document.class).stream().filter(s -> id.equals(s.getString("id")) && s.containsKey("user"))
                .forEach(s -> realtime.changed(s.getString("user")));
        return Api.response(204, null);
    }
}
