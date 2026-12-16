package ru.exchange.app.exchange;

import java.util.UUID;
import ru.exchange.app.task.Task;

/**
 * Порт внешней системы — единственная граница, за которой реализация заменяема: сейчас это эмулятор
 * по HTTP, в эксплуатации будет настоящий сервис. Остальной код о транспорте не знает.
 * Каждое обращение несёт постоянный идентификатор операции и собственный идентификатор попытки.
 */
public interface ExternalSystem {

    /** Передаёт задание. Повторная передача той же операции безопасна. */
    Reply submit(Task task, UUID attemptId);

    /** Запрашивает отмену операции. */
    Reply cancel(UUID operationId, UUID attemptId);

    /** Запрашивает текущее состояние операции. */
    Reply status(UUID operationId, UUID attemptId);

    /** Пробное обращение для проверки канала: проходит ту же проверку доступа, что и рабочие запросы. */
    Reply ping();
}
