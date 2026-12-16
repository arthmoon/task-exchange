package ru.exchange.app.exchange;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ru.exchange.app.config.AppProperties;
import ru.exchange.app.ops.ProblemKind;
import ru.exchange.app.ops.ProblemService;
import ru.exchange.app.task.History;
import ru.exchange.app.task.Task;
import ru.exchange.app.task.TaskRepository;
import ru.exchange.app.task.TaskStatus;

/** Сверка сведений двух систем (D07): состояние операции запрашивается у внешней системы и сравнивается с нашим. */
@Service
public class ReconcileService {
    private static final Logger log = LoggerFactory.getLogger(ReconcileService.class);

    public enum Verdict {
        /** Сведения совпадают. */
        MATCH,
        /** У внешней системы были более свежие сведения — применены. */
        FIXED,
        /** Расхождение, которое автоматически не устранить. */
        MISMATCH,
        /** Задание ещё не отправлялось. */
        NOT_SENT,
        /** Состояние получить не удалось. */
        UNAVAILABLE
    }

    public record Comparison(UUID taskId, long number, String statusBefore, String status, String statusLabel,
                             String externalState, Long externalSeq, Integer executionCount, Verdict verdict,
                             String message) {
    }

    private final TaskRepository tasks;
    private final DeliveryRepository deliveries;
    private final DeliveryWorker worker;
    private final ChannelService channel;
    private final ProblemService problems;
    private final History history;
    private final AppProperties props;

    public ReconcileService(TaskRepository tasks, DeliveryRepository deliveries, DeliveryWorker worker,
                            ChannelService channel, ProblemService problems, History history,
                            AppProperties props) {
        this.tasks = tasks;
        this.deliveries = deliveries;
        this.worker = worker;
        this.channel = channel;
        this.problems = problems;
        this.history = history;
        this.props = props;
    }

    public Comparison reconcile(UUID taskId, String trigger, String actor) {
        Task before = tasks.find(taskId).orElseThrow(() -> ru.exchange.app.common.ApiException.notFound(
                "Задание не найдено"));
        int sent = deliveries.countSent(taskId);
        if (sent == 0) {
            return new Comparison(taskId, before.number(), before.status().name(), before.status().name(),
                    before.status().label(), null, null, null, Verdict.NOT_SENT,
                    "Задание ещё не отправлялось во внешнюю систему");
        }
        Reply reply = worker.statusCheck(taskId, trigger);
        Task after = tasks.get(taskId);
        Comparison c = compare(before, after, reply);
        // автоматическая сверка идёт по расписанию: в историю попадает только то, что изменило картину,
        // иначе у долго исполняемого задания были бы сотни одинаковых записей
        boolean automatic = History.SYSTEM.equals(actor);
        if (!automatic || c.verdict() == Verdict.FIXED || c.verdict() == Verdict.MISMATCH) {
            history.technical(taskId, actor, "RECONCILE", "Сверка: " + c.message() + ".");
        }
        return c;
    }

    private Comparison compare(Task before, Task after, Reply reply) {
        String st = after.status().name();
        String label = after.status().label();
        if (reply.kind() == Reply.Kind.UNKNOWN_OPERATION) {
            boolean expected = switch (after.status()) {
                case SENDING, OPERATOR_REVIEW, REJECTED, CANCEL_REQUESTED -> true;
                default -> false;
            };
            return new Comparison(after.id(), after.number(), before.status().name(), st, label, "НЕТ ОПЕРАЦИИ", null,
                    null, expected ? Verdict.MATCH : Verdict.MISMATCH,
                    expected ? "во внешней системе операции нет, у нас она не считается принятой — расхождения нет"
                            : "у нас статус «" + label + "», а во внешней системе такой операции нет");
        }
        if (reply.kind() != Reply.Kind.OK) {
            return new Comparison(after.id(), after.number(), before.status().name(), st, label, null, null, null,
                    Verdict.UNAVAILABLE, "состояние получить не удалось — " + reply.describe());
        }
        Snapshot s = reply.snapshot();
        if (s.executionCount() > 1) {
            return new Comparison(after.id(), after.number(), before.status().name(), st, label, s.state(), s.seq(),
                    s.executionCount(), Verdict.MISMATCH,
                    "внешняя система сообщает об исполнении " + s.executionCount() + " раз");
        }
        boolean consistent = switch (s.state()) {
            case "RECEIVED" -> after.status() == TaskStatus.ACCEPTED || after.status() == TaskStatus.CANCEL_REQUESTED;
            case "COMPLETED" -> after.status() == TaskStatus.COMPLETED;
            case "FAILED" -> after.status() == TaskStatus.NOT_EXECUTED;
            case "CANCELLED" -> after.status() == TaskStatus.CANCELLED;
            default -> false;
        };
        Verdict v;
        String msg;
        if (!consistent) {
            v = Verdict.MISMATCH;
            msg = "у нас «" + label + "», во внешней системе операция " + s.stateLabel() + " — требуется разбор";
        } else if (before.status() != after.status() || before.externalSeq() != after.externalSeq()) {
            v = Verdict.FIXED;
            msg = "во внешней системе операция " + s.stateLabel() + ", у нас было «" + before.status().label()
                    + "» — недостающие сведения применены, теперь «" + label + "»";
        } else {
            v = Verdict.MATCH;
            msg = "во внешней системе операция " + s.stateLabel() + ", у нас «" + label + "» — расхождения нет";
        }
        return new Comparison(after.id(), after.number(), before.status().name(), st, label, s.state(), s.seq(),
                s.executionCount(), v, msg + "; исполнений во внешней системе: " + s.executionCount());
    }

    /** Массовая сверка незавершённых заданий, которые уже отправлялись. */
    public List<Comparison> reconcileUnfinished(String actor, int limit) {
        List<UUID> ids = tasks.unfinishedSent(limit);
        List<Comparison> result = new ArrayList<>();
        for (UUID id : ids) {
            result.add(reconcile(id, "RECONCILE", actor));
        }
        return result;
    }

    /** По заданиям, принятым в работу, но долго без результата, состояние запрашивается автоматически. */
    @Scheduled(fixedDelay = 2000)
    public void checkOverdue() {
        if (props.delivery().enabled()) {
            checkOverdueNow();
        }
    }

    public void checkOverdueNow() {
        if (channel.isBlocked()) {
            return;
        }
        List<UUID> ids = tasks.claimDueForReconcile(props.reconcile().interval().toMillis() / 1000.0, 50);
        for (UUID id : ids) {
            try {
                Comparison c = reconcile(id, "RECONCILE", History.SYSTEM);
                Task t = tasks.get(id);
                if (t.status() == TaskStatus.ACCEPTED) {
                    problems.open(ProblemKind.RESULT_OVERDUE, id,
                            "Задание принято в работу, но результата нет дольше ожидаемого. Последняя сверка: "
                                    + c.message());
                }
            } catch (Exception e) {
                log.error("Автоматическая сверка задания {} не удалась", id, e);
            }
        }
    }
}
