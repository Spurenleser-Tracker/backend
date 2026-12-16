package pl.pasha.spurenleser.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.util.Set;
import java.util.stream.Collectors;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

class OperatorControllerTest {
    @Test
    void catalogLoadsAndRejectsWhitespaceInCommands() throws Exception {
        Document catalog = new OperatorController(new ClassPathResource("operators.json")).operators();
        assertEquals(Set.of("AT", "BE", "BG", "HR", "CY", "CZ", "DK", "EE", "FI", "FR", "DE", "GR", "HU",
                "IE", "IT", "LV", "LT", "LU", "MT", "NL", "PL", "PT", "RO", "SK", "SI", "ES", "SE", "UA"),
                catalog.getList("profiles", Document.class).stream().map(p -> p.getString("country"))
                        .collect(Collectors.toSet()));
        for (Document entry : catalog.getList("profiles", Document.class)) {
            assertEquals(Set.of("en", "ru", "uk", "de"), entry.get("notes", Document.class).keySet());
            assertFalse(entry.get("notes", Document.class).getString("de").isBlank());
            assertEquals(entry.getString("note"), entry.get("notes", Document.class).getString("ru"));
        }
        Document profile = catalog.getList("profiles", Document.class).getFirst();
        assertEquals("virgin-internet", profile.getString("apn"));
        profile.put("apn", "internet SET ROAMING OFF");
        assertThrows(IllegalArgumentException.class, () -> OperatorController.validate(catalog));
    }
}
