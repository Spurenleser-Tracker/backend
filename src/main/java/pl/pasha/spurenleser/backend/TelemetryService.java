package pl.pasha.spurenleser.backend;

import com.mongodb.MongoException;
import com.mongodb.client.ClientSession;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.WriteModel;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import org.bson.Document;

final class TelemetryService {
    private TelemetryService() { }

    static Document save(Store store, Document device, Collection<Document> events) {
        List<WriteModel<Document>> writes = new ArrayList<>();
        for (Document event : events) {
            writes.add(new UpdateOneModel<>(new Document("_id", event.get("_id")).append("hash", event.get("hash")),
                    new Document("$setOnInsert", event), new UpdateOptions().upsert(true)));
        }
        try (ClientSession session = store.client.startSession()) {
            return session.withTransaction(() -> {
                Document filter = new Document("_id", device.get("_id"))
                        .append("token_hash", device.get("token_hash")).append("deleting", new Document("$ne", true));
                Document update = new Document("$inc", new Document("write_revision", 1));
                Document current = device;
                if (device.containsKey("protocol")) {
                    filter.append("owner_id", device.getString("owner_id")).append("external_key", device.getString("external_key"));
                    update.append("$max", new Document("last_seen_at", new Date()));
                    current = store.collection("devices").findOneAndUpdate(session, filter, update);
                    if (Objects.isNull(current)) {
                        throw Api.error(401, "device_authentication_required");
                    }
                } else if (store.collection("devices").updateOne(session, filter, update).getMatchedCount() == 0) {
                    throw Api.error(401, "device_authentication_required");
                }
                store.collection("events").bulkWrite(session, writes);
                SettingsSnapshots.ingest(store, session, filter, events);
                if (!TCallHistory.applies(device)) {
                    StopCompaction.ingest(store, session, device.getString("_id"), events);
                }
                return current;
            });
        } catch (MongoException exception) {
            if (exception.getCode() == 11000 || exception instanceof com.mongodb.MongoBulkWriteException bulk
                    && bulk.getWriteErrors().stream().anyMatch(error -> error.getCode() == 11000)) {
                throw Api.error(409, "event_identity_conflict");
            }
            throw exception;
        }
    }
}
