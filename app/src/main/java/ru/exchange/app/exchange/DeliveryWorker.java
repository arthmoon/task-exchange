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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import ru.exchange.app.config.AppProperties;
import ru.exchange.app.ops.ProblemKind;
import ru.exchange.app.ops.ProblemService;
import ru.exchange.app.task.History;
import ru.exchange.app.task.Task;
import ru.exchange.app.task.TaskStatus;

/**
 * Фоновая доставка. Строки очереди берутся с арендой (locked_until) через FOR UPDATE SKIP LOCKED,
 * обращение к внешней системе идёт вне транзакции. Если приложение остановится посреди попытки,
 * аренда истечёт и попытка повторится — это безопасно, потому что идентификатор операции постоянный.
 */
@Component
public class DeliveryWorker {
    private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ExternalClient client;
    private final ChannelService channel;
    private final FactApplier facts;
    private final ProblemService problems;
    private final History history;
    private final AppProperties props;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

    public DeliveryWorker(JdbcClient jdbc, TransactionTemplate tx, ExternalClient client, ChannelService channel,
                          FactApplier facts, ProblemService problems, History history, AppProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.client = client;
        this.channel = channel;
        this.facts = facts;
        this.problems = problems;
        this.history = history;
        this.props = props;
    }

    private record Claimed(UUID taskId, String kind) {
    }

    @Scheduled(fixedDelayString = "${exchange.delivery.poll-interval}")
    public void tick() {
        if (!props.delivery().enabled()) {
            return;
        }
        try {
            channel.probeIfDue(client);
            channel.returnDeferredIfDue();
            runOnce();
        } catch (Exception e) {
            log.error("Ошибка цикла доставки", e);
        }
    }

