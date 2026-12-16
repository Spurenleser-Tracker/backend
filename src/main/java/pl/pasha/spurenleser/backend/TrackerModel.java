package pl.pasha.spurenleser.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class TrackerModel {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}]+)}");
    private static final Set<String> PLACEHOLDERS = Set.of("host", "port", "address_mode", "apn");
    private static final Map<String, TrackerModel> MODELS = load();

    private record Catalog(Map<String, Profile> profiles, List<ModelEntry> models) { }
    private record Profile(String protocol, String querySms, List<Step> steps, List<Step> ipv4Steps) { }
    private record ModelEntry(String model, String brand, String profile, String manualUrl, String hint) { }
    private record Step(String kind, String command) { }

    final String brand;
    final String model;
    final TrackerProtocol protocol;
    final String manual;
    private final Profile profile;
    private final String hint;

    private TrackerModel(ModelEntry entry, Profile profile) {
        this.hint = Objects.requireNonNullElse(entry.hint(), "");
        this.brand = entry.brand();
        this.model = entry.model();
        this.manual = entry.manualUrl();
        this.profile = profile;
        this.protocol = TrackerProtocol.valueOf(profile.protocol().toUpperCase(Locale.ROOT));
    }

    static TrackerModel[] values() {
        return MODELS.values().toArray(TrackerModel[]::new);
    }

    static TrackerModel resolve(String model) {
        TrackerModel found = MODELS.get(model);
        if (Objects.isNull(found)) {
            throw Api.error(400, "invalid_external_device");
        }
        return found;
    }

    Map<String, Object> describe(boolean available) {
        return Map.of("model", model, "brand", brand, "protocol", protocol.id(), "manual_url", manual,
                "available", available, "setup_hint", hint, "query_sms", profile.querySms());
    }

    List<String> commands(String host, int port) {
        return steps(host, port).stream().filter(step -> !step.get("kind").equals("APN"))
                .map(step -> step.get("command")).toList();
    }

    List<Map<String, String>> steps(String host, int port) {
        if (!host.matches("[A-Za-z0-9][A-Za-z0-9.-]{0,53}[A-Za-z0-9]") || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid tracker destination");
        }
        boolean ipv4 = host.matches("[0-9]+(\\.[0-9]+){3}");
        List<Step> selected = ipv4 && Objects.nonNull(profile.ipv4Steps()) ? profile.ipv4Steps() : profile.steps();
        List<Map<String, String>> result = new ArrayList<>();
        for (Step step : selected) {
            String command = step.command().replace("{host}", host).replace("{port}", Integer.toString(port))
                    .replace("{address_mode}", ipv4 ? "0" : "1");
            result.add(Map.of("kind", step.kind(), "command", command));
        }
        return List.copyOf(result);
    }

    void setup(Map<String, Object> result, String host, int port) {
        result.put("setup_hint", hint);
        result.put("manual_url", manual);
        result.put("tcp_host", host);
        result.put("tcp_port", port);
        result.put("setup_sms", commands(host, port));
        result.put("setup_steps", steps(host, port));
    }

    private static Map<String, TrackerModel> load() {
        try (InputStream input = TrackerModel.class.getResourceAsStream("/tracker-setup.json")) {
            if (Objects.isNull(input)) {
                throw new IllegalStateException("Missing tracker setup catalog");
            }
            Catalog catalog = new ObjectMapper().readValue(input, Catalog.class);
            Map<String, TrackerModel> result = new LinkedHashMap<>();
            for (Profile profile : catalog.profiles().values()) {
                validateProfile(profile);
            }
            for (ModelEntry entry : catalog.models()) {
                Profile profile = catalog.profiles().get(entry.profile());
                URI manual = URI.create(entry.manualUrl());
                if (!entry.model().matches("[A-Za-z0-9][A-Za-z0-9_-]{0,31}") || entry.brand().isBlank()
                        || !Objects.equals(manual.getScheme(), "https") || Objects.isNull(manual.getHost())
                        || Objects.isNull(profile) || result.putIfAbsent(entry.model(), new TrackerModel(entry, profile)) != null) {
                    throw new IllegalArgumentException("Invalid tracker model");
                }
            }
            if (result.isEmpty()) {
                throw new IllegalArgumentException("Empty tracker model catalog");
            }
            return result;
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot read tracker setup catalog", exception);
        }
    }

    private static void validateProfile(Profile profile) {
        TrackerProtocol.valueOf(profile.protocol().toUpperCase(Locale.ROOT));
        validateCommand(profile.querySms(), false);
        validateSteps(profile.steps());
        if (Objects.nonNull(profile.ipv4Steps())) {
            validateSteps(profile.ipv4Steps());
        }
    }

    private static void validateSteps(List<Step> steps) {
        if (!steps.isEmpty() && (!steps.getFirst().kind().equals("READ") || !steps.getLast().kind().equals("VERIFY")
                || steps.stream().filter(step -> step.kind().equals("SERVER")).count() != 1)) {
            throw new IllegalArgumentException("Expected read, server update and verification");
        }
        for (Step step : steps) {
            if (!Set.of("READ", "SERVER", "VERIFY", "APN").contains(step.kind())) {
                throw new IllegalArgumentException("Invalid tracker step kind");
            }
            validateCommand(step.command(), step.kind().equals("APN"));
        }
    }

    private static void validateCommand(String command, boolean apnStep) {
        if (command.isBlank() || command.length() > 160 || !command.matches("[ -~]+")) {
            throw new IllegalArgumentException("Invalid tracker SMS command");
        }
        Matcher placeholders = PLACEHOLDER.matcher(command);
        while (placeholders.find()) {
            String name = placeholders.group(1);
            if (!PLACEHOLDERS.contains(name) || name.equals("apn") != apnStep) {
                throw new IllegalArgumentException("Invalid tracker SMS placeholder");
            }
        }
        String remainder = PLACEHOLDER.matcher(command).replaceAll("");
        if (remainder.contains("{") || remainder.contains("}")) {
            throw new IllegalArgumentException("Invalid tracker SMS placeholder");
        }
    }
}
