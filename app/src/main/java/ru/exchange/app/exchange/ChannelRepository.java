package ru.exchange.app.exchange;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Состояние канала обмена (единственная строка) и журнал сбоев канала. */
@Repository
public class ChannelRepository {
    public record Incident(long id, String kind, String kindLabel, OffsetDateTime openedAt, String openedBy,
                           Integer httpStatus, String lastError, UUID triggerTaskId, int waitingAtOpen,
                           OffsetDateTime closedAt, String closedBy, String closeReason, Integer waitingAtClose,
                           OffsetDateTime deferredReturnedAt, Integer deferredReturned) {
    }

    public record Failures(int consecutive, boolean blocked) {
    }

    private final JdbcClient jdbc;

    public ChannelRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean isBlocked() {
        return "BLOCKED".equals(jdbc.sql("select state from channel_state where id = 1").query(String.class).single());
    }

    /** Блокирует строку состояния: открытие и закрытие сбоя выполняются строго по очереди. */
    public boolean lockAndCheckBlocked() {
        return "BLOCKED".equals(
                jdbc.sql("select state from channel_state where id = 1 for update").query(String.class).single());
    }

    public void resetFailures() {
        jdbc.sql("""
                        update channel_state set consecutive_failures = 0, last_success_at = now()
                        where id = 1 and consecutive_failures <> 0
                        """).update();
    }

    public Failures incrementFailures() {
        return jdbc.sql("""
                        update channel_state set consecutive_failures = consecutive_failures + 1
                        where id = 1 returning consecutive_failures, state
                        """)
                .query((rs, n) -> new Failures(rs.getInt(1), "BLOCKED".equals(rs.getString(2)))).single();
    }

    /**
     * Сколько разных заданий получили временную ошибку после последней удачной отправки.
     * Момент успеха обновляется только когда были неудачи: если их не было, считать нечего.
     */
    public int distinctFailingTasks() {
        return jdbc.sql("""
                        select count(distinct a.task_id) from delivery_attempt a, channel_state s
                        where s.id = 1 and a.outcome = 'TEMPORARY' and a.kind <> 'STATUS'
                          and a.started_at > s.last_success_at
                        """).query(Integer.class).single();
    }

    public long insertIncident(String kind, String openedBy, Integer httpStatus, String error, UUID triggerTaskId,
                               int waiting) {
        return jdbc.sql("""
                        insert into channel_incident (kind, opened_by, http_status, last_error, trigger_task_id,
                                                      waiting_at_open)
                        values (?, ?, ?, ?, ?, ?) returning id
                        """)
                .params(kind, openedBy, httpStatus, error, triggerTaskId, waiting).query(Long.class).single();
    }

    public void block(long incidentId, double probeAfterSeconds) {
        jdbc.sql("""
                        update channel_state set state = 'BLOCKED', incident_id = ?, updated_at = now(),
                               next_probe_at = now() + make_interval(secs => ?) where id = 1
                        """)
                .params(incidentId, probeAfterSeconds).update();
    }

    public void unblock() {
        jdbc.sql("""
                        update channel_state set state = 'OPEN', incident_id = null, consecutive_failures = 0,
                               last_success_at = now(), next_probe_at = null, updated_at = now() where id = 1
                        """).update();
    }

    public Optional<Long> closeActiveIncident(String by, String reason, int waiting) {
        return jdbc.sql("""
                        update channel_incident set closed_at = now(), closed_by = ?, close_reason = ?,
                               waiting_at_close = ? where closed_at is null returning id
                        """)
                .params(by, reason, waiting).query(Long.class).optional();
    }

    public void setActiveError(String error) {
        jdbc.sql("update channel_incident set last_error = ? where closed_at is null").param(error).update();
    }

    public Optional<Long> activeIncidentId() {
        return jdbc.sql("select incident_id from channel_state where id = 1 and state = 'BLOCKED'")
                .query(Long.class).optional();
    }

    public Optional<Incident> activeIncident() {
        return jdbc.sql("select * from channel_incident where closed_at is null").query(ChannelRepository::map).optional();
    }

    public List<Incident> journal(int limit) {
        return jdbc.sql("select * from channel_incident order by id desc limit ?").param(limit)
                .query(ChannelRepository::map).list();
    }

    /** Идёт ли сбой «недоступность», для которого настало время пробного обращения. */
    public boolean unavailableProbeDue() {
        return jdbc.sql("""
                        select count(*) from channel_state s join channel_incident i on i.id = s.incident_id
                        where s.id = 1 and s.state = 'BLOCKED' and i.kind = 'UNAVAILABLE' and s.next_probe_at <= now()
                        """)
                .query(Integer.class).single() > 0;
    }

    public void scheduleProbe(double afterSeconds) {
        jdbc.sql("""
                        update channel_state set next_probe_at = now() + make_interval(secs => ?)
                        where id = 1 and state = 'BLOCKED'
                        """)
                .param(afterSeconds).update();
    }

    /** Закрытые сбои, после которых отложенные проблемы ещё не возвращены, а пауза уже прошла. */
    public List<Long> closedAwaitingReturn(double pauseSeconds) {
        return jdbc.sql("""
                        select id from channel_incident
                        where closed_at is not null and deferred_returned_at is null
                          and closed_at <= now() - make_interval(secs => ?)
                        """)
                .param(pauseSeconds).query(Long.class).list();
    }

    public void markDeferredReturned(long incidentId, int returned) {
        jdbc.sql("update channel_incident set deferred_returned_at = now(), deferred_returned = ? where id = ?")
                .params(returned, incidentId).update();
    }

    private static Incident map(ResultSet rs, int n) throws SQLException {
        ChannelService.IncidentKind kind = ChannelService.IncidentKind.valueOf(rs.getString("kind"));
        return new Incident(rs.getLong("id"), kind.name(), kind.label(),
                rs.getObject("opened_at", OffsetDateTime.class), rs.getString("opened_by"),
                (Integer) rs.getObject("http_status"), rs.getString("last_error"),
                rs.getObject("trigger_task_id", UUID.class), rs.getInt("waiting_at_open"),
                rs.getObject("closed_at", OffsetDateTime.class), rs.getString("closed_by"),
                rs.getString("close_reason"), (Integer) rs.getObject("waiting_at_close"),
                rs.getObject("deferred_returned_at", OffsetDateTime.class),
                (Integer) rs.getObject("deferred_returned"));
    }
}
