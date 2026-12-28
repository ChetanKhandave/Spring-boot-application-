package com.chetan.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Starts real JVMs and verifies discovery, public gateway routes and round-robin selection.
 * Run from the repository root using {@code mvn clean verify}. No Python is required.
 * Application logs remain in integration-tests/target/smoke-logs for diagnosis.
 */
class ArchitectureASmokeIT {
    private final Path root = Path.of(System.getProperty("architecture.root"));
    private final Path logDirectory = root.resolve("integration-tests/target/smoke-logs");
    private final List<Process> processes = new ArrayList<>();
    private final Map<Process, String> applicationDetails = new HashMap<>();
    private final Duration startupTimeout = SmokeTestSettings.startupTimeout();
    private final Duration checkTimeout = SmokeTestSettings.checkTimeout();
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NORMAL).build();
    private final ObjectMapper mapper = new ObjectMapper();

    /** Verifies all three routes and equal selection across three stable student instances. */
    @Test
    void discoversServicesAndBalancesRequests() throws Exception {
        // Check all ports before starting anything; never terminate existing user processes.
        requireFreePorts(8762, 8761, 8080, 8081, 8082, 8083, 8091, 8101, 8180, 8181, 8191, 8201);
        try {
            startAndAwait("config-server", 8762, "native");
            // Verify service/profile resolution before any clients are launched.
            for (String service : List.of("eureka-server", "api-gateway", "student-service",
                    "employee-service", "college-service")) {
                for (String profile : List.of("dev", "prod")) {
                    JsonNode config = get(8762, "/" + service + "/" + profile);
                    assertEquals(service, config.path("name").asText());
                    boolean found = false;
                    for (JsonNode source : config.path("propertySources")) {
                        if (profile.equals(source.path("source").path("app.configuration.profile").asText())) {
                            found = true;
                        }
                    }
                    assertEquals(true, found, "Missing profile configuration for " + service + "/" + profile);
                }
            }
            startAndAwait("eureka-server", 8761);
            for (int port : new int[]{8081, 8082, 8083}) {
                startAndAwait("student-service", port);
            }
            startAndAwait("employee-service", 8091);
            startAndAwait("college-service", 8101);
            startAndAwait("api-gateway", 8080);

            // Discovery is eventually consistent; readiness is polled rather than assumed.
            await(() -> businessRecord(get(8080, "/students/101"), "Student 101"),
                    "student route discovery");
            // Prime each instance's HTTP meter before taking delta measurements.
            for (int port : new int[]{8081, 8082, 8083}) {
                await(() -> businessRecord(get(port, "/students/101"), "Student 101"), "student readiness " + port);
                await(() -> studentRequestCount(port) > 0, "student request meter " + port);
            }
            await(() -> sampleStudents().equals(Map.of("8081", 4, "8082", 4, "8083", 4)),
                    "all three student instances in the gateway cache");
            Map<String, Integer> counts = sampleStudents();
            assertEquals(Map.of("8081", 4, "8082", 4, "8083", 4), counts,
                    "Twelve sequential requests should be evenly distributed");
            await(() -> businessRecord(get(8080, "/employees/101"), "Employee 101"),
                    "employee route discovery");
            await(() -> businessRecord(get(8080, "/colleges/101"), "College 101"),
                    "college route discovery");
            for (int port : new int[]{8762, 8761, 8080, 8081, 8082, 8083, 8091, 8101}) {
                JsonNode metrics = get(port, "/actuator/metrics");
                org.junit.jupiter.api.Assertions.assertTrue(metrics.path("names").toString().contains("jvm.memory.used"));
                JsonNode memory = get(port, "/actuator/metrics/jvm.memory.used");
                org.junit.jupiter.api.Assertions.assertFalse(memory.path("measurements").isEmpty());
                org.junit.jupiter.api.Assertions.assertFalse(get(port, "/actuator").path("_links").has("prometheus"),
                        "Prometheus must not be published by Actuator");
            }
            System.out.println("PASS: built-in Actuator metrics on all JVMs without external backends");
            for (String route : List.of("students", "employees", "colleges")) {
                verifyError(8080, "/" + route + "/0", 400);
                verifyError(8080, "/" + route + "/abc", 400);
                verifyError(8080, "/" + route + "/999", 404);
            }
            verifyError(8080, "/route-does-not-exist", 404);
            verifyError(8081, "/route-does-not-exist", 404);
            verifyTracing();
            verifyOpenApi();
            System.out.println("PASS: centralized configuration, real Eureka discovery, three gateway routes, round-robin distribution: " + counts);
        } finally {
            stopApplications();
            System.out.println("Application logs: " + logDirectory);
        }
    }

    /** Verifies real W3C propagation and correlation in structured console and file logs. */
    private void verifyTracing() throws Exception {
        for (String route : List.of("students", "employees", "colleges")) {
            String traceId = java.util.UUID.randomUUID().toString().replace("-", "");
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:8080/" + route + "/101"))
                    .header("traceparent", "00-" + traceId + "-0123456789abcdef-01")
                    .timeout(Duration.ofSeconds(15)).GET().build();
            assertEquals(200, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            await(() -> traceLogs(logDirectory, traceId).stream().anyMatch(n ->
                    "Processing gateway request".equals(n.path("message").asText()))
                    && traceLogs(logDirectory, traceId).stream().anyMatch(n -> n.path("message").asText()
                    .equals("Processing " + route.substring(0, route.length() - 1) + " lookup")), "traced " + route);
            List<JsonNode> logs = traceLogs(logDirectory, traceId);
            JsonNode gateway = logs.stream().filter(n -> n.path("message").asText().equals("Processing gateway request"))
                    .findFirst().orElseThrow();
            JsonNode service = logs.stream().filter(n -> n.path("message").asText().endsWith(" lookup"))
                    .findFirst().orElseThrow();
            org.junit.jupiter.api.Assertions.assertNotEquals(gateway.path("spanId").asText(), service.path("spanId").asText());
            for (JsonNode log : List.of(gateway, service)) {
                org.junit.jupiter.api.Assertions.assertTrue(log.path("spanId").asText().matches("[0-9a-f]{16}"));
                org.junit.jupiter.api.Assertions.assertNotEquals("0123456789abcdef", log.path("spanId").asText());
            }
            await(() -> traceLogs(root.resolve("logs"), traceId).stream()
                    .anyMatch(n -> n.path("message").asText().endsWith(" lookup")), "JSON file correlation");
        }
        // No incoming context: the gateway generates a fresh trace for each independent request.
        java.util.Set<String> generated = new java.util.HashSet<>();
        for (int i = 0; i < 2; i++) {
            Path gatewayLog = logDirectory.resolve("api-gateway-8080.log");
            long before = Files.readAllLines(gatewayLog).size();
            get(8080, "/employees/101");
            java.util.concurrent.atomic.AtomicReference<String> id = new java.util.concurrent.atomic.AtomicReference<>();
            await(() -> {
                for (String line : Files.readAllLines(gatewayLog).stream().skip(before).toList()) {
                    if (!line.startsWith("{")) continue;
                    JsonNode log = mapper.readTree(line);
                    if ("Processing gateway request".equals(log.path("message").asText())) {
                        id.set(log.path("traceId").asText());
                        return id.get().matches("[0-9a-f]{32}");
                    }
                }
                return false;
            }, "generated gateway trace");
            org.junit.jupiter.api.Assertions.assertTrue(generated.add(id.get()), "Independent requests need distinct traces");
            await(() -> traceLogs(logDirectory, id.get()).stream().anyMatch(n ->
                    "Processing employee lookup".equals(n.path("message").asText())), "generated trace propagation");
        }
        System.out.println("PASS: generated trace IDs, W3C propagation, distinct spans and JSON log correlation");
    }

    private List<JsonNode> traceLogs(Path directory, String traceId) throws IOException {
        List<JsonNode> matches = new ArrayList<>();
        try (var files = Files.list(directory)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".log")).toList()) {
                for (String line : Files.readAllLines(file)) {
                    if (line.startsWith("{") && line.contains(traceId)) {
                        JsonNode log = mapper.readTree(line);
                        if (traceId.equals(log.path("traceId").asText())) matches.add(log);
                    }
                }
            }
        }
        return matches;
    }

    private void startAndAwait(String module, int port) throws Exception {
        startAndAwait(module, port, "dev");
    }

    /** Bounds each startup independently; no next JVM starts until this one accepts traffic. */
    private void startAndAwait(String module, int port, String profile) throws Exception {
        Path log = logDirectory.resolve(module + "-" + port + ".log");
        System.out.println("Starting " + module + " port=" + port + " profile=" + profile
                + " timeout=" + startupTimeout.toSeconds() + "s log=" + log);
        try {
            start(module, port, profile);
        } catch (IOException failure) {
            throw new IOException("Cannot launch " + module + " port=" + port
                    + " profile=" + profile + " log=" + log, failure);
        }
        await(() -> "UP".equals(get(port, "/actuator/health/readiness").path("status").asText()),
                module + " startup port=" + port + " profile=" + profile + " log=" + log, startupTimeout);
        System.out.println("READY: " + module + " port=" + port);
    }

    private void start(String module, int port, String profile) throws IOException {
        Path jar = root.resolve(module + "/target/" + module + ".jar");
        if (!Files.isRegularFile(jar)) {
            throw new IOException("Missing " + jar + "; run mvn clean verify from the repository root");
        }
        Files.createDirectories(logDirectory);
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executable);
        Process process = new ProcessBuilder(java.toString(), "-Xmx256m", "-jar", jar.toString(),
                "--spring.datasource.url=jdbc:h2:mem:smoke;DB_CLOSE_DELAY=-1", "--app.demo-data.enabled=true",
                "--server.port=" + port, "--spring.profiles.active=" + (module.equals("config-server") ? "native" : profile))
                .directory(root.toFile())
                .redirectErrorStream(true)
                .redirectOutput(logDirectory.resolve(module + "-" + port + ".log").toFile())
                .start();
        processes.add(process);
        applicationDetails.put(process, module + " port=" + port + " profile=" + profile
                + " pid=" + process.pid() + " log=" + logDirectory.resolve(module + "-" + port + ".log"));
    }

    private JsonNode get(int port, String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(15)).GET().build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("GET " + request.uri() + " returned HTTP " + response.statusCode());
        }
        return mapper.readTree(response.body());
    }

    /** Checks API contracts/UI assets, Gateway aggregation and production documentation shutdown. */
    private void verifyOpenApi() throws Exception {
        String[][] services = {{"student-service", "students", "8081", "8181"},
                {"employee-service", "employees", "8091", "8191"},
                {"college-service", "colleges", "8101", "8201"}};
        for (String[] service : services) {
            int port = Integer.parseInt(service[2]);
            String path = "/" + service[1] + "/{id}";
            JsonNode direct = get(port, "/v3/api-docs");
            assertEquals("3.1.0", direct.path("openapi").asText());
            org.junit.jupiter.api.Assertions.assertTrue(direct.path("paths").has(path));
            JsonNode operation = direct.path("paths").path(path).path("get");
            org.junit.jupiter.api.Assertions.assertTrue(operation.path("responses").has("200"));
            org.junit.jupiter.api.Assertions.assertTrue(operation.path("responses").has("400"));
            assertEquals("/", direct.path("servers").path(0).path("url").asText());
            org.junit.jupiter.api.Assertions.assertTrue(read(HttpRequest.newBuilder(
                    URI.create("http://localhost:" + port + "/swagger-ui.html")).GET().build()).contains("Swagger UI"));
            JsonNode gateway = get(8080, "/openapi/" + service[1]);
            assertEquals(direct.path("info"), gateway.path("info"));
            assertEquals(400, status(8080, "/" + service[1] + "/0"));
        }
        assertEquals(3, get(8080, "/v3/api-docs/swagger-config").path("urls").size());
        org.junit.jupiter.api.Assertions.assertTrue(read(HttpRequest.newBuilder(
                URI.create("http://localhost:8080/swagger-ui.html")).GET().build()).contains("Swagger UI"));
        // Production uses the real centrally served prod profile; services remain functional.
        for (String[] service : services) {
            int port = Integer.parseInt(service[3]);
            startAndAwait(service[0], port, "prod");
            assertBusinessRecord(get(port, "/" + service[1] + "/101"),
                    service[0].substring(0, 1).toUpperCase() + service[0].substring(1, service[0].indexOf("-")) + " 101");
            assertEquals(404, status(port, "/v3/api-docs"));
            assertEquals(404, status(port, "/swagger-ui/index.html"));
        }
        startAndAwait("api-gateway", 8180, "prod");
        assertEquals(404, status(8180, "/v3/api-docs"));
        await(() -> status(8180, "/swagger-ui/index.html") == 404, "prod gateway Swagger disabled");
        for (String[] service : services) {
            assertEquals(404, status(8180, "/openapi/" + service[1]));
        }
        System.out.println("PASS: OpenAPI contracts, Swagger UI, Gateway docs aggregation, invalid-ID calls and prod docs disabled");
    }

    /** Confirms that service errors survive gateway forwarding with the same safe contract. */
    private void verifyError(int port, String path, int expectedStatus) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(expectedStatus, response.statusCode());
        JsonNode body = mapper.readTree(response.body());
        assertEquals(expectedStatus, body.path("status").asInt());
        assertEquals(path, body.path("path").asText());
        org.junit.jupiter.api.Assertions.assertTrue(body.path("errorId").asText().matches("[a-f0-9-]{36}"));
        org.junit.jupiter.api.Assertions.assertFalse(body.has("stackTrace"));
    }

    private int status(int port, String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(15)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private String read(HttpRequest request) throws IOException, InterruptedException {
        HttpRequest timed = HttpRequest.newBuilder(request, (name, value) -> true)
                .timeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> response = client.send(timed, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("HTTP " + response.statusCode() + " from " + request.uri());
        }
        return response.body();
    }

    /** Measures instance-local request counts; deployment metadata stays out of business APIs. */
    private Map<String, Integer> sampleStudents() throws Exception {
        Map<String, Integer> before = new HashMap<>();
        for (int port : new int[]{8081, 8082, 8083}) {
            before.put(Integer.toString(port), studentRequestCount(port));
        }
        for (int i = 0; i < 12; i++) {
            assertBusinessRecord(get(8080, "/students/101"), "Student 101");
        }
        // HTTP meters finish recording as each response completes; allow that completion to settle.
        await(() -> studentRequestCount(8081) + studentRequestCount(8082) + studentRequestCount(8083)
                == before.values().stream().mapToInt(Integer::intValue).sum() + 12,
                "student HTTP metric completion");
        Map<String, Integer> counts = new HashMap<>();
        for (int port : new int[]{8081, 8082, 8083}) {
            counts.put(Integer.toString(port), studentRequestCount(port) - before.get(Integer.toString(port)));
        }
        return counts;
    }

    private int studentRequestCount(int port) throws IOException, InterruptedException {
        JsonNode metric = get(port, "/actuator/metrics/http.server.requests"
                + "?tag=uri%3A%2Fstudents%2F%7Bid%7D&tag=method%3AGET&tag=status%3A200");
        for (JsonNode measurement : metric.path("measurements")) {
            if ("COUNT".equals(measurement.path("statistic").asText())) {
                return measurement.path("value").asInt();
            }
        }
        throw new IOException("Missing HTTP COUNT measurement on " + port);
    }

    private boolean businessRecord(JsonNode response, String name) {
        assertBusinessRecord(response, name);
        return true;
    }

    private void assertBusinessRecord(JsonNode response, String name) {
        assertEquals(2, response.size(), "Business responses contain only id and name");
        assertEquals(101, response.path("id").asInt());
        assertEquals(name, response.path("name").asText());
    }

    /** Retries transient HTTP/discovery failures, preserving the last cause on timeout. */
    private void await(Check check, String description) throws Exception {
        await(check, description, checkTimeout);
    }

    private void await(Check check, String description, Duration timeout) throws Exception {
        long started = System.nanoTime();
        Exception lastFailure = null;
        while (System.nanoTime() - started < timeout.toNanos()) {
            for (Process process : processes) {
                if (!process.isAlive()) {
                    throw new IllegalStateException("Application exited with code " + process.exitValue()
                            + " while waiting for " + description + ": " + applicationDetails.get(process));
                }
            }
            try {
                if (check.ready()) {
                    return;
                }
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (IOException transientFailure) {
                lastFailure = transientFailure;
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException("Timed out after " + timeout.toSeconds() + "s waiting for " + description
                + "; last failure=" + (lastFailure == null ? "condition not satisfied" : lastFailure)
                + "; applications=" + processes.stream().map(p -> applicationDetails.get(p)
                        + " alive=" + p.isAlive()).toList(), lastFailure);
    }

    private static void requireFreePorts(int... ports) throws IOException {
        for (int port : ports) {
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(false);
                socket.bind(new InetSocketAddress(InetAddress.getByName("localhost"), port));
            } catch (IOException failure) {
                throw new IOException("Port " + port + " is unavailable; stop manually started demo apps", failure);
            }
        }
    }

    /** Cleans up only JVMs started by this test, including after startup or assertion failure. */
    private void stopApplications() {
        boolean interrupted = false;
        for (int i = processes.size() - 1; i >= 0; i--) {
            processes.get(i).destroy();
        }
        for (Process process : processes) {
            try {
                if (!process.waitFor(15, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
            } catch (InterruptedException failure) {
                process.destroyForcibly();
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @FunctionalInterface
    private interface Check {
        boolean ready() throws Exception;
    }
}
