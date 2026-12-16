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

/**
 * Клиент внешней системы. Контракт описан в docs/contract.md.
 * Каждое обращение несёт постоянный идентификатор операции и собственный идентификатор попытки.
 */
@Component
public class ExternalClient {
    private static final Set<Integer> TEMPORARY = Set.of(408, 425, 429, 500, 502, 503, 504);
    private static final Set<Integer> CONTRACT = Set.of(404, 405, 415, 501, 505);

    private final HttpClient http;
    private final AppProperties.External cfg;
    private final ObjectMapper json;

    public ExternalClient(AppProperties props, ObjectMapper json) {
        this.cfg = props.external();
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(cfg.connectTimeout()).build();
    }

    public Reply submit(Task task, UUID attemptId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("kind", task.kind());
        payload.put("recipient", task.recipient());
        payload.put("amount", task.amount());
        payload.put("comment", task.comment());
        return send(request("/api/v1/operations/" + task.operationId(), attemptId)
                .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload), StandardCharsets.UTF_8)));
    }

    public Reply cancel(UUID operationId, UUID attemptId) {
        return send(request("/api/v1/operations/" + operationId + "/cancel", attemptId)
                .POST(HttpRequest.BodyPublishers.noBody()));
    }

    public Reply status(UUID operationId, UUID attemptId) {
        return send(request("/api/v1/operations/" + operationId, attemptId).GET());
    }

    /** Пробное обращение для проверки канала: проходит ту же проверку доступа, что и рабочие запросы. */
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

    private Reply send(HttpRequest.Builder builder) {
        HttpResponse<String> res;
        try {
            res = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Reply.of(Reply.Kind.TEMPORARY, 0, "обращение прервано");
        } catch (Exception e) {
            // нет соединения или истекло время ожидания: исполнено ли задание — неизвестно, повтор безопасен
            return Reply.of(Reply.Kind.TEMPORARY, 0, describe(e));
        }
        int status = res.statusCode();
        String body = res.body() == null ? "" : res.body();
        if (status / 100 == 2) {
            Snapshot s = Snapshot.parse(tree(body));
            if (s == null) {
                return Reply.of(Reply.Kind.UNPARSEABLE, status, "ответ не удалось разобрать: " + excerpt(body));
            }
            return new Reply(Reply.Kind.OK, status, s, null, null, null);
        }
        return classifyError(status, body, res);
    }

    /** Поля ответа важнее HTTP-кода: если внешняя система назвала причину, верим ей. */
    private Reply classifyError(int status, String body, HttpResponse<String> res) {
        JsonNode root = tree(body);
        JsonNode err = root == null ? null : root.path("error");
        Duration retryAfter = res.headers().firstValue("Retry-After").map(v -> {
            try {
                return Duration.ofSeconds(Long.parseLong(v.trim()));
            } catch (NumberFormatException e) {
                return null;
            }
        }).orElse(null);
        if (err != null && err.isObject() && err.path("code").isString()) {
            String code = err.path("code").asString();
            String message = err.path("message").asString("");
            Snapshot snapshot = Snapshot.parse(root.path("operation"));
            Reply.Kind kind;
            if ("ALREADY_EXECUTED".equals(code) && snapshot != null) {
                kind = Reply.Kind.TOO_LATE;
            } else if ("UNKNOWN_OPERATION".equals(code)) {
                kind = Reply.Kind.UNKNOWN_OPERATION;
            } else if (status == 401 || status == 403) {
                kind = Reply.Kind.CHANNEL_ACCESS;
            } else if (err.path("retryable").asBoolean(false)) {
                kind = Reply.Kind.TEMPORARY;
            } else if ("CONTENT".equals(err.path("category").asString(""))) {
                kind = Reply.Kind.REJECTED_CONTENT;
            } else {
                // категория не указана или непонятна — считаем отказ техническим
                kind = Reply.Kind.REJECTED_TECHNICAL;
            }
            return new Reply(kind, status, snapshot, code, message, retryAfter);
        }
        Reply.Kind kind;
        if (status == 401 || status == 403) {
            kind = Reply.Kind.CHANNEL_ACCESS;
        } else if (CONTRACT.contains(status)) {
            kind = Reply.Kind.CHANNEL_CONTRACT;
        } else if (TEMPORARY.contains(status) || status >= 500) {
            kind = Reply.Kind.TEMPORARY;
        } else if (status >= 400) {
            kind = Reply.Kind.REJECTED_TECHNICAL;
        } else {
            kind = Reply.Kind.UNPARSEABLE;
        }
        return new Reply(kind, status, null, null, body.isBlank() ? "ответ без описания ошибки" : excerpt(body),
                retryAfter);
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
