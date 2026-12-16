package ru.exchange.app.exchange;

import java.time.Duration;

/** Результат одного обращения к внешней системе после классификации (D05). */
public record Reply(Kind kind, int httpStatus, Snapshot snapshot, String errorCode, String message,
                    Duration retryAfter) {

    public enum Kind {
        /** Ответ разобран, состояние операции получено. */
        OK,
        /** Отмена невозможна: операция уже исполнена (состояние приложено). */
        TOO_LATE,
        /** Внешняя система не знает такой операции. */
        UNKNOWN_OPERATION,
        /** Отказ по содержанию задания — адресуется инициатору. */
        REJECTED_CONTENT,
        /** Технический отказ по заданию — адресуется оператору. */
        REJECTED_TECHNICAL,
        /** Временная ошибка — автоматический повтор. */
        TEMPORARY,
        /** Сбой канала: нет доступа. */
        CHANNEL_ACCESS,
        /** Сбой канала: не сходится контракт. */
        CHANNEL_CONTRACT,
        /** Ответ получен, но его нельзя разобрать: исход неизвестен. */
        UNPARSEABLE
    }

    public static Reply of(Kind kind, int status, String message) {
        return new Reply(kind, status, null, null, message, null);
    }

    public String describe() {
        String s = httpStatus > 0 ? "HTTP " + httpStatus : "нет ответа";
        // нулевой байт PostgreSQL в текст не принимает
        String m = message == null ? "" : message.replace("\u0000", "");
        return m.isBlank() ? s : s + ": " + m;
    }
}
