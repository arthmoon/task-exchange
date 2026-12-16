package ru.exchange.app.ops;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.exchange.app.auth.CurrentUser;
import ru.exchange.app.common.ApiException;
import ru.exchange.app.exchange.ChannelService;
import ru.exchange.app.exchange.FactApplier;
import ru.exchange.app.task.History;
import ru.exchange.app.task.Task;
import ru.exchange.app.task.TaskStatus;

/** Действия оператора над заданиями. Оператор управляет обменом, но не содержанием задания. */
@Service
public class OperatorService {
    private final JdbcClient jdbc;
    private final FactApplier facts;
    private final History history;
    private final ProblemService problems;
    private final ChannelService channel;

    public OperatorService(JdbcClient jdbc, FactApplier facts, History history, ProblemService problems,
                           ChannelService channel) {
        this.jdbc = jdbc;
        this.facts = facts;
        this.history = history;
        this.problems = problems;
        this.channel = channel;
    }

    /** Повторная отправка после технического отказа: то же задание, тот же идентификатор операции. */
    @Transactional
    public void resend(CurrentUser user, UUID taskId) {
        Task task = facts.lock(taskId);
        if (task.status() != TaskStatus.OPERATOR_REVIEW) {
            throw ApiException.conflict("Повторно отправить можно только задание, которое разбирается оператором");
        }
        jdbc.sql("update task set status = 'SENDING', updated_at = now() where id = ?").param(taskId).update();
        jdbc.sql("""
                        update delivery set state = 'PENDING', kind = 'SUBMIT', next_attempt_at = now(),
                               locked_until = null where task_id = ?
                        """).param(taskId).update();
        history.add(taskId, user.login(), "RESEND", "Оператор отправил задание повторно.");
    }

    /** Ручной повтор без ожидания паузы — для задания, которое ещё не принято внешней системой. */
    @Transactional
    public void sendNow(CurrentUser user, UUID taskId) {
        facts.lock(taskId);
        int n = jdbc.sql("""
                        update delivery set next_attempt_at = now() where task_id = ? and state = 'PENDING'
                        """).param(taskId).update();
        if (n == 0) {
            throw ApiException.conflict("У задания нет ожидающей отправки: оно уже принято внешней системой "
                    + "или завершено");
        }
        if (channel.isBlocked()) {
            throw ApiException.conflict("Действует сбой канала: отправка возобновится после его устранения");
        }
        history.technical(taskId, user.login(), "SEND_NOW", "Оператор запросил немедленную попытку отправки.");
    }

    /** При разборе выяснилось, что дело в данных: задание передаётся инициатору как отклонённое. */
    @Transactional
    public void handOver(CurrentUser user, UUID taskId, String note) {
        if (note == null || note.isBlank()) {
            throw ApiException.badRequest("Укажите пояснение для инициатора");
        }
        Task task = facts.lock(taskId);
        if (task.status() != TaskStatus.OPERATOR_REVIEW) {
            throw ApiException.conflict("Передать инициатору можно только задание, которое разбирается оператором");
        }
        jdbc.sql("""
                        update task set status = 'REJECTED', updated_at = now(), finished_at = now(),
                               next_reconcile_at = null, reason_category = 'CONTENT',
                               reason_code = 'OPERATOR_HANDOVER', reason_message = ? where id = ?
                        """).params(note.trim(), taskId).update();
        jdbc.sql("update delivery set state = 'DONE', locked_until = null where task_id = ?").param(taskId).update();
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
        Task task = facts.lock(taskId);
        if (task.status() != TaskStatus.OPERATOR_REVIEW) {
            throw ApiException.conflict("Действие доступно только для задания, которое разбирается оператором");
        }
        String last = jdbc.sql("select coalesce(last_error, '') from delivery where task_id = ?")
                .param(taskId).query(String.class).single();
        jdbc.sql("update task set status = 'SENDING', updated_at = now() where id = ?").param(taskId).update();
        jdbc.sql("""
                        update delivery set state = 'PENDING', kind = 'SUBMIT', next_attempt_at = now(),
                               locked_until = null where task_id = ?
                        """).param(taskId).update();
        problems.closeResolved(taskId, "Оператор определил, что причина — сбой канала",
                ProblemKind.TECHNICAL_REJECTION);
        history.add(taskId, user.login(), "ESCALATED",
                "Оператор определил, что причина — сбой канала. Задание будет отправлено после восстановления.");
        return "Открыт оператором" + (note == null || note.isBlank() ? "" : ": " + note.trim())
                + (last.isBlank() ? "" : ". Исходная ошибка — " + last);
    }
}
