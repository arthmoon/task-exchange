package ru.exchange.app.exchange;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import ru.exchange.app.config.AppProperties;
import ru.exchange.app.task.Task;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Реализация порта внешней системы по HTTP. Контракт описан в docs/contract.md. */
@Component
public class HttpExternalSystem implements ExternalSystem {
    private static final Set<Integer> TEMPORARY = Set.of(408, 425, 429, 500, 502, 503, 504);
    private static final Set<Integer> CONTRACT = Set.of(404, 405, 415, 501, 505);

    private final HttpClient http;
    private final AppProperties.External cfg;
    private final ObjectMapper json;

    public HttpExternalSystem(AppProperties props, ObjectMapper json) {
        this.cfg = props.external();
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(cfg.connectTimeout()).build();
    }

    @Override
    public Reply submit(Task task, UUID attemptId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("kind", task.kind());
        payload.put("recipient", task.recipient());
        payload.put("amount", task.amount());
        payload.put("comment", task.comment());
        return send(task.operationId(), () -> request("/api/v1/operations/" + task.operationId(), attemptId)
                .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
    }

    @Override
    public Reply cancel(UUID operationId, UUID attemptId) {
        return send(operationId, () -> request("/api/v1/operations/" + operationId + "/cancel", attemptId)
                .POST(HttpRequest.BodyPublishers.noBody()));
    }

    @Override
    public Reply status(UUID operationId, UUID attemptId) {
        return send(operationId, () -> request("/api/v1/operations/" + operationId, attemptId).GET());
    }

    @Override
    public Reply ping() {
        try {
            HttpResponse<String> res = http.send(request("/api/v1/ping", UUID.randomUUID()).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() / 100 == 2) {
                return Reply.of(Reply.Kind.OK, res.statusCode(), null);
            }
            return classifyError(res.statusCode(), res.body(), res);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Reply.of(Reply.Kind.TEMPORARY, 0, "обращение прервано");
        } catch (Exception e) {
            return Reply.of(Reply.Kind.TEMPORARY, 0, describe(e));
        }
    }

    private HttpRequest.Builder request(String path, UUID attemptId) {
        return HttpRequest.newBuilder(URI.create(cfg.baseUrl() + path))
                .timeout(cfg.requestTimeout())
                .header("Content-Type", "application/json")
                .header("X-Api-Key", cfg.apiKey())
                .header("X-Attempt-Id", attemptId.toString());
    }

    private Reply send(UUID operationId, java.util.function.Supplier<HttpRequest.Builder> builder) {
        HttpResponse<String> res;
        try {
            res = http.send(builder.get().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Reply.of(Reply.Kind.TEMPORARY, 0, "обращение прервано");
        } catch (Exception e) {
            // нет соединения, истекло время ожидания или запрос не удалось составить:
            // исполнено ли задание — неизвестно, повтор безопасен
            return Reply.of(Reply.Kind.TEMPORARY, 0, describe(e));
        }
        int status = res.statusCode();
        String body = res.body() == null ? "" : res.body();
        if (status / 100 == 2) {
            Snapshot s = Snapshot.parse(tree(body));
            if (s == null) {
                return Reply.of(Reply.Kind.UNPARSEABLE, status, "ответ не удалось разобрать: " + excerpt(body));
            }
            if (!s.operationId().equals(operationId)) {
                return Reply.of(Reply.Kind.UNPARSEABLE, status, "ответ относится к другой операции: "
                        + s.operationId());
            }
            return new Reply(Reply.Kind.OK, status, s, null, null, null);
        }
        Reply reply = classifyError(status, body, res);
        if (reply.snapshot() != null && !reply.snapshot().operationId().equals(operationId)) {
            return Reply.of(Reply.Kind.UNPARSEABLE, status, "ответ относится к другой операции");
        }
        return reply;
    }

    /**
     * Поля ответа важнее HTTP-кода: если внешняя система явно назвала признак повтора или категорию
     * причины, верим ей. Если этих полей нет — действует фиксированное правило по HTTP-коду,
     * даже когда в теле есть описание ошибки.
     */
    private Reply classifyError(int status, String body, HttpResponse<String> res) {
        JsonNode root = tree(body);
        JsonNode err = root == null ? null : root.path("error");
        Duration retryAfter = res.headers().firstValue("Retry-After").map(v -> {
            try {
                long seconds = Long.parseLong(v.trim());
                return seconds > 0 ? Duration.ofSeconds(seconds) : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }).orElse(null);
        boolean described = err != null && err.isObject();
        String code = described && err.path("code").isString() ? err.path("code").asString() : null;
        String message = described && err.path("message").isString() ? err.path("message").asString()
                : body.isBlank() ? "ответ без описания ошибки" : excerpt(body);
        Snapshot snapshot = root == null ? null : Snapshot.parse(root.path("operation"));

        Reply.Kind kind;
        if ("ALREADY_EXECUTED".equals(code) && snapshot != null) {
            kind = Reply.Kind.TOO_LATE;
        } else if ("UNKNOWN_OPERATION".equals(code)) {
            kind = Reply.Kind.UNKNOWN_OPERATION;
        } else if (status == 401 || status == 403) {
            // отказ в доступе не зависит от задания — это всегда сбой канала
            kind = Reply.Kind.CHANNEL_ACCESS;
        } else if (described && err.path("retryable").isBoolean() && err.path("retryable").asBoolean()) {
            kind = Reply.Kind.TEMPORARY;
        } else if (described && "CONTENT".equals(err.path("category").asString(""))) {
            kind = Reply.Kind.REJECTED_CONTENT;
        } else if (described && (err.path("retryable").isBoolean() || err.path("category").isString())) {
            // повторять нельзя, а категория техническая, не указана или непонятна — отказ технический
            kind = Reply.Kind.REJECTED_TECHNICAL;
        } else if (CONTRACT.contains(status)) {
            kind = Reply.Kind.CHANNEL_CONTRACT;
        } else if (TEMPORARY.contains(status) || status >= 500) {
            kind = Reply.Kind.TEMPORARY;
        } else if (status >= 400) {
            kind = Reply.Kind.REJECTED_TECHNICAL;
        } else {
            kind = Reply.Kind.UNPARSEABLE;
        }
        return new Reply(kind, status, snapshot, code, message, retryAfter);
    }

    private JsonNode tree(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return json.readTree(body);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String excerpt(String body) {
        String s = body.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }

    private static String describe(Exception e) {
        String name = e.getClass().getSimpleName();
        if (name.contains("Timeout")) {
            return "истекло время ожидания ответа";
        }
        if (name.contains("Connect")) {
            return "нет соединения с внешней системой";
        }
        return "ошибка связи: " + (e.getMessage() == null ? name : e.getMessage());
    }
}
