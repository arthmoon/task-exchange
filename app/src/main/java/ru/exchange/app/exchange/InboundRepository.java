package ru.exchange.app.exchange;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Журнал входящих сообщений внешней системы. */
@Repository
public class InboundRepository {
    private final JdbcClient jdbc;

    public InboundRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Сохраняет сообщение как есть, до какой-либо обработки. */
    public long store(String raw) {
        return jdbc.sql("insert into inbound_message (raw, disposition) values (?, 'RECEIVED') returning id")
                .param(raw).query(Long.class).single();
    }

    /** Текст ещё не обработанного сообщения; строка блокируется, чтобы сообщение не обработали дважды. */
    public Optional<String> lockUnprocessed(long id) {
        return jdbc.sql("select raw from inbound_message where id = ? and disposition = 'RECEIVED' for update")
                .param(id).query(String.class).optional();
    }

    public void describe(long id, String eventId, Snapshot s) {
        jdbc.sql("update inbound_message set event_id = ?, operation_id = ?, seq = ?, state = ?, source_time = ? where id = ?")
                .params(eventId, s.operationId(), s.seq(), s.state(), s.sourceTime(), id).update();
    }

    public void finish(long id, String disposition, UUID taskId, String note) {
        jdbc.sql("update inbound_message set disposition = ?, task_id = ?, note = ? where id = ?")
                .params(disposition, taskId, note, id).update();
    }

    /** Было ли сообщение с таким идентификатором уже обработано. */
    public boolean alreadyProcessed(String eventId, long exceptId) {
        return jdbc.sql("""
                        select count(*) from inbound_message
                        where event_id = ? and id <> ? and disposition in ('APPLIED', 'STALE', 'DUPLICATE', 'CONFLICT')
                        """)
                .params(eventId, exceptId).query(Integer.class).single() > 0;
    }

    public List<Long> unprocessedOlderThanFiveSeconds(int limit) {
        return jdbc.sql("""
                        select id from inbound_message
                        where disposition = 'RECEIVED' and received_at < now() - interval '5 seconds'
                        order by id limit ?
                        """)
                .param(limit).query(Long.class).list();
    }

    public List<Map<String, Object>> forTask(UUID taskId) {
        return jdbc.sql("""
                        select id, received_at, disposition, event_id, seq, state, source_time, note,
                               left(raw, 2000) as raw
                        from inbound_message where task_id = ? order by id
                        """)
                .param(taskId).query().listOfRows();
    }
}
