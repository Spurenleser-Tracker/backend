package pl.pasha.spurenleser.backend;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.bson.Document;

final class ParkingGroups {
    private final Map<String, Instant> times = new HashMap<>();
    private final List<Spot> spots = new ArrayList<>();
    private Document pending;

    void accept(Document event) {
        Document stop = event.get("stop", Document.class);
        if (Objects.nonNull(pending) && (Objects.isNull(stop)
                || !stop.getString("first").equals(pending.get("stop", Document.class).getString("first")))) {
            flush();
        }
        times.put(event.getString("_id"), event.getDate("recorded_at").toInstant());
        pending = Objects.isNull(stop) ? null : event;
    }

    private void flush() {
        Document stop = pending.get("stop", Document.class);
        Instant start = times.get(stop.getString("first"));
        Instant end = pending.getDate("recorded_at").toInstant();
        Long duration = Objects.isNull(start) ? null : Duration.between(start, end).toMillis();
        if (Objects.nonNull(duration) && duration < 180_000) {
            return;
        }
        Document visit = new Document("event_id", pending.getString("_id"))
                .append("from", Objects.toString(start, null)).append("to", end.toString()).append("duration_ms", duration);
        // Keep the first anchor fixed to avoid chaining neighbouring car parks together.
        for (Spot spot : spots) {
            if (StopCompaction.distance(spot.anchor, stop) <= StopCompaction.RADIUS_M) {
                spot.add(visit, duration);
                return;
            }
        }
        Spot spot = new Spot(stop);
        spot.add(visit, duration);
        spots.add(spot);
    }

    List<Document> finish() {
        if (Objects.nonNull(pending)) {
            flush();
            pending = null;
        }
        times.clear();
        return spots.stream().map(Spot::summary).toList();
    }

    private static final class Spot {
        private final Document anchor;
        private final List<Document> visits = new ArrayList<>();
        private Long total = 0L;

        private Spot(Document anchor) {
            this.anchor = anchor;
        }

        private void add(Document visit, Long duration) {
            visits.add(visit);
            total = Objects.isNull(total) || Objects.isNull(duration) ? null : total + duration;
        }

        private Document summary() {
            return new Document("latitude", anchor.get("latitude")).append("longitude", anchor.get("longitude"))
                    .append("visit_count", visits.size()).append("total_ms", total).append("visits", visits);
        }
    }
}
