package ru.exchange.app.task;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Доступ к таблице заданий. Вся работа с SQL по заданиям сосредоточена здесь. */
@Repository
public class TaskRepository {
    private final JdbcClient jdbc;

    public TaskRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Task get(UUID id) {
        return jdbc.sql("select " + Task.COLUMNS + " from task t where t.id = ?").param(id).query(Task::map).single();
    }

    public Optional<Task> find(UUID id) {
        return jdbc.sql("select " + Task.COLUMNS + " from task t where t.id = ?").param(id).query(Task::map)
                .optional();
    }

    public Optional<Task> findOwned(UUID id, long ownerId) {
        return jdbc.sql("select " + Task.COLUMNS + " from task t where t.id = ? and t.owner_id = ?")
                .params(id, ownerId).query(Task::map).optional();
    }

    /**
     * Блокирует строку задания до конца транзакции: все изменения одного задания идут строго по очереди.
     * NO KEY UPDATE: ключ задания не меняется, поэтому вставка связанных строк (история, проблемы)
     * другими транзакциями не ждёт эту блокировку.
     */
    public Task lock(UUID id) {
        return tryLock(id).orElseThrow();
    }

    /** То же, но для идентификатора, пришедшего извне: задания может не быть. */
    public Optional<Task> tryLock(UUID id) {
        return jdbc.sql("select " + Task.COLUMNS + " from task t where t.id = ? for no key update")
                .param(id).query(Task::map).optional();
    }

    public Optional<UUID> idByOperation(UUID operationId) {
        return jdbc.sql("select id from task where operation_id = ?").param(operationId).query(UUID.class).optional();
    }

    public UUID idByRequestKey(long ownerId, String requestKey) {
        return jdbc.sql("select id from task where owner_id = ? and request_key = ?")
                .params(ownerId, requestKey).query(UUID.class).single();
    }

    /**
     * Создаёт задание. Если задание с таким ключом запроса у владельца уже есть, ничего не создаёт
     * и возвращает пустое значение (D01).
     */
    public Optional<Long> insert(UUID id, long ownerId, String requestKey, UUID operationId, String kind,
                                 String recipient, BigDecimal amount, String comment, UUID retryOf) {
        return jdbc.sql("""
                        insert into task (id, owner_id, request_key, operation_id, kind, recipient, amount, comment,
                                          status, retry_of)
                        values (?, ?, ?, ?, ?, ?, ?, ?, 'SENDING', ?)
                        on conflict (owner_id, request_key) do nothing
                        returning number
                        """)
                .params(id, ownerId, requestKey, operationId, kind, recipient, amount, comment, retryOf)
                .query(Long.class).optional();
    }

    public void setStatus(UUID id, TaskStatus status) {
        jdbc.sql("update task set status = ?, updated_at = now() where id = ?").params(status.name(), id).update();
    }

    /** Запоминает номер состояния, которое учтено, но не применено (итог задания не меняется). */
    public void noteSeenSeq(UUID id, long seq) {
        jdbc.sql("update task set external_seq = ? where id = ? and external_seq < ?").params(seq, id, seq).update();
    }

    /** Записывает состояние, сообщённое внешней системой. */
    public void applyFact(UUID id, TaskStatus status, long seq, double reconcileAfterSeconds, String category,
                          String code, String message, String cancelNote) {
        boolean fin = status.isFinal();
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
                .params(status.name(), seq, fin, fin, reconcileAfterSeconds, fin ? category : null,
                        fin ? code : null, fin ? message : null, cancelNote, id)
                .update();
    }

    /** Завершает задание без сведений о состоянии операции: отклонено по содержанию или отменено до отправки. */
    public void finish(UUID id, TaskStatus status, String category, String code, String message) {
        jdbc.sql("""
                        update task set status = ?, updated_at = now(), finished_at = now(),
                               next_reconcile_at = null, reason_category = ?, reason_code = ?, reason_message = ?
                        where id = ?
                        """)
                .params(status.name(), category, code, message, id).update();
    }

