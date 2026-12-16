package ru.exchange.app.ops;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.exchange.app.common.ApiException;
import ru.exchange.app.task.History;

/** Проблемы заданий: очереди оператора «Текущие» и «Отложенные» (D06). */
@Service
public class ProblemService {
    private final JdbcClient jdbc;
    private final History history;

    public ProblemService(JdbcClient jdbc, History history) {
        this.jdbc = jdbc;
        this.history = history;
    }

    /** Открывает проблему по заданию; если такая уже открыта или отложена — обновляет подробности. */
    @Transactional
    public void open(ProblemKind kind, UUID taskId, String details) {
        var created = jdbc.sql("""
                        insert into problem (kind, state, task_id, details) values (?, 'CURRENT', ?, ?)
                        on conflict (task_id, kind) where state <> 'CLOSED' and task_id is not null
                        do update set details = excluded.details
                        returning id, (xmax = 0) as inserted
                        """)
                .params(kind.name(), taskId, details)
                .query((rs, n) -> new Object[] {rs.getLong("id"), rs.getBoolean("inserted")})
                .single();
        if ((Boolean) created[1]) {
            log((Long) created[0], History.SYSTEM, "OPENED", details);
            history.technical(taskId, History.SYSTEM, "PROBLEM_OPENED", "Проблема: " + kind.label() + ". " + details);
        }
    }

    @Transactional
    public void openForMessage(long inboundId, String details) {
        long id = jdbc.sql("""
                        insert into problem (kind, state, inbound_id, details)
                        values ('UNPROCESSED_MESSAGE', 'CURRENT', ?, ?) returning id
                        """)
                .params(inboundId, details)
                .query(Long.class).single();
        log(id, History.SYSTEM, "OPENED", details);
    }

    /** Причина исчезла — проблема закрывается сама, из любой очереди. */
    @Transactional
    public void closeResolved(UUID taskId, String note, ProblemKind... kinds) {
        for (ProblemKind kind : kinds) {
            List<Long> ids = jdbc.sql("""
                            update problem set state = 'CLOSED', closed_at = now(), closed_by = ?, close_note = ?
                            where task_id = ? and kind = ? and state <> 'CLOSED' returning id
                            """)
                    .params(History.SYSTEM, note, taskId, kind.name())
                    .query(Long.class).list();
            for (Long id : ids) {
                log(id, History.SYSTEM, "CLOSED", note);
                history.technical(taskId, History.SYSTEM, "PROBLEM_CLOSED",
                        "Проблема закрыта: " + kind.label() + ". " + note);
            }
        }
    }

