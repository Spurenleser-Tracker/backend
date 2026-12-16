package pl.pasha.spurenleser.backend;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import org.bson.Document;

final class TCallHistory {
    static final String BOARD = "lilygo_t_call_a7670_v1_0";
    private static final long STOP_MS = 180_000;
    private static final int MAX_WINDOW = 256;

    private TCallHistory() {
    }

    static boolean applies(Document device) {
        return BOARD.equals(device.getEmbedded(List.of("firmware", "board_id"), String.class));
    }

    // Only the candidate window and unconfirmed departures need to stay in memory.
    static List<Document> page(Iterator<Document> source, int limit, String resume) {
        return page(source, limit, resume, null);
    }

    static List<Document> page(Iterator<Document> source, int limit, String resume, ParkingGroups parking) {
        List<Document> result = new ArrayList<>();
        java.util.function.Consumer<Document> emit = event -> {
            if (result.size() <= limit) {
                result.add(event);
            }
            if (Objects.nonNull(parking)) {
                parking.accept(event);
            }
        };
        Deque<Document> window = new ArrayDeque<>();
        while ((Objects.nonNull(parking) || result.size() <= limit) && (!window.isEmpty() || source.hasNext())) {
            if (window.isEmpty()) {
                window.add(source.next());
            }
            Document first = window.getFirst();
            while (window.size() < MAX_WINDOW && elapsed(first, window.getLast()) < STOP_MS && source.hasNext()) {
                window.add(source.next());
            }
            Document center = center(window);
            boolean skip = first.getString("_id").equals(resume);
            if (Objects.isNull(center)) {
                window.removeFirst();
                if (!skip) {
                    emit.accept(first);
                }
                continue;
            }

            Document last = window.getLast();
            window.clear();
            int far = 0;
            long farSince = 0;
            while (source.hasNext()) {
                Document fix = source.next();
                if (gap(window.isEmpty() ? last : window.getLast(), fix)) {
                    window.add(fix);
                    break;
                }
                double distance = distance(center, fix);
                if (distance <= 40) {
                    last = fix;
                    window.clear();
                    far = 0;
                } else {
                    window.add(fix);
                    if (distance > 100 && far == 0) {
                        farSince = fix.getDate("recorded_at").getTime();
                    }
                    far = distance > 100 ? far + 1 : 0;
                    long duration = elapsed(window.getFirst(), fix);
                    boolean outward = window.size() >= 4 && duration >= 24_000 && distance >= 85
                            && distance >= distance(center, window.getFirst()) + 30;
                    boolean distant = far >= 3 && fix.getDate("recorded_at").getTime() - farSince >= 6_000;
                    if (distant || outward || window.size() >= MAX_WINDOW || window.size() >= 3 && duration >= 150_000) {
                        break;
                    }
                }
            }
            if (!skip) {
                emit.accept(parked(first, center));
            }
            emit.accept(parked(last, center).append("stop", new Document(center).append("first", first.getString("_id"))));
        }
        return result;
    }

    private static Document center(Deque<Document> window) {
        if (elapsed(window.getFirst(), window.getLast()) < STOP_MS) {
            return null;
        }
        Document center = new Document("latitude", median(window, "latitude")).append("longitude", median(window, "longitude"));
        if (distance(center, window.getFirst()) > 30 || distance(center, window.getLast()) > 30) {
            return null;
        }
        int near = 0;
        int withinExitRadius = 0;
        int poorGeometry = 0;
        int far = 0;
        Document previous = window.getFirst();
        for (Document fix : window) {
            if (gap(previous, fix)) {
                return null;
            }
            previous = fix;
            double meters = distance(center, fix);
            if (meters <= 30) {
                near++;
            }
            if (meters <= 40) {
                withinExitRadius++;
            }
            if (fix.get("data", Document.class).get("hdop") instanceof Number hdop && hdop.doubleValue() >= 1.5) {
                poorGeometry++;
            }
            far = meters > 100 ? far + 1 : 0;
            if (far >= 3) {
                return null;
            }
        }
        // Widen only the interior of a well-sampled stop. Both ends must still be within 30 m.
        int inside = window.size() >= 10 && poorGeometry >= 5 ? withinExitRadius : near;
        return inside * 5 >= window.size() * 4 ? center : null;
    }

    private static boolean gap(Document from, Document to) {
        // Old compacted stops can have hours between their two surviving endpoints.
        return elapsed(from, to) > 900_000 && !from.getString("_id").equals(to.getEmbedded(List.of("stop", "first"), String.class));
    }

    private static double median(Deque<Document> window, String field) {
        double[] values = window.stream().mapToDouble(e -> e.get("data", Document.class).get(field, Number.class).doubleValue())
                .sorted().toArray();
        return values[values.length / 2];
    }

    private static double distance(Document center, Document fix) {
        return StopCompaction.distance(center, fix.get("data", Document.class));
    }

    private static long elapsed(Document from, Document to) {
        return to.getDate("recorded_at").getTime() - from.getDate("recorded_at").getTime();
    }

    private static Document parked(Document event, Document center) {
        Document copy = new Document(event);
        copy.remove("stop");
        Document data = new Document(event.get("data", Document.class));
        data.putAll(center);
        data.remove("course_deg");
        return copy.append("data", data.append("speed_kmh", 0).append("course", -1).append("tracking_mode", "stationary"));
    }
}
