package ru.exchange.app.ops;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import ru.exchange.app.auth.CurrentUser;
import ru.exchange.app.common.ApiException;
import ru.exchange.app.exchange.ChannelService;
import ru.exchange.app.exchange.DeliveryRepository;
import ru.exchange.app.exchange.DeliveryWorker;
import ru.exchange.app.exchange.Reply;
import ru.exchange.app.task.History;
import ru.exchange.app.task.Task;
import ru.exchange.app.task.TaskRepository;
import ru.exchange.app.task.TaskStatus;

/**
 * Действия оператора над заданиями. Оператор управляет обменом, но не содержанием задания.
 * Каждое изменение задания выполняется в транзакции под блокировкой его строки.
 */
@Service
public class OperatorService {
    private final TaskRepository tasks;
    private final DeliveryRepository deliveries;
    private final DeliveryWorker worker;
    private final History history;
    private final ProblemService problems;
    private final ChannelService channel;
    private final TransactionTemplate tx;

    public OperatorService(TaskRepository tasks, DeliveryRepository deliveries, DeliveryWorker worker,
                           History history, ProblemService problems, ChannelService channel,
                           TransactionTemplate tx) {
        this.tasks = tasks;
        this.deliveries = deliveries;
        this.worker = worker;
        this.history = history;
        this.problems = problems;
        this.channel = channel;
        this.tx = tx;
    }

    private Task lockUnderReview(UUID taskId, String refusal) {
        Task task = tasks.tryLock(taskId).orElseThrow(() -> ApiException.notFound("Задание не найдено"));
        if (task.status() != TaskStatus.OPERATOR_REVIEW) {
            throw ApiException.conflict(refusal);
        }
        return task;
    }

    private void requireExists(UUID taskId) {
        if (tasks.find(taskId).isEmpty()) {
            throw ApiException.notFound("Задание не найдено");
        }
    }

    /** Повторная отправка после технического отказа: то же задание, тот же идентификатор операции. */
    public void resend(CurrentUser user, UUID taskId) {
        tx.executeWithoutResult(s -> {
            lockUnderReview(taskId, "Повторно отправить можно только задание, которое разбирается оператором");
            tasks.setStatus(taskId, TaskStatus.SENDING);
            deliveries.requeueSubmit(taskId);
            history.add(taskId, user.login(), "RESEND", "Оператор отправил задание повторно.");
            // оператор принял решение по проблеме; если отказ повторится, она откроется заново
            problems.closeResolved(taskId, "Оператор отправил задание повторно", ProblemKind.TECHNICAL_REJECTION);
        });
    }

    /** Ручной повтор без ожидания паузы — для задания, которое ещё не принято внешней системой. */
    public void sendNow(CurrentUser user, UUID taskId) {
        tx.executeWithoutResult(s -> {
            tasks.tryLock(taskId).orElseThrow(() -> ApiException.notFound("Задание не найдено"));
            if (channel.isBlocked()) {
                throw ApiException.conflict("Действует сбой канала: отправка возобновится после его устранения");
            }
            if (!deliveries.makeDueNow(taskId)) {
                throw ApiException.conflict("У задания нет ожидающей отправки: оно уже принято внешней системой "
                        + "или завершено");
            }
            history.technical(taskId, user.login(), "SEND_NOW", "Оператор запросил немедленную попытку отправки.");
        });
    }

    /**
     * При разборе выяснилось, что дело в данных: задание передаётся инициатору как отклонённое.
     * Перед этим состояние операции запрашивается у внешней системы: отклонить можно только задание,
     * которого она не знает. Иначе инициатор повторил бы поручение, которое уже принято или исполнено.
     */
    public void handOver(CurrentUser user, UUID taskId, String note) {
        if (note == null || note.isBlank()) {
            throw ApiException.badRequest("Укажите пояснение для инициатора");
        }
        requireExists(taskId);
        Reply state = worker.statusCheck(taskId, "MANUAL");
        if (state.kind() == Reply.Kind.OK) {
            throw ApiException.conflict("Внешняя система знает эту операцию (состояние " + state.snapshot().state()
                    + "): её сведения применены, передавать задание инициатору нельзя");
        }
        if (state.kind() != Reply.Kind.UNKNOWN_OPERATION) {
            throw ApiException.conflict("Не удалось проверить состояние операции во внешней системе — "
                    + state.describe() + ". Повторите позже");
        }
        tx.executeWithoutResult(s -> {
            lockUnderReview(taskId, "Передать инициатору можно только задание, которое разбирается оператором");
            tasks.finish(taskId, TaskStatus.REJECTED, "CONTENT", "OPERATOR_HANDOVER", note.trim());
            deliveries.done(taskId);
            history.add(taskId, user.login(), "HANDED_OVER", "Оператор передал задание инициатору: внешняя система "
                    + "его не принимает. Пояснение: " + note.trim());
            problems.closeAllSelfClosing(taskId, "Задание передано инициатору");
        });
    }

    /**
     * Оператор считает, что отказ вызван не заданием, а каналом. Сначала открывается сбой канала
     * (отправка приостанавливается), затем задание возвращается в очередь — в таком порядке оно
     * не успеет уйти и снова получить отказ.
     */
    public void escalateToChannel(CurrentUser user, UUID taskId, String note) {
        Task task = tasks.find(taskId).orElseThrow(() -> ApiException.notFound("Задание не найдено"));
        if (task.status() != TaskStatus.OPERATOR_REVIEW) {
            throw ApiException.conflict("Действие доступно только для задания, которое разбирается оператором");
        }
        String last = deliveries.lastError(taskId);
        channel.open(ChannelService.IncidentKind.CONTRACT, null,
                "Открыт оператором" + (note == null || note.isBlank() ? "" : ": " + note.trim())
                        + (last.isBlank() ? "" : ". Исходная ошибка — " + last), taskId, user.login());
        tx.executeWithoutResult(s -> {
            lockUnderReview(taskId, "Действие доступно только для задания, которое разбирается оператором");
            tasks.setStatus(taskId, TaskStatus.SENDING);
            deliveries.requeueSubmit(taskId);
            problems.closeResolved(taskId, "Оператор определил, что причина — сбой канала",
                    ProblemKind.TECHNICAL_REJECTION);
            history.add(taskId, user.login(), "ESCALATED", "Оператор определил, что причина — сбой канала. "
                    + "Задание будет отправлено после восстановления.");
        });
    }
}