    /** Задания, принятые в работу, по которым пора запросить состояние; срок следующей проверки сдвигается. */
    public List<UUID> claimDueForReconcile(double nextAfterSeconds, int limit) {
        return jdbc.sql("""
                        update task set next_reconcile_at = now() + make_interval(secs => ?)
                        where id in (select id from task
                                     where next_reconcile_at <= now() and status in ('ACCEPTED', 'CANCEL_REQUESTED')
                                     order by next_reconcile_at limit ? for update skip locked)
                        returning id
                        """)
                .params(nextAfterSeconds, limit).query(UUID.class).list();
    }

    /** Незавершённые задания, которые уже отправлялись во внешнюю систему. */
    public List<UUID> unfinishedSent(int limit) {
        return jdbc.sql("""
                        select t.id from task t
                        where t.status in ('SENDING', 'ACCEPTED', 'OPERATOR_REVIEW', 'CANCEL_REQUESTED')
                          and exists (select 1 from delivery_attempt a where a.task_id = t.id and a.kind <> 'STATUS')
                        order by t.created_at limit ?
                        """)
                .param(limit).query(UUID.class).list();
    }

    public Map<String, Long> countByStatus() {
        Map<String, Long> result = new LinkedHashMap<>();
        for (TaskStatus s : TaskStatus.values()) {
            result.put(s.name(), 0L);
        }
        jdbc.sql("select status, count(*) from task group by status")
                .query((rs, n) -> result.put(rs.getString(1), rs.getLong(2))).list();
        return result;
    }

    public long count() {
        return jdbc.sql("select count(*) from task").query(Long.class).single();
    }

    /** Условия выборки реестра. ownerId задан — выборка ограничена заданиями владельца. */
    public record Query(UUID id, Long ownerId, String status, String text, boolean attention,
                        boolean channelBlocked) {
    }

    public record Link(UUID id, long number, TaskStatus status) {
    }

    /** Строка реестра: задание вместе с владельцем, состоянием доставки и связанными заданиями. */
    public record Row(Task task, String ownerLogin, String ownerName, String deliveryKind, String deliveryState,
                      int attempts, OffsetDateTime nextAttemptAt, String lastError, Link origin,
                      List<Link> retriedBy) {
    }

    public long count(Query q) {
        List<Object> params = new ArrayList<>();
        String where = where(q, params);
        return jdbc.sql("select count(*) from task t join delivery d on d.task_id = t.id "
                        + "join app_user u on u.id = t.owner_id where " + where)
                .params(params).query(Long.class).single();
    }

    public List<Row> search(Query q, int limit, int offset) {
        List<Object> params = new ArrayList<>();
        String where = where(q, params);
        params.add(limit);
        params.add(offset);
        return jdbc.sql("select " + Task.COLUMNS + """
                        , u.login as owner_login, u.display_name as owner_name,
                          d.kind as d_kind, d.state as d_state, d.attempts as d_attempts,
                          d.next_attempt_at as d_next, d.last_error as d_error,
                          o.number as o_number, o.status as o_status,
                          (select string_agg(r.id || ':' || r.number || ':' || r.status, ',' order by r.number)
                           from task r where r.retry_of = t.id) as retried
                        from task t
                        join app_user u on u.id = t.owner_id
                        join delivery d on d.task_id = t.id
                        left join task o on o.id = t.retry_of
                        where\s""" + where + " order by t.created_at desc, t.number desc limit ? offset ?")
                .params(params)
                .query((rs, n) -> {
                    Task t = Task.map(rs, n);
                    Link origin = t.retryOf() == null ? null : new Link(t.retryOf(), rs.getLong("o_number"),
                            TaskStatus.valueOf(rs.getString("o_status")));
                    return new Row(t, rs.getString("owner_login"), rs.getString("owner_name"),
                            rs.getString("d_kind"), rs.getString("d_state"), rs.getInt("d_attempts"),
                            rs.getObject("d_next", OffsetDateTime.class), rs.getString("d_error"), origin,
                            links(rs.getString("retried")));
                })
                .list();
    }

