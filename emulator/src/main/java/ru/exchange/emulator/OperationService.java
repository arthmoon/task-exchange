package ru.exchange.emulator;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import ru.exchange.emulator.OperationRepository.Op;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Операции внешней системы. Идентификатор операции — ключ идемпотентности: повторная доставка
 * возвращает текущее состояние и не приводит к повторному исполнению (D03).
 */
@Service
public class OperationService {
    /** Итог обращения: HTTP-статус и тело ответа. */
    public record Result(int status, Map<String, Object> body) {
    }

    private final OperationRepository operations;
    private final MessageRepository messages;
    private final ObjectMapper json;
    private final EmulatorProperties props;

    public OperationService(OperationRepository operations, MessageRepository messages, ObjectMapper json,
                            EmulatorProperties props) {
        this.operations = operations;
        this.messages = messages;
        this.json = json;
        this.props = props;
    }

    public static Map<String, Object> snapshot(Op op, boolean duplicate) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("operationId", op.id().toString());
        m.put("state", op.state());
        m.put("seq", op.seq());
        m.put("updatedAt", op.updatedAt().toString());
        m.put("executionCount", op.executionCount());
        if (op.code() != null) {
            m.put("result", Map.of("category", op.category(), "code", op.code(), "message", op.message()));
        }
        if (duplicate) {
            m.put("duplicate", true);
        }
        return m;
    }

    public static Map<String, Object> error(String code, String message, boolean retryable, String category) {
        return Map.of("error", Map.of("code", code, "message", message, "retryable", retryable, "category", category));
    }

    public Optional<Op> find(UUID id) {
        return operations.find(id, false);
    }

    /** Приём операции. immediate — исполнить сразу (нужно для сценария «ответ потерян после исполнения»). */
    @Transactional
    public Result receive(UUID id, String body, Faults faults, boolean immediate) {
        JsonNode node;
        try {
            node = json.readTree(body == null ? "" : body);
        } catch (RuntimeException e) {
            node = null;
        }
        if (node == null || !node.isObject()) {
            return new Result(400, error("MALFORMED_REQUEST", "Тело запроса не является объектом JSON", false,
                    "TECHNICAL"));
        }
        String hash = sha(json.writeValueAsString(node));
        Optional<Op> existing = operations.find(id, true);
        if (existing.isPresent()) {
            String known = existing.get().payloadHash();
            if (!known.equals(hash) && !"-".equals(known)) {
                return new Result(409, error("PAYLOAD_MISMATCH",
                        "Операция с таким идентификатором уже получена с другим содержанием", false, "TECHNICAL"));
            }
            // повтор доставки: возвращаем текущее состояние, ничего не исполняя заново
            return new Result(200, snapshot(existing.get(), true));
        }
        String recipient = node.path("recipient").asString("");
        String marker = recipient.toUpperCase(Locale.ROOT);
        if (faults.rejectTechnical || marker.contains("FAIL-TECH")) {
            return new Result(400, error("UNSUPPORTED_FORMAT", "Формат запроса не поддерживается", false,
                    "TECHNICAL"));
        }
        if (recipient.isBlank() || !node.path("amount").isNumber() || node.path("amount").asDouble() <= 0
                || node.path("kind").asString("").isBlank()) {
            return new Result(422, error("INVALID_CONTENT", "Не заполнены обязательные поля задания", false,
                    "CONTENT"));
        }
        if (faults.rejectContent || marker.contains("FAIL-CONTENT")) {
            return new Result(422, error("RECIPIENT_NOT_FOUND", "Получатель не найден в справочнике", false,
                    "CONTENT"));
        }
        long delayMs = faults.executionDelayMs >= 0 ? faults.executionDelayMs : props.executionDelay().toMillis();
        if (marker.contains("SLOW")) {
            delayMs = 60_000;
        }
        if (immediate) {
            delayMs = 0;
        }
        boolean inserted = operations.insertReceived(id, body, hash, recipient, delayMs / 1000.0);
        Op op = operations.find(id, true).orElseThrow();
        if (!inserted) {
            return new Result(200, snapshot(op, true));
        }
        // сообщение «получено» при заказанной перестановке приходит позже результата
        boolean late = faults.lateReceived || marker.contains("LATE");
        enqueue(op, late ? delayMs / 1000.0 + 3 : 0, false);
        if (immediate) {
            op = execute(op, faults);
        }
        return new Result(202, snapshot(op, false));
    }

    /**
     * Отмена. Неисполненная операция отменяется; неизвестная запоминается как отменённая, чтобы
     * запоздавшая доставка не привела к исполнению; исполненную отменить нельзя.
     */
    @Transactional
    public Result cancel(UUID id) {
        Optional<Op> existing = operations.find(id, true);
        if (existing.isEmpty()) {
            operations.insertCancelledTombstone(id);
            Op op = operations.find(id, true).orElseThrow();
            if ("CANCELLED".equals(op.state())) {
                enqueue(op, 0, false);
                return new Result(200, snapshot(op, false));
            }
            existing = Optional.of(op);
        }
        Op op = existing.get();
        switch (op.state()) {
            case "CANCELLED":
                return new Result(200, snapshot(op, true));
            case "RECEIVED":
                operations.markCancelled(id);
                Op cancelled = operations.find(id, false).orElseThrow();
                enqueue(cancelled, 0, false);
                return new Result(200, snapshot(cancelled, false));
            default:
                Map<String, Object> body = new LinkedHashMap<>(error("ALREADY_EXECUTED",
                        "Операция уже обработана, отмена невозможна", false, "TECHNICAL"));
                body.put("operation", snapshot(op, false));
                return new Result(409, body);
        }
    }

    /** Исполнение операции. Каждое фактическое исполнение — отдельная строка в таблице execution. */
    @Transactional
    public Op execute(Op op, Faults faults) {
        String marker = op.recipient().toUpperCase(Locale.ROOT);
        String fail = marker.contains("EXEC-TECH") ? "TECHNICAL" : marker.contains("EXEC-FAIL") ? "CONTENT"
                : faults.failExecution == null ? "NONE" : faults.failExecution;
        String state = "NONE".equals(fail) ? "COMPLETED" : "FAILED";
        operations.recordExecution(op.id(), state,
                "NONE".equals(fail) ? null : fail,
                "CONTENT".equals(fail) ? "INSUFFICIENT_FUNDS" : "TECHNICAL".equals(fail) ? "INTERNAL_FAILURE" : null,
                "CONTENT".equals(fail) ? "Недостаточно средств на счёте"
                        : "TECHNICAL".equals(fail) ? "Внутренний сбой при обработке" : null);
        Op done = operations.find(op.id(), false).orElseThrow();
        enqueue(done, faults.resultDelaySeconds, faults.duplicateResult || marker.contains("DUP"));
        return done;
    }

    /** Ставит сообщение о состоянии в очередь доставки основному приложению. */
    private void enqueue(Op op, double delaySeconds, boolean twice) {
        Map<String, Object> body = new LinkedHashMap<>(snapshot(op, false));
        UUID eventId = UUID.randomUUID();
        body.put("eventId", eventId.toString());
        String text = json.writeValueAsString(body);
        // повтор — то же сообщение с тем же идентификатором, отправленное ещё раз
        for (int i = 0; i < (twice ? 2 : 1); i++) {
            messages.enqueue(eventId, op.id(), op.seq(), text, delaySeconds + i);
        }
    }

    public List<UUID> claimDue(int limit) {
        return operations.claimDue(limit);
    }

    @Transactional
    public void executeIfReceived(UUID id, Faults faults) {
        operations.find(id, true).filter(op -> "RECEIVED".equals(op.state())).ifPresent(op -> execute(op, faults));
    }

    private static String sha(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
