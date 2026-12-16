package ru.exchange.app.ops;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Выборки отчёта о выполнении: только задания с полученным результатом работы (D02). */
@Repository
public class ReportRepository {
    public record Row(long number, String ownerName, String kind, String recipient, BigDecimal amount,
                      OffsetDateTime createdAt, OffsetDateTime finishedAt) {
    }

    public record Total(long completed, BigDecimal amount) {
    }

    private final JdbcClient jdbc;

    public ReportRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** ownerId задан — отчёт ограничен заданиями владельца. */
    public Total total(OffsetDateTime from, OffsetDateTime to, Long ownerId) {
        List<Object> params = new ArrayList<>(List.of(from, to));
        return jdbc.sql("select count(*), coalesce(sum(amount), 0) from task t "
                        + "where t.status = 'COMPLETED' and t.finished_at >= ? and t.finished_at < ?"
                        + scope(ownerId, params))
                .params(params).query((rs, n) -> new Total(rs.getLong(1), rs.getBigDecimal(2))).single();
    }

    public List<Row> rows(OffsetDateTime from, OffsetDateTime to, Long ownerId, int limit) {
        List<Object> params = new ArrayList<>(List.of(from, to));
        String scope = scope(ownerId, params);
        params.add(limit);
        return jdbc.sql("""
                        select t.number, u.display_name, t.kind, t.recipient, t.amount, t.created_at, t.finished_at
                        from task t join app_user u on u.id = t.owner_id
                        where t.status = 'COMPLETED' and t.finished_at >= ? and t.finished_at < ?""" + scope
                        + " order by t.finished_at desc limit ?")
                .params(params)
                .query((rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getBigDecimal(5), rs.getObject(6, OffsetDateTime.class),
                        rs.getObject(7, OffsetDateTime.class)))
                .list();
    }

    private static String scope(Long ownerId, List<Object> params) {
        if (ownerId == null) {
            return "";
        }
        params.add(ownerId);
        return " and t.owner_id = ?";
    }
}
