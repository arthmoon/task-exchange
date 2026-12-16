package ru.exchange.emulator;

/**
 * Режимы сбоев эмулятора. Сбои запроса действуют на обращения основного приложения,
 * сбои результата — на исполнение и на сообщения о результате.
 */
public class Faults {
    /** Недоступность: 503 без обработки запроса. */
    public boolean unavailable;
    /** Зависание: запрос не обрабатывается, ответ приходит через столько секунд (дольше ожидания отправителя). */
    public int hangSeconds;
    /** Отказ в доступе: 403 без обработки запроса. */
    public boolean accessDenied;
    /** Несовпадение контракта: 404 без обработки запроса. */
    public boolean contractBroken;
    /** Потеря ответа после исполнения: операция принята и исполнена, ответ не возвращён. */
    public boolean loseResponse;
    /** Неразбираемый ответ: операция принята, в ответе не JSON. */
    public boolean garbageResponse;
    /** Отказ по содержанию при получении. */
    public boolean rejectContent;
    /** Технический отказ при получении. */
    public boolean rejectTechnical;
    /** Сколько ещё обращений затронут сбои запроса; 0 — пока не выключат вручную. */
    public int remaining;

    /** Исход исполнения: NONE — успешно, CONTENT или TECHNICAL — «не исполнено» с такой причиной. */
    public String failExecution = "NONE";
    /** Каждое сообщение о результате отправляется дважды. */
    public boolean duplicateResult;
    /** Задержка доставки сообщения о результате, секунд. */
    public int resultDelaySeconds;
    /** Сообщение «получено» приходит позже сообщения о результате. */
    public boolean lateReceived;
    /** Перед очередным сообщением уходит неразбираемое. */
    public boolean garbageMessage;
    /** Время исполнения операции, миллисекунд; -1 — значение из настроек приложения. */
    public long executionDelayMs = -1;

    public boolean anyRequestFault() {
        return unavailable || hangSeconds > 0 || accessDenied || contractBroken || loseResponse || garbageResponse || rejectContent
                || rejectTechnical;
    }
}
