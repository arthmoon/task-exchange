package ru.exchange.app.exchange;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.exchange.app.common.ApiException;
import ru.exchange.app.config.AppProperties;
import ru.exchange.app.ops.ProblemService;
import ru.exchange.app.task.History;

/**
 * Состояние канала обмена. Сбой канала — общая проблема, не зависящая от содержания задания:
 * заводится одна запись, отправка приостанавливается, задания ждут (D05).
 */
@Service
public class ChannelService {
    private static final Logger log = LoggerFactory.getLogger(ChannelService.class);

    public enum IncidentKind {
        ACCESS("Нет доступа к внешней системе"),
        CONTRACT("Не сходится контракт обмена"),
        UNAVAILABLE("Внешняя система недоступна");

        private final String label;

        IncidentKind(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    private final JdbcClient jdbc;
    private final AppProperties props;
    private final ProblemService problems;

    public ChannelService(JdbcClient jdbc, AppProperties props, ProblemService problems) {
        this.jdbc = jdbc;
        this.props = props;
        this.problems = problems;
    }

    public boolean isBlocked() {
        return "BLOCKED".equals(jdbc.sql("select state from channel_state where id = 1").query(String.class).single());
    }

    /** Внешняя система ответила осмысленно — счётчик подряд идущих неудач сбрасывается. */
    public void recordSuccess() {
        jdbc.sql("update channel_state set consecutive_failures = 0 where id = 1 and consecutive_failures <> 0")
                .update();
    }

    /** Временная неудача. Если их набралось подряд больше порога — открывается сбой «недоступность». */
    @Transactional
    public void recordTemporaryFailure(UUID taskId, String error) {
        var row = jdbc.sql("""
                        update channel_state set consecutive_failures = consecutive_failures + 1
                        where id = 1 returning consecutive_failures, state
                        """)
                .query((rs, n) -> new Object[] {rs.getInt(1), rs.getString(2)}).single();
        if ((Integer) row[0] >= props.channel().unavailableAfterFailures() && "OPEN".equals(row[1])) {
            open(IncidentKind.UNAVAILABLE, null, error, taskId, History.SYSTEM);
        }
    }

    /** Открывает сбой канала; если сбой уже идёт — только обновляет последнюю ошибку. */
    @Transactional
    public void open(IncidentKind kind, Integer httpStatus, String error, UUID triggerTaskId, String by) {
        String state = jdbc.sql("select state from channel_state where id = 1 for update")
                .query(String.class).single();
        if ("BLOCKED".equals(state)) {
            jdbc.sql("update channel_incident set last_error = ? where closed_at is null").param(error).update();
            return;
        }
        int waiting = jdbc.sql("select count(*) from delivery where state = 'PENDING'").query(Integer.class).single();
        long id = jdbc.sql("""
                        insert into channel_incident (kind, opened_by, http_status, last_error, trigger_task_id,
                                                      waiting_at_open)
                        values (?, ?, ?, ?, ?, ?) returning id
                        """)
                .params(kind.name(), by, httpStatus, error, triggerTaskId, waiting)
                .query(Long.class).single();
        jdbc.sql("""
                        update channel_state set state = 'BLOCKED', incident_id = ?, updated_at = now(),
                               next_probe_at = now() + make_interval(secs => ?) where id = 1
                        """)
                .params(id, (double) props.channel().probeInterval().toMillis() / 1000).update();
        // в истории каждого ожидающего задания видно, что оно ждёт из-за сбоя канала
        jdbc.sql("""
                        insert into task_event (task_id, actor, type, message, public)
                        select task_id, ?, 'CHANNEL_BLOCKED', ?, true from delivery where state = 'PENDING'
                        """)
                .params(History.SYSTEM, "Отправка приостановлена: сбой канала № " + id + " — " + kind.label()
                        + ". Задание будет отправлено автоматически после восстановления.")
                .update();
        log.warn("Открыт сбой канала №{}: {} ({})", id, kind, error);
    }

    public record Incident(long id, String kind, String kindLabel, OffsetDateTime openedAt, String openedBy,
                           Integer httpStatus, String lastError, UUID triggerTaskId, int waitingAtOpen,
                           OffsetDateTime closedAt, String closedBy, String closeReason, Integer waitingAtClose,
                           OffsetDateTime deferredReturnedAt) {
    }

    public Optional<Incident> active() {
        return jdbc.sql("select * from channel_incident where closed_at is null").query(ChannelService::map).optional();
    }

    public List<Incident> journal(int limit) {
        return jdbc.sql("select * from channel_incident order by id desc limit ?").param(limit)
                .query(ChannelService::map).list();
    }

    public Map<String, Object> status() {
        var active = active();
        long waiting = jdbc.sql("select count(*) from delivery where state = 'PENDING'").query(Long.class).single();
        return active.<Map<String, Object>>map(i -> Map.of("state", "BLOCKED", "incident", i, "waiting", waiting))
                .orElseGet(() -> Map.of("state", "OPEN", "waiting", waiting));
    }

    /** Закрывает сбой и возобновляет отправку: накопившаяся очередь уходит сама. */
    @Transactional
    public void close(String by, String reason) {
        String state = jdbc.sql("select state from channel_state where id = 1 for update")
                .query(String.class).single();
        if (!"BLOCKED".equals(state)) {
            return;
        }
        int waiting = jdbc.sql("select count(*) from delivery where state = 'PENDING'").query(Integer.class).single();
        long id = jdbc.sql("""
                        update channel_incident set closed_at = now(), closed_by = ?, close_reason = ?,
                               waiting_at_close = ? where closed_at is null returning id
                        """)
                .params(by, reason, waiting).query(Long.class).single();
        jdbc.sql("""
                        update channel_state set state = 'OPEN', incident_id = null, consecutive_failures = 0,
                               next_probe_at = null, updated_at = now() where id = 1
                        """).update();
        jdbc.sql("""
                        insert into task_event (task_id, actor, type, message, public)
                        select task_id, ?, 'CHANNEL_RESUMED', ?, true from delivery where state = 'PENDING'
                        """)
                .params(History.SYSTEM, "Канал восстановлен (сбой № " + id + "), отправка возобновлена.")
                .update();
        jdbc.sql("update delivery set next_attempt_at = now(), locked_until = null where state = 'PENDING'").update();
        log.info("Сбой канала №{} закрыт: {}", id, reason);
    }

    /** Оператор сообщает, что причина устранена: проверяем канал пробным обращением. */
    public void resume(ExternalClient client, String by) {
        var incident = active().orElseThrow(() -> ApiException.conflict("Канал уже работает"));
        Reply reply = client.ping();
        if (reply.kind() == Reply.Kind.OK) {
            close(by, "Возобновлён оператором, пробное обращение прошло");
            return;
        }
        jdbc.sql("update channel_incident set last_error = ? where id = ?")
                .params("Пробное обращение не прошло — " + reply.describe(), incident.id()).update();
        throw ApiException.conflict("Канал не восстановлен: пробное обращение не прошло — " + reply.describe());
    }

    /** Недоступность восстанавливается сама: раз в интервал делаем пробное обращение. */
    public void probeIfDue(ExternalClient client) {
        var due = jdbc.sql("""
                        select i.id from channel_state s join channel_incident i on i.id = s.incident_id
                        where s.id = 1 and s.state = 'BLOCKED' and i.kind = 'UNAVAILABLE' and s.next_probe_at <= now()
                        """)
                .query(Long.class).optional();
        if (due.isEmpty()) {
            return;
        }
        Reply reply = client.ping();
        if (reply.kind() == Reply.Kind.OK) {
            close(History.SYSTEM, "Пробное обращение прошло, канал восстановлен автоматически");
        } else {
            jdbc.sql("""
                            update channel_state set next_probe_at = now() + make_interval(secs => ?)
                            where id = 1 and state = 'BLOCKED'
                            """)
                    .param((double) props.channel().probeInterval().toMillis() / 1000).update();
            jdbc.sql("update channel_incident set last_error = ? where id = ?")
                    .params(reply.describe(), due.get()).update();
        }
    }

    /** Возврат проблем, отложенных во время сбоя, после паузы на то, чтобы обмен догнал накопившееся (D06). */
    public void returnDeferredIfDue() {
        List<Long> ids = jdbc.sql("""
                        select id from channel_incident
                        where closed_at is not null and deferred_returned_at is null
                          and closed_at <= now() - make_interval(secs => ?)
                        """)
                .param((double) props.channel().returnDeferredAfter().toMillis() / 1000)
                .query(Long.class).list();
        for (Long id : ids) {
            int n = problems.returnDeferredAfterIncident(id);
            jdbc.sql("update channel_incident set deferred_returned_at = now() where id = ?").param(id).update();
            if (n > 0) {
                log.info("После сбоя канала №{} в текущие возвращено отложенных проблем: {}", id, n);
            }
        }
    }

    private static Incident map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        IncidentKind kind = IncidentKind.valueOf(rs.getString("kind"));
        return new Incident(rs.getLong("id"), kind.name(), kind.label(),
                rs.getObject("opened_at", OffsetDateTime.class), rs.getString("opened_by"),
                (Integer) rs.getObject("http_status"), rs.getString("last_error"),
                rs.getObject("trigger_task_id", UUID.class), rs.getInt("waiting_at_open"),
                rs.getObject("closed_at", OffsetDateTime.class), rs.getString("closed_by"),
                rs.getString("close_reason"), (Integer) rs.getObject("waiting_at_close"),
                rs.getObject("deferred_returned_at", OffsetDateTime.class));
    }
}
