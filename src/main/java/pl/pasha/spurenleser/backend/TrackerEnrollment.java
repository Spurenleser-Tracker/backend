package pl.pasha.spurenleser.backend;

import com.mongodb.MongoWriteException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import org.bson.Document;
import org.springframework.stereotype.Component;

@Component
final class TrackerEnrollment {
    private final Store store;
    private final TrackerServer server;
    private final SecureRandom random = new SecureRandom();

    TrackerEnrollment(Store store, TrackerServer server) {
        this.store = store;
        this.server = server;
    }

    boolean available(TrackerProtocol protocol) {
        return !server.host().isBlank() && !server.ports(protocol).isEmpty();
    }

    void setup(Document device, java.util.Map<String, Object> output) {
        TrackerModel model = TrackerModel.resolve(device.getString("model"));
        int port = device.getInteger("tcp_port");
        if (server.ports(model.protocol).contains(port)) {
            model.setup(output, server.host(), port);
        }
    }

    Document add(String user, TrackerModel model, String imei, String name) {
        if (!available(model.protocol)) {
            throw Api.error(409, "protocol_unavailable");
        }
        Document route = reserve(user, model.protocol, imei);
        if (!server.ports(model.protocol).contains(route.getInteger("port"))) {
            throw Api.error(409, "protocol_unavailable");
        }
        Document device = new Document("_id", Api.digest(Api.secret("")).substring(0, 12))
                .append("owner_id", user).append("name", name).append("model", model.model)
                .append("protocol", model.protocol.id()).append("tcp_port", route.getInteger("port"))
                .append("external_key", route.getString("_id")).append("token_hash", Api.digest(Api.secret("")))
                .append("created_at", new Date());
        try {
            store.collection("devices").insertOne(device);
            return device;
        } catch (MongoWriteException exception) {
            if (exception.getError().getCode() != 11000) {
                throw exception;
            }
            Document existing = store.collection("devices").find(new Document("owner_id", user)
                    .append("external_key", route.getString("_id")).append("model", model.model)
                    .append("deleting", new Document("$ne", true))).first();
            if (Objects.nonNull(existing)) {
                return existing;
            }
            throw Api.error(409, "external_unavailable");
        }
    }

    // Never reassign a prior destination for this IMEI. Deleted trackers may keep transmitting.
    private Document reserve(String user, TrackerProtocol protocol, String imei) {
        String binding = Api.digest(user + ":" + protocol.id() + ":" + imei);
        Document lookup = new Document("binding", binding);
        Document prior = store.collection("tracker_routes").find(lookup).first();
        if (Objects.nonNull(prior)) {
            return prior;
        }
        List<Integer> ports = new ArrayList<>(server.ports(protocol));
        Collections.shuffle(ports, random);
        for (int port : ports) {
            Document route = new Document("_id", protocol.key(imei, port)).append("binding", binding).append("port", port);
            try {
                store.collection("tracker_routes").insertOne(route);
                return route;
            } catch (MongoWriteException exception) {
                if (exception.getError().getCode() != 11000) {
                    throw exception;
                }
                Document concurrent = store.collection("tracker_routes").find(lookup).first();
                if (Objects.nonNull(concurrent)) {
                    return concurrent;
                }
            }
        }
        throw Api.error(409, "external_unavailable");
    }
}
