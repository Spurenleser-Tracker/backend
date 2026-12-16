package pl.pasha.spurenleser.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class PlaceController {
    private final Store store;
    private final AuthService auth;
    private final String endpoint;
    private final Map<String, List<Document>> cache = new LinkedHashMap<>();
    private long nextLookup;

    public PlaceController(Store store, AuthService auth,
            @Value("${NOMINATIM_URL:https://nominatim.openstreetmap.org}") String endpoint) {
        this.store = store;
        this.auth = auth;
        this.endpoint = endpoint;
    }

    private static double coordinate(Object value, int bound) {
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue()) || Math.abs(n.doubleValue()) > bound) {
            throw Api.error(400, "invalid_place");
        }
        return n.doubleValue();
    }

    private static Document fields(HttpServletRequest request) {
        Map<String, Object> input = Api.body(request, 8192, "name", "address", "latitude", "longitude");
        String name = Api.text(input, "name").strip();
        String address = Api.text(input, "address").strip();
        if (name.isBlank() || name.length() > 120 || address.length() > 1000) {
            throw Api.error(400, "invalid_place");
        }
        return new Document("name", name).append("address", address)
                .append("latitude", coordinate(input.get("latitude"), 90))
                .append("longitude", coordinate(input.get("longitude"), 180));
    }

    @GetMapping("/v1/places")
    public ResponseEntity<Object> list(HttpServletRequest request) {
        List<Document> places = new ArrayList<>();
        for (Document row : store.collection("places").find(new Document("owner_id", auth.user(request)))
                .sort(new Document("_id", -1))) {
            row.remove("owner_id");
            row.put("id", row.remove("_id"));
            places.add(row);
        }
        return Api.response(200, Map.of("places", places));
    }

    @PostMapping("/v1/places")
    public ResponseEntity<Object> create(HttpServletRequest request) {
        String user = auth.user(request);
        Document place = fields(request);
        String id = new ObjectId().toHexString();
        store.collection("places").insertOne(new Document(place).append("_id", id).append("owner_id", user));
        return Api.response(201, place.append("id", id));
    }

    @PutMapping("/v1/places/{id}")
    public ResponseEntity<Object> update(HttpServletRequest request, @PathVariable String id) {
        Document filter = new Document("owner_id", auth.user(request)).append("_id", id);
        Document changes = fields(request);
        if (store.collection("places").updateOne(filter, new Document("$set", changes)).getMatchedCount() == 0) {
            throw Api.error(404, "place_not_found");
        }
        return Api.response(200, changes.append("id", id));
    }

    @DeleteMapping("/v1/places/{id}")
    public ResponseEntity<Object> delete(HttpServletRequest request, @PathVariable String id) {
        Document filter = new Document("owner_id", auth.user(request)).append("_id", id);
        if (store.collection("places").deleteOne(filter).getDeletedCount() == 0) {
            throw Api.error(404, "place_not_found");
        }
        return Api.response(204, null);
    }

    @PostMapping("/v1/places/search")
    public ResponseEntity<Object> search(HttpServletRequest request) {
        String user = auth.user(request);
        String query = Api.text(Api.body(request, 4096, "address"), "address").strip();
        if (query.isBlank() || query.length() > 1000) {
            throw Api.error(400, "invalid_place");
        }
        auth.allow(request, "geocode:" + user, 60);
        return Api.response(200, Map.of("results", lookup("/search?format=jsonv2&limit=5&q="
                + URLEncoder.encode(query, StandardCharsets.UTF_8), false)));
    }

    @PostMapping("/v1/places/reverse")
    public ResponseEntity<Object> reverse(HttpServletRequest request) {
        String user = auth.user(request);
        Map<String, Object> input = Api.body(request, 512, "latitude", "longitude");
        double lat = coordinate(input.get("latitude"), 90);
        double lon = coordinate(input.get("longitude"), 180);
        auth.allow(request, "geocode:" + user, 60);
        List<Document> found = lookup("/reverse?format=jsonv2&lat=" + lat + "&lon=" + lon, true);
        return Api.response(200, Map.of("address", found.isEmpty() ? "" : found.getFirst().getString("address")));
    }

    private synchronized List<Document> lookup(String query, boolean reverse) {
        String key = Api.digest(query);
        if (cache.containsKey(key)) {
            return cache.get(key);
        }
        URI uri = URI.create(endpoint + query);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8))
                .header("User-Agent", "Spurenleser/1.0 (+https://tracker.pmat.pp.ua)").build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            Thread.sleep(Math.max(0, nextLookup - System.currentTimeMillis()));
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw Api.error(503, "lookup_failed");
            }
            List<Document> results = new ArrayList<>();
            JsonNode root = new ObjectMapper().readTree(response.body());
            Iterable<JsonNode> rows = reverse ? List.of(root) : root;
            for (JsonNode item : rows) {
                String address = item.path("display_name").asText();
                if (!address.isBlank() && address.length() <= 1000) {
                    results.add(new Document("address", address)
                            .append("latitude", coordinate(item.path("lat").asDouble(Double.NaN), 90))
                            .append("longitude", coordinate(item.path("lon").asDouble(Double.NaN), 180)));
                }
            }
            if (cache.size() >= 256) {
                cache.remove(cache.keySet().iterator().next());
            }
            cache.put(key, results);
            return results;
        } catch (IOException exception) {
            throw Api.error(503, "lookup_failed");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw Api.error(503, "lookup_failed");
        } finally {
            nextLookup = System.currentTimeMillis() + 1000;
        }
    }
}
