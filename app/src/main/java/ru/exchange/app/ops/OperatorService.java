package ru.exchange.app.ops;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.exchange.app.auth.CurrentUser;
import ru.exchange.app.common.ApiException;
import ru.exchange.app.exchange.ChannelService;
import ru.exchange.app.exchange.DeliveryRepository;
import ru.exchange.app.task.History;
import ru.exchange.app.task.TaskRepository;
import ru.exchange.app.task.TaskStatus;

/** Действия оператора над заданиями. Оператор управляет обменом, но не содержанием задания. */
@Service
public class OperatorService {
    private final TaskRepository tasks;
    private final DeliveryRepository deliveries;
    private final History history;
    private final ProblemService problems;
    private final ChannelService channel;

    public OperatorService(TaskRepository tasks, DeliveryRepository deliveries, History history,
                           ProblemService problems, ChannelService channel) {
        this.tasks = tasks;
        this.deliveries = deliveries;
        this.history = history;
        this.problems = problems;
        this.channel = channel;
    }

    /** Повторная отправка после технического отказа: то же задание, тот же идентификатор операции. */
    @Transactional
    public void resend(CurrentUser user, UUID taskId) {
        if (tasks.lock(taskId).status() != TaskStatus.OPERATOR_REVIEW) {
            throw ApiException.conflict("Повторно отправить можно только задание, которое разбирается оператором");
        }
        tasks.setStatus(taskId, TaskStatus.SENDING);
        deliveries.requeueSubmit(taskId);
        history.add(taskId, user.login(), "RESEND", "Оператор отправил задание повторно.");
    }

    /** Ручной повтор без ожидания паузы — для задания, которое ещё не принято внешней системой. */
    @Transactional
    public void sendNow(CurrentUser user, UUID taskId) {
        tasks.lock(taskId);
        if (channel.isBlocked()) {
            throw ApiException.conflict("Действует сбой канала: отправка возобновится после его устранения");
        }
        if (!deliveries.makeDueNow(taskId)) {
            throw ApiException.conflict("У задания нет ожидающей отправки: оно уже принято внешней системой "
                    + "или завершено");
        }
        history.technical(taskId, user.login(), "SEND_NOW", "Оператор запросил немедленную попытку отправки.");
    }

    /** При разборе выяснилось, что дело в данных: задание передаётся инициатору как отклонённое. */
    @Transactional
    public void handOver(CurrentUser user, UUID taskId, String note) {
        if (note == null || note.isBlank()) {
            throw ApiException.badRequest("Укажите пояснение для инициатора");
        }
        if (tasks.lock(taskId).status() != TaskStatus.OPERATOR_REVIEW) {
            throw ApiException.conflict("Передать инициатору можно только задание, которое разбирается оператором");
        }
        tasks.finish(taskId, TaskStatus.REJECTED, "CONTENT", "OPERATOR_HANDOVER", note.trim());
        deliveries.done(taskId);
        history.add(taskId, user.login(), "HANDED_OVER",
                "Оператор передал задание инициатору: внешняя система его не принимает. Пояснение: " + note.trim());
        problems.closeResolved(taskId, "Задание передано инициатору", ProblemKind.TECHNICAL_REJECTION);
    }

    /**
     * Оператор считает, что отказ вызван не заданием, а каналом: задание возвращается в очередь отправки.
     * Возвращает текст для записи о сбое; сам сбой открывается вызывающим кодом после фиксации транзакции.
     */
    @Transactional
    public String returnToQueueForChannel(CurrentUser user, UUID taskId, String note) {
        if (tasks.lock(taskId).status() != TaskStatus.OPERATOR_REVIEW) {
            throw ApiException.conflict("Действие доступно только для задания, которое разбирается оператором");
        }
        String last = deliveries.lastError(taskId);
        tasks.setStatus(taskId, TaskStatus.SENDING);
        deliveries.requeueSubmit(taskId);
        problems.closeResolved(taskId, "Оператор определил, что причина — сбой канала",
                ProblemKind.TECHNICAL_REJECTION);
        history.add(taskId, user.login(), "ESCALATED",
                "Оператор определил, что причина — сбой канала. Задание будет отправлено после восстановления.");
        return "Открыт оператором" + (note == null || note.isBlank() ? "" : ": " + note.trim())
                + (last.isBlank() ? "" : ". Исходная ошибка — " + last);
    }
}