    private static String where(Query q, List<Object> params) {
        StringBuilder where = new StringBuilder("true");
        if (q.id() != null) {
            where.append(" and t.id = ?");
            params.add(q.id());
        }
        if (q.ownerId() != null) {
            where.append(" and t.owner_id = ?");
            params.add(q.ownerId());
        }
        if (q.status() != null && !q.status().isBlank()) {
            // «Задерживается» — не хранимый статус: это «Отправляется» с неудачными попытками или при сбое канала
            if ("DELAYED".equals(q.status())) {
                where.append(" and t.status = 'SENDING' and (d.attempts > 0 or ?)");
                params.add(q.channelBlocked());
            } else if ("SENDING".equals(q.status())) {
                where.append(" and t.status = 'SENDING' and not (d.attempts > 0 or ?)");
                params.add(q.channelBlocked());
            } else {
                where.append(" and t.status = ?");
                params.add(q.status());
            }
        }
        if (q.text() != null && !q.text().isBlank()) {
            String text = q.text().trim();
            String like = "%" + text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            // оператор и наблюдатель ищут ещё по идентификатору операции (так задание находят по данным
            // внешней системы) и по инициатору; инициатору сведения об обмене поиском не раскрываются
            boolean staff = q.ownerId() == null;
            if (staff && text.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
                where.append(" and t.operation_id = ?");
                params.add(UUID.fromString(text));
            } else if (text.matches("\\d{1,18}")) {
                where.append(" and (t.number = ? or t.recipient ilike ?)");
                params.add(Long.parseLong(text));
                params.add(like);
            } else if (staff) {
                where.append(" and (t.recipient ilike ? or u.display_name ilike ? or u.login ilike ?)");
                params.add(like);
                params.add(like);
                params.add(like);
            } else {
                where.append(" and t.recipient ilike ?");
                params.add(like);
            }
        }
        if (q.attention()) {
            where.append(" and t.status in ('NOT_EXECUTED', 'REJECTED')"
                    + " and not exists (select 1 from task r where r.retry_of = t.id)");
        }
        return where.toString();
    }

    /** Разбирает список связанных заданий вида «идентификатор:номер:статус», собранный запросом. */
    private static List<Link> links(String packed) {
        List<Link> links = new ArrayList<>();
        if (packed != null && !packed.isEmpty()) {
            for (String item : packed.split(",")) {
                String[] parts = item.split(":");
                links.add(new Link(UUID.fromString(parts[0]), Long.parseLong(parts[1]),
                        TaskStatus.valueOf(parts[2])));
            }
        }
        return links;
    }

    /** Демонстрационное наполнение: завершённые задания с историей, распределённые по инициаторам. */
    public void seedFinished(int count) {
        jdbc.sql("""
                        with src as (
                            select g, gen_random_uuid() as id,
                                   (select id from app_user where role = 'INITIATOR'
                                    order by id offset (g % (select count(*) from app_user where role = 'INITIATOR'))
                                    limit 1) as owner,
                                   now() - make_interval(mins => (g * 7) % 40000) as created
                            from generate_series(1, ?) g),
                        ins as (
                            insert into task (id, owner_id, request_key, operation_id, kind, recipient, amount, comment,
                                              status, external_seq, accepted_at, finished_at, created_at, updated_at,
                                              reason_category, reason_code, reason_message)
                            select id, owner, 'seed-' || id, gen_random_uuid(),
                                   (array['PAYMENT', 'REPORT', 'RECONCILIATION', 'TRANSFER'])[1 + g % 4],
                                   'Контрагент ' || (1 + g % 300), round((100 + (g * 37) % 90000)::numeric, 2),
                                   'Демонстрационное задание',
                                   case when g % 20 = 0 then 'NOT_EXECUTED' when g % 33 = 0 then 'REJECTED'
                                        when g % 41 = 0 then 'CANCELLED' else 'COMPLETED' end,
                                   case when g % 33 = 0 then 0 else 2 end,
                                   created + interval '2 seconds', created + interval '30 seconds', created,
                                   created + interval '30 seconds',
                                   case when g % 20 = 0 or g % 33 = 0 then 'CONTENT' end,
                                   case when g % 20 = 0 then 'INSUFFICIENT_FUNDS' when g % 33 = 0 then 'INVALID_RECIPIENT' end,
                                   case when g % 20 = 0 then 'Недостаточно средств'
                                        when g % 33 = 0 then 'Получатель не найден' end
                            from src returning id, created_at as created),
                        del as (
                            insert into delivery (task_id, kind, state, attempts) select id, 'SUBMIT', 'DONE', 0 from ins)
                        insert into task_event (task_id, at, actor, type, message, public)
                        select id, created, 'демо', 'CREATED', 'Задание создано (демонстрационные данные).', true from ins
                        """)
                .param(count).update();
    }
}