    @Transactional
    public void defer(long id, String actor, String reason) {
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("Укажите причину, по которой проблема откладывается");
        }
        // если идёт сбой канала, запоминаем его: после восстановления проблема вернётся сама
        Long incident = jdbc.sql("select incident_id from channel_state where id = 1 and state = 'BLOCKED'")
                .query(Long.class).optional().orElse(null);
        int n = jdbc.sql("""
                        update problem set state = 'DEFERRED', deferred_at = now(), deferred_by = ?,
                               defer_reason = ?, deferred_incident_id = ?
                        where id = ? and state = 'CURRENT'
                        """)
                .params(actor, reason.trim(), incident, id)
                .update();
        if (n == 0) {
            throw ApiException.conflict("Проблема уже отложена или закрыта");
        }
        log(id, actor, "DEFERRED", reason.trim());
        taskOf(id).ifPresent(t -> history.technical(t, actor, "PROBLEM_DEFERRED",
                "Проблема отложена оператором. Причина: " + reason.trim()));
    }

    @Transactional
    public void returnToQueue(long id, String actor, String note) {
        int n = jdbc.sql("""
                        update problem set state = 'CURRENT', deferred_incident_id = null
                        where id = ? and state = 'DEFERRED'
                        """)
                .param(id).update();
        if (n == 0) {
            throw ApiException.conflict("Проблема не находится в отложенных");
        }
        log(id, actor, "RETURNED", note);
        taskOf(id).ifPresent(t -> history.technical(t, actor, "PROBLEM_RETURNED",
                "Проблема возвращена в текущие. " + note));
    }

    /** Ручное закрытие — только для проблем, которые не закрываются сами. */
    @Transactional
    public void closeByOperator(long id, String actor, String note) {
        String kind = jdbc.sql("select kind from problem where id = ? and state <> 'CLOSED' for update")
                .param(id).query(String.class).optional()
                .orElseThrow(() -> ApiException.conflict("Проблема уже закрыта"));
        if (ProblemKind.valueOf(kind).closesItself() || ProblemKind.valueOf(kind) == ProblemKind.TECHNICAL_REJECTION) {
            throw ApiException.conflict("Эта проблема закрывается, когда исчезает её причина");
        }
        String text = note == null || note.isBlank() ? "Разобрано оператором" : note.trim();
        jdbc.sql("update problem set state = 'CLOSED', closed_at = now(), closed_by = ?, close_note = ? where id = ?")
                .params(actor, text, id).update();
        log(id, actor, "CLOSED", text);
        taskOf(id).ifPresent(t -> history.technical(t, actor, "PROBLEM_CLOSED", "Проблема закрыта оператором. " + text));
    }

    /** После восстановления канала: отложенные во время сбоя и не закрывшиеся сами возвращаются в текущие. */
    @Transactional
    public int returnDeferredAfterIncident(long incidentId) {
        List<Long> ids = jdbc.sql("""
                        update problem set state = 'CURRENT', deferred_incident_id = null
                        where state = 'DEFERRED' and deferred_incident_id = ? returning id
                        """)
                .param(incidentId).query(Long.class).list();
        String note = "Возвращена автоматически после восстановления канала (сбой № " + incidentId + ")";
        for (Long id : ids) {
            log(id, History.SYSTEM, "RETURNED", note);
            taskOf(id).ifPresent(t -> history.technical(t, History.SYSTEM, "PROBLEM_RETURNED", "Проблема: " + note));
        }
        return ids.size();
    }

    public record ProblemView(long id, String kind, String kindLabel, boolean closesItself, String state,
                              UUID taskId, Long taskNumber, String taskStatus, String taskStatusLabel,
                              Long inboundId, String inboundRaw, String details, OffsetDateTime openedAt,
                              OffsetDateTime deferredAt, String deferredBy, String deferReason,
                              Long deferredIncidentId, OffsetDateTime closedAt, String closedBy,
                              String closeNote) {
    }

    public List<ProblemView> list(String state, int limit) {
        return jdbc.sql("""
                        select p.*, t.number as task_number, t.status as task_status,
                               left(m.raw, 2000) as inbound_raw
                        from problem p
                        left join task t on t.id = p.task_id
                        left join inbound_message m on m.id = p.inbound_id
                        where p.state = ?
                        order by case when p.state = 'CLOSED' then p.closed_at end desc nulls last, p.opened_at
                        limit ?
                        """)
                .params(state, limit)
                .query((rs, n) -> {
                    ProblemKind kind = ProblemKind.valueOf(rs.getString("kind"));
                    String ts = rs.getString("task_status");
                    return new ProblemView(rs.getLong("id"), kind.name(), kind.label(), kind.closesItself(),
                            rs.getString("state"), rs.getObject("task_id", UUID.class),
                            (Long) rs.getObject("task_number"), ts,
                            ts == null ? null : ru.exchange.app.task.TaskStatus.valueOf(ts).label(),
                            (Long) rs.getObject("inbound_id"), rs.getString("inbound_raw"),
                            rs.getString("details"), rs.getObject("opened_at", OffsetDateTime.class),
                            rs.getObject("deferred_at", OffsetDateTime.class), rs.getString("deferred_by"),
                            rs.getString("defer_reason"), (Long) rs.getObject("deferred_incident_id"),
                            rs.getObject("closed_at", OffsetDateTime.class), rs.getString("closed_by"),
                            rs.getString("close_note"));
                })
                .list();
    }

    public Map<String, Long> counts() {
        long current = jdbc.sql("select count(*) from problem where state = 'CURRENT'").query(Long.class).single();
        long deferred = jdbc.sql("select count(*) from problem where state = 'DEFERRED'").query(Long.class).single();
        return Map.of("current", current, "deferred", deferred);
    }

    public List<Map<String, Object>> log(long problemId) {
        return jdbc.sql("select at, actor, action, note from problem_log where problem_id = ? order by id")
                .param(problemId).query().listOfRows();
    }

    private java.util.Optional<UUID> taskOf(long problemId) {
        return jdbc.sql("select task_id from problem where id = ? and task_id is not null")
                .param(problemId).query(UUID.class).optional();
    }

    private void log(long problemId, String actor, String action, String note) {
        jdbc.sql("insert into problem_log (problem_id, actor, action, note) values (?, ?, ?, ?)")
                .params(problemId, actor, action, note == null ? "" : note)
                .update();
    }
}
