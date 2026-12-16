package ru.exchange.app.ops;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Проблемы заданий и журнал действий над ними. */
@Repository
public class ProblemRepository {
    public record Opened(long id, boolean created) {
    }

    public record Row(long id, ProblemKind kind, String state, UUID taskId, Long taskNumber, String taskStatus,
                      int taskAttempts,
                      Long inboundId, String inboundRaw, String details, OffsetDateTime openedAt,
                      OffsetDateTime deferredAt, String deferredBy, String deferReason, Long deferredIncidentId,
                      OffsetDateTime closedAt, String closedBy, String closeNote) {
    }

    private final JdbcClient jdbc;

    public ProblemRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Открывает проблему по заданию; если такая уже открыта или отложена — обновляет подробности. */
    public Opened openForTask(ProblemKind kind, UUID taskId, String details) {
        return jdbc.sql("""
                        insert into problem (kind, state, task_id, details) values (?, 'CURRENT', ?, ?)
                        on conflict (task_id, kind) where state <> 'CLOSED' and task_id is not null
                        do update set details = excluded.details
                        returning id, (xmax = 0) as inserted
                        """)
                .params(kind.name(), taskId, details)
                .query((rs, n) -> new Opened(rs.getLong("id"), rs.getBoolean("inserted"))).single();
    }

    public long openForMessage(long inboundId, String details) {
        return jdbc.sql("""
                        insert into problem (kind, state, inbound_id, details)
                        values ('UNPROCESSED_MESSAGE', 'CURRENT', ?, ?) returning id
                        """)
                .params(inboundId, details).query(Long.class).single();
    }

    /** Закрывает незакрытые проблемы задания указанного вида, из любой очереди. */
    public List<Long> closeOpen(UUID taskId, ProblemKind kind, String by, String note) {
        return jdbc.sql("""
                        update problem set state = 'CLOSED', closed_at = now(), closed_by = ?, close_note = ?
                        where task_id = ? and kind = ? and state <> 'CLOSED' returning id
                        """)
                .params(by, note, taskId, kind.name()).query(Long.class).list();
    }

    public boolean defer(long id, String actor, String reason, Long incidentId) {
        return jdbc.sql("""
                        update problem set state = 'DEFERRED', deferred_at = now(), deferred_by = ?,
                               defer_reason = ?, deferred_incident_id = ?
                        where id = ? and state = 'CURRENT'
                        """)
                .params(actor, reason, incidentId, id).update() > 0;
    }

    public boolean returnToCurrent(long id) {
        return jdbc.sql("""
                        update problem set state = 'CURRENT', deferred_incident_id = null
                        where id = ? and state = 'DEFERRED'
                        """)
                .param(id).update() > 0;
    }

    /** Возвращает в текущие проблемы, отложенные во время указанного сбоя канала. */
    public List<Long> returnDeferredDuring(long incidentId) {
        return jdbc.sql("""
                        update problem set state = 'CURRENT', deferred_incident_id = null
                        where state = 'DEFERRED' and deferred_incident_id = ? returning id
                        """)
                .param(incidentId).query(Long.class).list();
    }

    public Optional<ProblemKind> lockOpenKind(long id) {
        return jdbc.sql("select kind from problem where id = ? and state <> 'CLOSED' for update")
                .param(id).query(String.class).optional().map(ProblemKind::valueOf);
    }

    public void close(long id, String actor, String note) {
        jdbc.sql("update problem set state = 'CLOSED', closed_at = now(), closed_by = ?, close_note = ? where id = ?")
                .params(actor, note, id).update();
    }

    public Optional<UUID> taskOf(long id) {
        return jdbc.sql("select task_id from problem where id = ? and task_id is not null")
                .param(id).query(UUID.class).optional();
    }

    public long count(String state) {
        return jdbc.sql("select count(*) from problem where state = ?").param(state).query(Long.class).single();
    }

    public List<Row> list(String state, int limit) {
        return jdbc.sql("""
                        select p.*, t.number as task_number, t.status as task_status,
                               coalesce(d.attempts, 0) as task_attempts, left(m.raw, 2000) as inbound_raw
                        from problem p
                        left join task t on t.id = p.task_id
                        left join delivery d on d.task_id = p.task_id
                        left join inbound_message m on m.id = p.inbound_id
                        where p.state = ?
                        order by case when p.state = 'CLOSED' then p.closed_at end desc nulls last, p.opened_at
                        limit ?
                        """)
                .params(state, limit)
                .query((rs, n) -> new Row(rs.getLong("id"), ProblemKind.valueOf(rs.getString("kind")),
                        rs.getString("state"), rs.getObject("task_id", UUID.class),
                        (Long) rs.getObject("task_number"), rs.getString("task_status"),
                        rs.getInt("task_attempts"), (Long) rs.getObject("inbound_id"), rs.getString("inbound_raw"), rs.getString("details"),
                        rs.getObject("opened_at", OffsetDateTime.class),
                        rs.getObject("deferred_at", OffsetDateTime.class), rs.getString("deferred_by"),
                        rs.getString("defer_reason"), (Long) rs.getObject("deferred_incident_id"),
                        rs.getObject("closed_at", OffsetDateTime.class), rs.getString("closed_by"),
                        rs.getString("close_note")))
                .list();
    }

    public void addLog(long problemId, String actor, String action, String note) {
        jdbc.sql("insert into problem_log (problem_id, actor, action, note) values (?, ?, ?, ?)")
                .params(problemId, actor, action, note == null ? "" : note).update();
    }

    public List<Map<String, Object>> log(long problemId) {
        return jdbc.sql("select at, actor, action, note from problem_log where problem_id = ? order by id")
                .param(problemId).query().listOfRows();
    }
}
