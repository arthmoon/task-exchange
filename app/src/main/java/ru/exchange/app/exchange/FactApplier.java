package ru.exchange.app.exchange;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import ru.exchange.app.config.AppProperties;
import ru.exchange.app.ops.ProblemKind;
import ru.exchange.app.ops.ProblemService;
import ru.exchange.app.task.History;
import ru.exchange.app.task.Task;
import ru.exchange.app.task.TaskRepository;
import ru.exchange.app.task.TaskStatus;

/**
 * Единственное место, где статус задания меняется на основании сведений внешней системы.
 * Правило актуальности (D04): применяется только состояние с номером больше уже применённого;
 * финальный статус не перезаписывается.
 */
@Component
public class FactApplier {
    public enum Outcome {
        /** Состояние применено. */
        APPLIED,
        /** Состояние не новее уже известного. */
        STALE,
        /** Состояние новее итога задания и противоречит ему: не применено, показано оператору. */
        CONFLICT
    }

    private final TaskRepository tasks;
    private final DeliveryRepository deliveries;
    private final History history;
    private final ProblemService problems;
    private final AppProperties props;

    public FactApplier(TaskRepository tasks, DeliveryRepository deliveries, History history,
                       ProblemService problems, AppProperties props) {
        this.tasks = tasks;
        this.deliveries = deliveries;
        this.history = history;
        this.problems = problems;
        this.props = props;
    }

    /** Вызывается внутри транзакции, в которой строка задания уже заблокирована. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Outcome apply(Task task, Snapshot s, String source) {
        if (s.seq() <= task.externalSeq()) {
            return Outcome.STALE;
        }
        TaskStatus old = task.status();
        if (old.isFinal()) {
            // финальный статус не перезаписывается; но если внешняя система сообщает состояние,
            // которое ему противоречит, расхождение не должно пропасть — его увидит оператор
            // номер состояния запоминается: то же состояние, пришедшее повторно, расхождением уже не считается
            tasks.noteSeenSeq(task.id(), s.seq());
            if (expected(s.state()) != old) {
                problems.open(ProblemKind.FACT_CONFLICT, task.id(), "Задание завершено со статусом «" + old.label()
                        + "», а внешняя система сообщает состояние «" + s.stateLabel() + "» (№ " + s.seq() + ", "
                        + source + "). Статус не изменён.");
                history.technical(task.id(), History.EXTERNAL, "FACT_CONFLICT", "Состояние № " + s.seq() + " («"
                        + s.stateLabel() + "») противоречит итогу «" + old.label() + "»: не применено, показано оператору.");
                return Outcome.CONFLICT;
            }
            return Outcome.STALE;
        }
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
                message = "Внешняя система не исполнила задание: " + s.reasonPlain() + ".";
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
        tasks.applyFact(task.id(), next, s.seq(), props.reconcile().resultOverdueAfter().toMillis() / 1000.0,
                s.reasonCategory(), s.reasonCode(), s.reasonMessage(), cancelNote);
        history.add(task.id(), History.EXTERNAL, "FACT_" + s.state(), message);
        history.technical(task.id(), History.SYSTEM, "FACT_SOURCE",
                "Состояние № " + s.seq() + " («" + s.stateLabel() + "»"
                        + (s.reasonCode() == null ? "" : ", код причины " + s.reasonCode()) + ") получено: "
                        + source + ".");

        // исходящее действие больше не нужно: получение подтверждено либо исход окончательный
        if (next.isFinal()) {
            deliveries.done(task.id());
        } else {
            deliveries.doneIfSubmit(task.id());
        }

        problems.closeResolved(task.id(), "Получены сведения внешней системы: операция " + s.stateLabel(),
                ProblemKind.DELIVERY_STALLED, ProblemKind.UNKNOWN_OUTCOME, ProblemKind.TECHNICAL_REJECTION);
        if (next.isFinal()) {
            problems.closeAllSelfClosing(task.id(), "Получен окончательный исход: " + next.label());
            if (next == TaskStatus.NOT_EXECUTED && !"CONTENT".equals(s.reasonCategory())) {
                problems.open(ProblemKind.TECHNICAL_FAILURE_INFO, task.id(),
                        "Причина неисполнения техническая: " + s.reasonText());
            }
        }
        return Outcome.APPLIED;
    }

    private static TaskStatus expected(String state) {
        return switch (state) {
            case "COMPLETED" -> TaskStatus.COMPLETED;
            case "FAILED" -> TaskStatus.NOT_EXECUTED;
            case "CANCELLED" -> TaskStatus.CANCELLED;
            default -> null;
        };
    }
}
