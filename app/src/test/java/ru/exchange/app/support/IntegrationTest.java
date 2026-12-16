package ru.exchange.app.support;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import ru.exchange.app.exchange.DeliveryWorker;
import ru.exchange.app.exchange.ExternalSystem;
import ru.exchange.app.exchange.InboundService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Основа интеграционных тестов: приложение целиком на настоящем PostgreSQL, запросы идут по HTTP,
 * внешняя система подменена управляемой реализацией порта.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(IntegrationTest.Config.class)
public abstract class IntegrationTest {

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        ExternalSystem fakeExternalSystem() {
            return new FakeExternalSystem();
        }
    }

    public record Response(int status, JsonNode body) {
    }

    @Value("${local.server.port}")
    protected int port;
    @Autowired
    protected JdbcClient jdbc;
    @Autowired
    protected ObjectMapper json;
    @Autowired
    protected ExternalSystem externalSystem;
    @Autowired
    protected DeliveryWorker worker;
    @Autowired
    protected InboundService inbound;

    protected FakeExternalSystem external;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void cleanState() {
        external = (FakeExternalSystem) externalSystem;
        external.reset();
        jdbc.sql("""
                truncate problem_log, problem, channel_incident, task_event, inbound_message, delivery_attempt,
                         delivery, task restart identity cascade
                """).update();
        jdbc.sql("""
                update channel_state set state = 'OPEN', incident_id = null, consecutive_failures = 0,
                       last_success_at = now(), next_probe_at = null where id = 1
                """).update();
    }

    protected String login(String user) {
        return call("POST", "/api/auth/login", null, Map.of("login", user, "password", "demo")).body()
                .path("token").asString();
    }

    protected Response call(String method, String path, String token, Object body) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("Content-Type", "application/json");
            if (token != null) {
                b.header("Authorization", "Bearer " + token);
            }
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8));
            HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode node;
            try {
                node = json.readTree(res.body());
            } catch (RuntimeException e) {
                node = json.createObjectNode().put("raw", res.body());
            }
            return new Response(res.statusCode(), node);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    protected Response get(String path, String token) {
        return call("GET", path, token, null);
    }

    protected Response post(String path, String token, Object body) {
        return call("POST", path, token, body);
    }

    protected Map<String, Object> taskBody(String requestKey, String recipient) {
        return Map.of("requestKey", requestKey, "kind", "PAYMENT", "recipient", recipient, "amount", 150.25,
                "comment", "");
    }

    /** Создаёт задание от имени инициатора и возвращает его идентификатор. */
    protected UUID createTask(String token, String recipient) {
        Response r = post("/api/tasks", token, taskBody(UUID.randomUUID().toString(), recipient));
        if (r.status() != 201) {
            throw new IllegalStateException("задание не создано: " + r);
        }
        return UUID.fromString(r.body().path("id").asString());
    }

    protected UUID operationId(UUID taskId) {
        return jdbc.sql("select operation_id from task where id = ?").param(taskId).query(UUID.class).single();
    }

    protected String status(UUID taskId) {
        return jdbc.sql("select status from task where id = ?").param(taskId).query(String.class).single();
    }

    /** Один проход доставки: все ожидающие отправки считаются готовыми, паузы между попытками не ждём. */
    protected int deliver() {
        jdbc.sql("update delivery set next_attempt_at = now() where state = 'PENDING'").update();
        return worker.runOnce();
    }

    /** Входящее сообщение внешней системы о состоянии операции. */
    protected String message(UUID operationId, long seq, String state, String eventId) {
        return inbound.receive(json.writeValueAsString(Map.of("eventId", eventId, "operationId",
                operationId.toString(), "seq", seq, "state", state, "executionCount",
                "COMPLETED".equals(state) ? 1 : 0)));
    }

    protected String message(UUID operationId, long seq, String state) {
        return message(operationId, seq, state, UUID.randomUUID().toString());
    }

    protected long count(String sql, Object... params) {
        return jdbc.sql(sql).params(params).query(Long.class).single();
    }
}