    /** Один проход: берёт пачку готовых к отправке строк и обрабатывает их параллельно. */
    public int runOnce() {
        if (channel.isBlocked()) {
            return 0;
        }
        List<Claimed> batch = jdbc.sql("""
                        update delivery d set locked_until = now() + make_interval(secs => ?)
                        where d.task_id in (
                            select task_id from delivery
                            where state = 'PENDING' and next_attempt_at <= now()
                              and (locked_until is null or locked_until < now())
                            order by next_attempt_at
                            limit ?
                            for update skip locked)
                        returning d.task_id, d.kind
                        """)
                .params((double) props.delivery().lease().toMillis() / 1000, props.delivery().batchSize())
                .query((rs, n) -> new Claimed(rs.getObject(1, UUID.class), rs.getString(2)))
                .list();
        List<Future<?>> futures = new ArrayList<>();
        for (Claimed c : batch) {
            futures.add(pool.submit(() -> attempt(c.taskId(), c.kind(), "AUTO")));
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
    public void attempt(UUID taskId, String kind, String trigger) {
        Task task = jdbc.sql("select " + Task.COLUMNS + " from task t where t.id = ?")
                .param(taskId).query(Task::map).single();
        UUID attemptId = UUID.randomUUID();
        long attemptRow = jdbc.sql("""
                        insert into delivery_attempt (task_id, attempt_id, kind, trigger) values (?, ?, ?, ?)
                        returning id
                        """)
                .params(taskId, attemptId, kind, trigger).query(Long.class).single();
        Reply reply = "CANCEL".equals(kind) ? client.cancel(task.operationId(), attemptId)
                : client.submit(task, attemptId);
        // изменения состояния канала выполняются после фиксации транзакции задания: так транзакция,
        // удерживающая блокировку задания, никогда не ждёт блокировку канала, и взаимных блокировок нет
        List<Runnable> afterCommit = new ArrayList<>();
        tx.executeWithoutResult(s -> handle(taskId, kind, attemptRow, reply, afterCommit));
        afterCommit.forEach(Runnable::run);
        if (reply.kind() == Reply.Kind.UNPARSEABLE) {
            // исход неизвестен: не шлём повторы вслепую, а уточняем состояние запросом
            statusCheck(taskId, "RECONCILE");
        }
    }

    private void handle(UUID taskId, String kind, long attemptRow, Reply reply, List<Runnable> after) {
        Task task = facts.lock(taskId);
        // пока шла попытка, действие могло смениться (например, инициатор запросил отмену)
        boolean current = jdbc.sql("select count(*) from delivery where task_id = ? and kind = ? and state = 'PENDING'")
                .params(taskId, kind).query(Integer.class).single() > 0;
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
                    done(taskId);
                }
            }
            case REJECTED_CONTENT -> {
                after.add(channel::recordSuccess);
                if (current && !cancel && !task.status().isFinal()) {
                    jdbc.sql("""
                                    update task set status = 'REJECTED', updated_at = now(), finished_at = now(),
                                           next_reconcile_at = null, reason_category = 'CONTENT',
                                           reason_code = ?, reason_message = ? where id = ?
                                    """)
                            .params(reply.errorCode(), reply.message(), taskId).update();
                    done(taskId);
                    history.add(taskId, History.EXTERNAL, "REJECTED",
                            "Внешняя система отклонила задание из-за содержания: " + reply.message() + ".");
                    problems.closeResolved(taskId, "Задание отклонено по содержанию",
                            ProblemKind.DELIVERY_STALLED, ProblemKind.UNKNOWN_OUTCOME,
                            ProblemKind.TECHNICAL_REJECTION);
                } else if (current) {
                    retryLater(taskId, kind, reply, false, after);
                }
            }
            case REJECTED_TECHNICAL, UNKNOWN_OPERATION -> {
                after.add(channel::recordSuccess);
                if (current && !cancel && !task.status().isFinal()) {
                    jdbc.sql("update task set status = 'OPERATOR_REVIEW', updated_at = now() where id = ?")
                            .param(taskId).update();
                    jdbc.sql("""
                                    update delivery set state = 'HELD', locked_until = null, attempts = attempts + 1,
                                           last_error = ?, last_error_at = now() where task_id = ?
                                    """)
                            .params(reply.describe(), taskId).update();
                    if (task.status() != TaskStatus.OPERATOR_REVIEW) {
                        history.add(taskId, History.SYSTEM, "OPERATOR_REVIEW",
                                "Внешняя система не приняла задание по технической причине. "
                                        + "Разбирается оператор, ваших действий не требуется.");
                    }
                    problems.open(ProblemKind.TECHNICAL_REJECTION, taskId, reply.describe());
                } else if (current) {
                    retryLater(taskId, kind, reply, false, after);
                }
            }
            case TEMPORARY -> {
                if (current) {
                    retryLater(taskId, kind, reply, true, after);
                }
            }
            case CHANNEL_ACCESS, CHANNEL_CONTRACT -> {
                if (current) {
                    jdbc.sql("""
                                    update delivery set locked_until = null, next_attempt_at = now(),
                                           last_error = ?, last_error_at = now() where task_id = ?
                                    """)
                            .params(reply.describe(), taskId).update();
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
        jdbc.sql("update delivery_attempt set finished_at = now(), outcome = ?, http_status = ?, detail = ? where id = ?")
                .params(outcome, reply.httpStatus() > 0 ? reply.httpStatus() : null, reply.describe(), attemptRow)
                .update();
    }

    /** Повтор с растущей паузой; число попыток не ограничено (D05). */
    private void retryLater(UUID taskId, String kind, Reply reply, boolean countsForChannel,
                            List<Runnable> after) {
        int attempts = jdbc.sql("""
                        update delivery set attempts = attempts + 1, locked_until = null, last_error = ?,
                               last_error_at = now() where task_id = ? returning attempts
                        """)
                .params(reply.describe(), taskId).query(Integer.class).single();
        Duration pause = reply.retryAfter() != null ? reply.retryAfter() : backoff(attempts);
        jdbc.sql("update delivery set next_attempt_at = now() + make_interval(secs => ?) where task_id = ?")
                .params((double) pause.toMillis() / 1000, taskId).update();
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

    private void done(UUID taskId) {
        jdbc.sql("update delivery set state = 'DONE', locked_until = null where task_id = ?").param(taskId).update();
    }

    /** Запрос состояния операции; применяет более свежие сведения, если они есть. */
    public Reply statusCheck(UUID taskId, String trigger) {
        Task task = jdbc.sql("select " + Task.COLUMNS + " from task t where t.id = ?")
                .param(taskId).query(Task::map).single();
        UUID attemptId = UUID.randomUUID();
        long row = jdbc.sql("""
                        insert into delivery_attempt (task_id, attempt_id, kind, trigger) values (?, ?, 'STATUS', ?)
                        returning id
                        """)
                .params(taskId, attemptId, trigger).query(Long.class).single();
        Reply reply = client.status(task.operationId(), attemptId);
        tx.executeWithoutResult(s -> {
            if (reply.kind() == Reply.Kind.OK) {
                facts.apply(facts.lock(taskId), reply.snapshot(), "запрос состояния (сверка)");
            }
            jdbc.sql("update delivery_attempt set finished_at = now(), outcome = ?, http_status = ?, detail = ? where id = ?")
                    .params(reply.kind().name(), reply.httpStatus() > 0 ? reply.httpStatus() : null,
                            reply.describe(), row)
                    .update();
        });
        return reply;
    }
}
