package ru.exchange.app.exchange;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import ru.exchange.app.config.AppProperties;
import ru.exchange.app.ops.ProblemKind;
import ru.exchange.app.ops.ProblemService;
import ru.exchange.app.task.History;
import ru.exchange.app.task.Task;
import ru.exchange.app.task.TaskRepository;
import ru.exchange.app.task.TaskStatus;

/**
 * Фоновая доставка. Строки очереди берутся в аренду, обращение к внешней системе идёт вне транзакции.
 * Если приложение остановится посреди попытки, аренда истечёт и попытка повторится — это безопасно,
 * потому что идентификатор операции постоянный.
 */
@Component
public class DeliveryWorker {
    private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);

    private final TaskRepository tasks;
    private final DeliveryRepository deliveries;
    private final TransactionTemplate tx;
    private final ExternalSystem external;
    private final ChannelService channel;
    private final FactApplier facts;
    private final ProblemService problems;
    private final History history;
    private final AppProperties props;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

    public DeliveryWorker(TaskRepository tasks, DeliveryRepository deliveries, TransactionTemplate tx,
                          ExternalSystem external, ChannelService channel, FactApplier facts,
                          ProblemService problems, History history, AppProperties props) {
        this.tasks = tasks;
        this.deliveries = deliveries;
        this.tx = tx;
        this.external = external;
        this.channel = channel;
        this.facts = facts;
        this.problems = problems;
        this.history = history;
        this.props = props;
    }

    /** Один проход: берёт пачку готовых к отправке строк и обрабатывает их параллельно. */
    public int runOnce() {
        if (channel.isBlocked()) {
            return 0;
        }
        var batch = deliveries.claimDue(props.delivery().lease().toMillis() / 1000.0, props.delivery().batchSize());
        List<Future<?>> futures = new ArrayList<>();
        for (var claimed : batch) {
            futures.add(pool.submit(() -> attempt(claimed.taskId(), claimed.kind(), "AUTO")));
        }
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (Exception e) {
                log.error("Ошибка попытки доставки", e);
            }
        }
        return batch.size();
    }

    /** Одна попытка доставки. У каждой попытки свой идентификатор для трассировки (D04). */
    public Reply attempt(UUID taskId, String kind, String trigger) {
        Task task = tasks.get(taskId);
        UUID attemptId = UUID.randomUUID();
        long attemptRow = deliveries.startAttempt(taskId, attemptId, kind, trigger);
        Reply reply;
        try {
            reply = "CANCEL".equals(kind) ? external.cancel(task.operationId(), attemptId)
                    : external.submit(task, attemptId);
        } catch (RuntimeException e) {
            // непредвиденный сбой внутри обращения учитывается как неудачная попытка, а не теряется
            log.error("Сбой при обращении к внешней системе по заданию {}", taskId, e);
            reply = Reply.of(Reply.Kind.TEMPORARY, 0, "внутренняя ошибка при обращении: " + e.getMessage());
        }
        Reply outcome = reply;
        // изменения состояния канала выполняются после фиксации транзакции задания: так транзакция,
        // удерживающая блокировку задания, никогда не ждёт блокировку канала, и взаимных блокировок нет
        List<Runnable> afterCommit = new ArrayList<>();
        tx.executeWithoutResult(s -> handle(taskId, kind, attemptRow, outcome, afterCommit));
        afterCommit.forEach(Runnable::run);
        if (outcome.kind() == Reply.Kind.UNPARSEABLE) {
            // исход неизвестен: повтор запланирован (он безопасен), а состояние сразу уточняется запросом
            statusCheck(taskId, "RECONCILE");
        }
        return outcome;
    }

    private void handle(UUID taskId, String kind, long attemptRow, Reply reply, List<Runnable> after) {
        Task task = tasks.lock(taskId);
        // пока шла попытка, действие могло смениться (например, инициатор запросил отмену)
        boolean current = deliveries.isPending(taskId, kind);
        boolean cancel = "CANCEL".equals(kind);
        String outcome = reply.kind().name();

        switch (reply.kind()) {
            case OK, TOO_LATE -> {
                after.add(channel::recordSuccess);
                String source = cancel ? "ответ на запрос отмены" : "ответ на отправку";
                if (reply.snapshot().duplicate()) {
                    source += " (внешняя система сообщила, что операция уже была получена ранее)";
                    outcome = "OK_ALREADY_KNOWN";
                }
                facts.apply(task, reply.snapshot(), source);
                if (current) {
                    // внешняя система знает операцию: повторять это действие больше незачем,
                    // даже если её состояние не новее уже известного нам
                    deliveries.done(taskId);
                }
            }
            case REJECTED_CONTENT -> {
                after.add(channel::recordSuccess);
                if (current && !cancel && !task.status().isFinal()) {
                    // отказ по содержанию адресуется инициатору: финальный статус «Отклонено»
                    tasks.finish(taskId, TaskStatus.REJECTED, "CONTENT", reply.errorCode(), reply.message());
                    deliveries.done(taskId);
                    history.add(taskId, History.EXTERNAL, "REJECTED",
                            "Внешняя система отклонила задание из-за содержания: " + reply.message() + ".");
                    problems.closeAllSelfClosing(taskId, "Задание отклонено по содержанию");
                } else if (current) {
                    retryLater(taskId, kind, reply, false, after);
                }
            }
            case REJECTED_TECHNICAL, UNKNOWN_OPERATION -> {
                after.add(channel::recordSuccess);
                if (current && !cancel && !task.status().isFinal()) {
                    // технический отказ адресуется оператору: повторы останавливаются до его решения
                    tasks.setStatus(taskId, TaskStatus.OPERATOR_REVIEW);
                    deliveries.hold(taskId, reply.describe());
                    if (task.status() != TaskStatus.OPERATOR_REVIEW) {
                        history.add(taskId, History.SYSTEM, "OPERATOR_REVIEW",
                                "Внешняя система не приняла задание по технической причине. "
                                        + "Разбирается оператор, ваших действий не требуется.");
                    }
                    problems.open(ProblemKind.TECHNICAL_REJECTION, taskId, reply.describe());
                } else if (current) {
                    // отказ на запрос отмены: повторяем, но оператору показываем сразу — по контракту
                    // отмена подтверждается даже для операции, которую внешняя система ещё не получала
                    retryLater(taskId, kind, reply, false, after);
                    problems.open(ProblemKind.CANCEL_STALLED, taskId,
                            "Внешняя система не подтверждает отмену — " + reply.describe());
                }
            }
            case TEMPORARY -> {
                if (current) {
                    retryLater(taskId, kind, reply, true, after);
                }
            }
            case CHANNEL_ACCESS, CHANNEL_CONTRACT -> {
                if (current) {
                    deliveries.releaseAfterChannelError(taskId, reply.describe());
                }
                after.add(() -> channel.open(reply.kind() == Reply.Kind.CHANNEL_ACCESS
                        ? ChannelService.IncidentKind.ACCESS : ChannelService.IncidentKind.CONTRACT,
                        reply.httpStatus(), reply.describe(), taskId, History.SYSTEM));
            }
            case UNPARSEABLE -> {
                after.add(channel::recordSuccess);
                if (current) {
                    retryLater(taskId, kind, reply, false, after);
                    problems.open(ProblemKind.UNKNOWN_OUTCOME, taskId,
                            "Ответ внешней системы не удалось разобрать; состояние уточняется запросом. "
                                    + reply.describe());
                }
            }
        }
        deliveries.finishAttempt(attemptRow, outcome, reply.httpStatus() > 0 ? reply.httpStatus() : null,
                reply.describe());
    }

    /** Повтор с растущей паузой; число попыток не ограничено (D05). */
    private void retryLater(UUID taskId, String kind, Reply reply, boolean countsForChannel,
                            List<Runnable> after) {
        int attempts = deliveries.registerFailure(taskId, reply.describe());
        Duration pause = backoff(attempts);
        if (reply.retryAfter() != null) {
            // пауза, названная внешней системой, принимается в разумных пределах
            pause = Duration.ofMillis(Math.max(props.delivery().backoffBase().toMillis(),
                    Math.min(reply.retryAfter().toMillis(), Duration.ofHours(1).toMillis())));
        }
        deliveries.scheduleNext(taskId, pause.toMillis() / 1000.0);
        if (attempts == 1) {
            history.add(taskId, History.SYSTEM, "DELIVERY_RETRY",
                    "Не удалось доставить с первой попытки, повторяем автоматически.");
        }
        if (countsForChannel) {
            after.add(() -> channel.recordTemporaryFailure(taskId, reply.describe()));
        }
        // задание не проходит, хотя канал в целом работает — показываем оператору, повторы продолжаются
        if (attempts >= props.delivery().stalledAfterAttempts() && !channel.isBlocked()) {
            problems.open("CANCEL".equals(kind) ? ProblemKind.CANCEL_STALLED : ProblemKind.DELIVERY_STALLED, taskId,
                    "Попыток: " + attempts + ". Последняя ошибка — " + reply.describe()
                            + ". Автоматические повторы продолжаются.");
        }
    }

    Duration backoff(int attempts) {
        long base = props.delivery().backoffBase().toMillis();
        long max = props.delivery().backoffMax().toMillis();
        long pause = Math.min(max, base << Math.min(attempts - 1, 20));
        long jitter = (long) (pause * 0.2 * ThreadLocalRandom.current().nextDouble());
        return Duration.ofMillis(pause + jitter);
    }

    /** Запрос состояния операции; применяет более свежие сведения, если они есть. */
    public Reply statusCheck(UUID taskId, String trigger) {
        Task task = tasks.get(taskId);
        UUID attemptId = UUID.randomUUID();
        long row = deliveries.startAttempt(taskId, attemptId, "STATUS", trigger);
        Reply reply = external.status(task.operationId(), attemptId);
        tx.executeWithoutResult(s -> {
            if (reply.kind() == Reply.Kind.OK) {
                facts.apply(tasks.lock(taskId), reply.snapshot(), "запрос состояния (сверка)");
            }
            deliveries.finishAttempt(row, reply.kind().name(), reply.httpStatus() > 0 ? reply.httpStatus() : null,
                    reply.describe());
        });
        return reply;
    }
}
