package ru.exchange.emulator;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Операции и их фактические исполнения в базе эмулятора. */
@Repository
public class OperationRepository {
    public record Op(UUID id, String state, long seq, OffsetDateTime updatedAt, String category, String code,
                     String message, int executionCount, String recipient, String payloadHash) {
    }

    private final JdbcClient jdbc;

    public OperationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Op> find(UUID id, boolean forUpdate) {
        return jdbc.sql("select * from operation where operation_id = ?" + (forUpdate ? " for update" : ""))
                .param(id)
                .query((rs, n) -> new Op(rs.getObject("operation_id", UUID.class), rs.getString("state"),
                        rs.getLong("seq"), rs.getObject("updated_at", OffsetDateTime.class),
                        rs.getString("result_category"), rs.getString("result_code"),
                        rs.getString("result_message"), rs.getInt("execution_count"), rs.getString("recipient"),
                        rs.getString("payload_hash")))
                .optional();
    }

    /** Создаёт принятую операцию; возвращает false, если операция с таким идентификатором уже есть. */
    public boolean insertReceived(UUID id, String payload, String hash, String recipient, double executeAfterSeconds) {
        return jdbc.sql("""
                        insert into operation (operation_id, payload, payload_hash, recipient, state, seq, execute_at)
                        values (?, ?, ?, ?, 'RECEIVED', 1, now() + make_interval(secs => ?))
                        on conflict (operation_id) do nothing
                        """)
                .params(id, payload, hash, recipient, executeAfterSeconds).update() > 0;
    }

    /** Запоминает отмену операции, которая ещё не приходила: запоздавшая доставка её не исполнит. */
    public void insertCancelledTombstone(UUID id) {
        jdbc.sql("""
                        insert into operation (operation_id, payload, payload_hash, state, seq)
                        values (?, '{}', '-', 'CANCELLED', 1) on conflict (operation_id) do nothing
                        """)
                .param(id).update();
    }

    public void markCancelled(UUID id) {
        jdbc.sql("""
                        update operation set state = 'CANCELLED', seq = seq + 1, updated_at = now(),
                               execute_at = null where operation_id = ?
                        """)
                .param(id).update();
    }

    /** Записывает исполнение: отдельная строка в execution и новое состояние операции. */
    public void recordExecution(UUID id, String state, String category, String code, String message) {
        jdbc.sql("insert into execution (operation_id, outcome) values (?, ?)").params(id, state).update();
        jdbc.sql("""
                        update operation set state = ?, seq = seq + 1, updated_at = now(), execute_at = null,
                               execution_count = execution_count + 1,
                               result_category = ?, result_code = ?, result_message = ?
                        where operation_id = ?
                        """)
                .params(state, category, code, message, id).update();
    }

    /** Берёт операции, которым пора исполняться; срок сдвигается, чтобы их не взяли повторно. */
    public List<UUID> claimDue(int limit) {
        return jdbc.sql("""
                        update operation set execute_at = now() + interval '30 seconds'
                        where operation_id in (select operation_id from operation
                                               where state = 'RECEIVED' and execute_at <= now()
                                               order by execute_at limit ? for update skip locked)
                        returning operation_id
                        """)
                .param(limit).query(UUID.class).list();
    }

    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("operations", jdbc.sql("select count(*) from operation").query(Long.class).single());
        // исполнение — каждая попытка исполнить операцию; успешные и неуспешные считаются раздельно,
        // чтобы число успешных сходилось с числом выполненных заданий в основном приложении
        m.put("executions", jdbc.sql("select count(*) from execution").query(Long.class).single());
        m.put("completed", jdbc.sql("select count(*) from execution where outcome = 'COMPLETED'")
                .query(Long.class).single());
        m.put("failed", jdbc.sql("select count(*) from execution where outcome = 'FAILED'")
                .query(Long.class).single());
        m.put("executedMoreThanOnce", jdbc.sql("""
                select count(*) from (select operation_id from execution group by operation_id having count(*) > 1) x
                """).query(Long.class).single());
        jdbc.sql("select state, count(*) from operation group by state")
                .query((rs, n) -> m.put("state_" + rs.getString(1), rs.getLong(2))).list();
        return m;
    }

    /** Последние операции с числом исполнений, посчитанным по таблице execution. */
    public List<Map<String, Object>> recent(int limit) {
        return jdbc.sql("""
                        select o.operation_id, o.recipient, o.state, o.seq, o.received_at, o.updated_at,
                               o.result_code, o.result_message,
                               (select count(*) from execution e where e.operation_id = o.operation_id) as executions,
                               (select count(*) from execution e where e.operation_id = o.operation_id
                                                                   and e.outcome = 'COMPLETED') as completed,
                               (select count(*) from receipt r where r.operation_id = o.operation_id::text
                                                                 and r.action = 'SUBMIT') as deliveries
                        from operation o order by o.received_at desc limit ?
                        """)
                .param(limit).query().listOfRows();
    }

    public List<Map<String, Object>> row(UUID id) {
        return jdbc.sql("select * from operation where operation_id = ?").param(id).query().listOfRows();
    }

    public List<Map<String, Object>> executions(UUID id) {
        return jdbc.sql("select executed_at, outcome from execution where operation_id = ? order by id")
                .param(id).query().listOfRows();
    }
}
