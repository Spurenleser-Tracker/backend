package pl.pasha.spurenleser.backend;

import com.mongodb.client.ClientSession;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.bson.Document;

/**
 * Keeps a stop as two stored positions: its first and its latest. When a new latest position continues
 * the stop, the previous latest one becomes a "position_compacted" marker without data. The marker keeps
 * its event id, so a replayed upload of the same event is still recognised and not stored again.
 */
final class StopCompaction {
    static final String COMPACTED = "position_compacted";
    static final double RADIUS_M = 30.0;
    static final double STOPPED_KMH = 3.0;

    private StopCompaction() {
    }

    static void ingest(Store store, ClientSession session, String device, Collection<Document> batch) {
        List<Document> positions = batch.stream().filter(event -> "position".equals(event.getString("type")))
                .sorted(Comparator.comparing((Document event) -> event.getDate("recorded_at"))
                        .thenComparing(event -> event.getString("boot")).thenComparing(event -> event.getLong("seq")))
                .toList();
        Set<String> uploaded = new HashSet<>();
        positions.forEach(event -> uploaded.add(event.getString("_id")));
        for (Document event : positions) {
            compact(store, session, device, event, uploaded);
        }
    }

    private static Document after(Document event, boolean later) {
        String op = later ? "$gt" : "$lt";
        Date at = event.getDate("recorded_at");
        return new Document("$or", List.of(new Document("recorded_at", new Document(op, at)),
                new Document("recorded_at", at).append("boot", new Document(op, event.getString("boot"))),
                new Document("recorded_at", at).append("boot", event.getString("boot"))
                        .append("seq", new Document(op, event.getLong("seq")))));
    }

    private static void compact(Store store, ClientSession session, String device, Document event, Set<String> uploaded) {
        String id = event.getString("_id");
        Document positions = new Document("device", device).append("type", "position");
        Document current = store.collection("events").find(session, new Document(positions).append("_id", id)).first();
        if (Objects.isNull(current)) {
            return;
        }
        // Only the newest stored position extends a stop; late uploads of older fixes are stored as they are.
        for (Document later : store.collection("events").find(session, new Document(positions).append("$and", List.of(after(current, true))))
                .projection(new Document("_id", 1))) {
            if (!uploaded.contains(later.getString("_id"))) {
                return;
            }
        }
        Document previous = store.collection("events").find(session, new Document(positions).append("$and", List.of(after(current, false))))
                .sort(new Document("recorded_at", -1).append("boot", -1).append("seq", -1)).first();
        if (Objects.isNull(previous)) {
            return;
        }
        Document anchor = previous.get("stop", Document.class);
        if (Objects.isNull(anchor)) {
            Document data = previous.get("data", Document.class);
            anchor = new Document("first", previous.getString("_id")).append("latitude", data.get("latitude"))
                    .append("longitude", data.get("longitude"));
        }
        if (!stopped(previous) || !stopped(current) || distance(anchor, current.get("data", Document.class)) > RADIUS_M) {
            return;
        }
        store.collection("events").updateOne(session, new Document("_id", id), new Document("$set", new Document("stop", anchor)));
        if (!previous.getString("_id").equals(anchor.getString("first"))) {
            store.collection("events").updateOne(session, new Document("_id", previous.getString("_id")),
                    new Document("$set", new Document("type", COMPACTED)).append("$unset", new Document("data", "").append("stop", "")));
        }
    }

    static boolean stopped(Document event) {
        Object speed = event.get("data", Document.class).get("speed_kmh");
        return speed instanceof Number number && number.doubleValue() < STOPPED_KMH;
    }

    static double distance(Document from, Document to) {
        double lat1 = Math.toRadians(number(from.get("latitude")));
        double lat2 = Math.toRadians(number(to.get("latitude")));
        double dLat = lat2 - lat1;
        double dLon = Math.toRadians(number(to.get("longitude")) - number(from.get("longitude")));
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2) + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6371000.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private static double number(Object value) {
        return value instanceof Number number ? number.doubleValue() : Double.NaN;
    }
}
