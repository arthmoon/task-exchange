package ru.exchange.app.exchange;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.exchange.app.config.AppProperties;
import ru.exchange.app.ops.ProblemKind;
import ru.exchange.app.ops.ProblemService;
import ru.exchange.app.task.History;
import ru.exchange.app.task.Task;
import ru.exchange.app.task.TaskStatus;

/**
 * Единственное место, где статус задания меняется на основании сведений внешней системы.
 * Правило актуальности (D04): применяется только состояние с номером больше уже применённого;
 * финальный статус не перезаписывается.
 */
@Component
public class FactApplier {
    public enum Outcome { APPLIED, STALE }

    private final JdbcClient jdbc;
    private final History history;
    private final ProblemService problems;
    private final AppProperties props;

    public FactApplier(JdbcClient jdbc, History history, ProblemService problems, AppProperties props) {
        this.jdbc = jdbc;
        this.history = history;
        this.problems = problems;
        this.props = props;
    }

    /** Блокирует строку задания до конца транзакции: все изменения одного задания идут строго по очереди. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Task lock(UUID taskId) {
        // NO KEY UPDATE: ключ задания не меняется, поэтому вставка связанных строк (история, проблемы)
        // другими транзакциями не ждёт эту блокировку
        return jdbc.sql("select " + Task.COLUMNS + " from task t where t.id = ? for no key update")
                .param(taskId).query(Task::map).single();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Outcome apply(Task task, Snapshot s, String source) {
        if (s.seq() <= task.externalSeq() || task.status().isFinal()) {
            return Outcome.STALE;
        }
        TaskStatus old = task.status();
        TaskStatus next;
        String message;
        switch (s.state()) {
            case "RECEIVED" -> {
                next = old == TaskStatus.CANCEL_REQUESTED ? TaskStatus.CANCEL_REQUESTED : TaskStatus.ACCEPTED;
                message = "Внешняя система подтвердила получение задания.";
            }
            case "COMPLETED" -> {
                next = TaskStatus.COMPLETED;
                message = "Внешняя система исполнила задание.";
            }
            case "FAILED" -> {
                next = TaskStatus.NOT_EXECUTED;
                message = "Внешняя система не исполнила задание: " + s.reasonText() + ".";
            }
            case "CANCELLED" -> {
                next = TaskStatus.CANCELLED;
                message = "Внешняя система подтвердила отмену: задание не исполнено и исполнено не будет.";
            }
            default -> {
                return Outcome.STALE;
            }
        }
        String cancelNote = null;
        if (old == TaskStatus.CANCEL_REQUESTED && (next == TaskStatus.COMPLETED || next == TaskStatus.NOT_EXECUTED)) {
            cancelNote = "Отмена не состоялась: к моменту запроса внешняя система уже обработала задание.";
            message += " " + cancelNote;
        }
        boolean fin = next.isFinal();
        jdbc.sql("""
                        update task set status = ?, external_seq = ?, updated_at = now(),
                               accepted_at = coalesce(accepted_at, now()),
                               finished_at = case when ? then now() else finished_at end,
                               next_reconcile_at = case when ? then null
                                                        else now() + make_interval(secs => ?) end,
                               reason_category = ?, reason_code = ?, reason_message = ?,
                               cancel_note = coalesce(?, cancel_note)
                        where id = ?
                        """)
                .params(next.name(), s.seq(), fin, fin,
                        (double) props.reconcile().resultOverdueAfter().toMillis() / 1000,
                        fin ? s.reasonCategory() : null, fin ? s.reasonCode() : null,
                        fin ? s.reasonMessage() : null, cancelNote, task.id())
                .update();
        history.add(task.id(), History.EXTERNAL, "FACT_" + s.state(), message);
        history.technical(task.id(), History.SYSTEM, "FACT_SOURCE",
                "Состояние № " + s.seq() + " (" + s.state() + ") получено: " + source + ".");

        // исходящее действие больше не нужно: получение подтверждено либо исход окончательный
        if (fin) {
            jdbc.sql("update delivery set state = 'DONE', locked_until = null where task_id = ?")
                    .param(task.id()).update();
        } else {
            jdbc.sql("update delivery set state = 'DONE', locked_until = null where task_id = ? and kind = 'SUBMIT'")
                    .param(task.id()).update();
        }

        problems.closeResolved(task.id(), "Получены сведения внешней системы: " + s.state(),
                ProblemKind.DELIVERY_STALLED, ProblemKind.UNKNOWN_OUTCOME, ProblemKind.TECHNICAL_REJECTION);
        if (fin) {
            problems.closeResolved(task.id(), "Получен окончательный исход: " + next.label(),
                    ProblemKind.RESULT_OVERDUE, ProblemKind.CANCEL_STALLED);
            if (next == TaskStatus.NOT_EXECUTED && !"CONTENT".equals(s.reasonCategory())) {
                problems.open(ProblemKind.TECHNICAL_FAILURE_INFO, task.id(),
                        "Причина неисполнения техническая: " + s.reasonText());
            }
        }
        return Outcome.APPLIED;
    }
}
