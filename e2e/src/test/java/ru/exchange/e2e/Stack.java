package ru.exchange.e2e;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.awaitility.Awaitility;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Доступ к запущенным основному приложению и эмулятору по HTTP. */
final class Stack {
    static final String APP = env("E2E_APP_URL", "http://localhost:8080");
    static final String EMULATOR = env("E2E_EMULATOR_URL", "http://localhost:8090");
    static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final Map<String, String> TOKENS = new ConcurrentHashMap<>();

    record Response(int status, JsonNode body) {
    }

    private Stack() {
    }

    static String env(String name, String def) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? def : v;
    }

    static boolean reachable() {
        try {
            return send("GET", APP + "/actuator/health", null, null).status() == 200
                    && send("GET", EMULATOR + "/actuator/health", null, null).status() == 200;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static String token(String login) {
        return TOKENS.computeIfAbsent(login, l -> send("POST", APP + "/api/auth/login", null,
                Map.of("login", l, "password", "demo")).body().path("token").asString());
    }

    static Response app(String method, String path, String login, Object body) {
        return send(method, APP + path, login == null ? null : token(login), body);
    }

    static Response emulator(String method, String path, Object body) {
        return send(method, EMULATOR + path, null, body);
    }

    static void scenario(String name) {
        emulator("POST", "/admin/scenarios/" + name, null);
    }

    static UUID createTask(String login, String recipient) {
        Response r = app("POST", "/api/tasks", login, Map.of("requestKey", UUID.randomUUID().toString(),
                "kind", "PAYMENT", "recipient", recipient, "amount", 250.75, "comment", "сквозной тест"));
        if (r.status() != 201) {
            throw new IllegalStateException("задание не создано: " + r);
        }
        return UUID.fromString(r.body().path("id").asString());
    }

    static JsonNode task(UUID id) {
        return app("GET", "/api/tasks/" + id, "operator1", null).body();
    }

    static String status(UUID id) {
        return task(id).path("status").asString();
    }

    static void awaitStatus(UUID id, String expected) {
        Awaitility.await().atMost(Duration.ofSeconds(40)).pollInterval(Duration.ofMillis(200))
                .until(() -> expected.equals(status(id)));
    }

    /** Операция, как её знает эмулятор: исполнения, обращения и сообщения берутся из его собственной базы. */
    static JsonNode operation(UUID taskId) {
        String op = task(taskId).path("exchange").path("operationId").asString();
        return emulator("GET", "/admin/operations/" + op, null).body();
    }

    static JsonNode channel() {
        return app("GET", "/api/ops/channel", "operator1", null).body();
    }

    private static Response send(String method, String url, String token, Object body) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json");
            if (token != null) {
                b.header("Authorization", "Bearer " + token);
            }
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body), StandardCharsets.UTF_8));
            HttpResponse<String> res = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode node;
            try {
                node = JSON.readTree(res.body());
            } catch (RuntimeException e) {
                node = JSON.createObjectNode().put("raw", res.body());
            }
            return new Response(res.statusCode(), node);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
