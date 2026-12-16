package ru.exchange.emulator;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Исходящие сообщения о состоянии операций: хранятся, пока получатель не подтвердит доставку. */
@Repository
public class MessageRepository {
    public record Due(long id, String body) {
    }

    private final JdbcClient jdbc;

    public MessageRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void enqueue(UUID eventId, UUID operationId, long seq, String body, double deliverAfterSeconds) {
        jdbc.sql("""
                        insert into outbound_event (event_id, operation_id, seq, body, deliver_at)
                        values (?, ?, ?, ?, now() + make_interval(secs => ?))
                        """)
                .params(eventId, operationId, seq, body, deliverAfterSeconds).update();
    }

    public List<Due> claimDue(int limit) {
        return jdbc.sql("""
                        update outbound_event set deliver_at = now() + interval '10 seconds'
                        where id in (select id from outbound_event
                                     where delivered_at is null and deliver_at <= now()
                                     order by deliver_at, id limit ? for update skip locked)
                        returning id, body
                        """)
                .param(limit).query((rs, n) -> new Due(rs.getLong(1), rs.getString(2))).list();
    }

    public void delivered(long id) {
        jdbc.sql("update outbound_event set delivered_at = now(), attempts = attempts + 1 where id = ?")
                .param(id).update();
    }

    public void failed(long id, String error) {
        jdbc.sql("""
                        update outbound_event set attempts = attempts + 1, last_error = ?,
                               deliver_at = now() + make_interval(secs => least(30, power(2, attempts)))
                        where id = ?
                        """)
                .params(error, id).update();
    }

    public long countUndelivered() {
        return jdbc.sql("select count(*) from outbound_event where delivered_at is null").query(Long.class).single();
    }

    public List<Map<String, Object>> forOperation(UUID id) {
        return jdbc.sql("""
                        select event_id, seq, body::json ->> 'state' as state, created_at, deliver_at, delivered_at,
                               attempts, last_error
                        from outbound_event where operation_id = ? order by id
                        """)
                .param(id).query().listOfRows();
    }
}
