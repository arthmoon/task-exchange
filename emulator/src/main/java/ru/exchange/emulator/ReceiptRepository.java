package ru.exchange.emulator;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Журнал обращений к эмулятору: каждая попытка доставки со своим идентификатором. */
@Repository
public class ReceiptRepository {
    private final JdbcClient jdbc;

    public ReceiptRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String operationId, String attemptId, String action, int status, String outcome) {
        jdbc.sql("insert into receipt (operation_id, attempt_id, action, http_status, outcome) values (?, ?, ?, ?, ?)")
                .params(operationId, attemptId, action, status, outcome).update();
    }

    public long count() {
        return jdbc.sql("select count(*) from receipt").query(Long.class).single();
    }

    public List<Map<String, Object>> forOperation(String operationId) {
        return jdbc.sql("""
                        select at, attempt_id, action, http_status, outcome from receipt
                        where operation_id = ? order by id
                        """)
                .param(operationId).query().listOfRows();
    }
}
