package pl.pasha.spurenleser.backend;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class OperatorController {
    private final Document catalog;

    public OperatorController(@Value("${OPERATOR_CATALOG:classpath:operators.json}") Resource resource) throws IOException {
        try (java.io.InputStream input = resource.getInputStream()) {
            catalog = Document.parse(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        validate(catalog);
    }

    static void validate(Document catalog) {
        if (catalog.getString("version").isBlank()) {
            throw new IllegalArgumentException("Missing catalog version");
        }
        Set<String> ids = new HashSet<>();
        for (Document profile : catalog.getList("profiles", Document.class)) {
            if (!ids.add(profile.getString("id")) || !profile.getString("country").matches("[A-Z]{2}")
                    || profile.getString("name").isBlank() || !profile.getString("apn").matches("[!-~]{1,63}")) {
                throw new IllegalArgumentException("Invalid operator profile");
            }
            for (String field : List.of("username", "password")) {
                if (!profile.getString(field).matches("[!-~]{0,31}")) {
                    throw new IllegalArgumentException("Invalid operator credentials");
                }
            }
        }
    }

    @GetMapping("/v1/operators")
    public Document operators() {
        return catalog;
    }
}
