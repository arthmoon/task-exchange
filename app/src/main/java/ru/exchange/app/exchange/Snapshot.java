package ru.exchange.app.exchange;

import java.time.OffsetDateTime;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Состояние операции, как его сообщает внешняя система: в ответе на запрос или во входящем сообщении.
 * seq — порядковый номер состояния в пределах операции, по нему определяется актуальность (D04).
 */
public record Snapshot(UUID operationId, long seq, String state, String reasonCategory, String reasonCode,
                       String reasonMessage, int executionCount, OffsetDateTime sourceTime, boolean duplicate) {

    public static final Set<String> STATES = Set.of("RECEIVED", "COMPLETED", "FAILED", "CANCELLED");

    /** Разбирает состояние; возвращает null, если обязательных полей нет или они некорректны. */
    public static Snapshot parse(JsonNode n) {
        try {
            if (n == null || !n.isObject()) {
                return null;
            }
            UUID op = UUID.fromString(n.path("operationId").asString(""));
            long seq = n.path("seq").asLong(0);
            String state = n.path("state").asString("");
            if (seq <= 0 || !STATES.contains(state)) {
                return null;
            }
            JsonNode r = n.path("result");
            OffsetDateTime time = null;
            String t = n.path("updatedAt").asString("");
            if (!t.isEmpty()) {
                time = OffsetDateTime.parse(t);
            }
            return new Snapshot(op, seq, state, text(r, "category"), text(r, "code"), text(r, "message"),
                    n.path("executionCount").asInt(0), time, n.path("duplicate").asBoolean(false));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isString() ? v.asString() : null;
    }

    /** Название состояния словами — так оно показывается людям. */
    public static String stateLabel(String state) {
        return switch (state == null ? "" : state) {
            case "RECEIVED" -> "получена";
            case "COMPLETED" -> "исполнена";
            case "FAILED" -> "не исполнена";
            case "CANCELLED" -> "отменена";
            default -> String.valueOf(state);
        };
    }

    public String stateLabel() {
        return stateLabel(state);
    }

    /** Причина без служебного кода — для инициатора. */
    public String reasonPlain() {
        return reasonMessage == null || reasonMessage.isBlank() ? "причина не указана" : reasonMessage;
    }

    public String reasonText() {
        String m = reasonMessage == null || reasonMessage.isBlank() ? "причина не указана" : reasonMessage;
        return reasonCode == null ? m : m + " (" + reasonCode + ")";
    }
}
