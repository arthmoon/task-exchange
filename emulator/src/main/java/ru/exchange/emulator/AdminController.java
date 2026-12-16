package ru.exchange.emulator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Управление эмулятором и независимая проверка: число исполнений каждой операции берётся из таблицы
 * execution в базе эмулятора и не зависит от данных основного приложения (D08).
 */
@RestController
@RequestMapping("/admin")
public class AdminController {
    private final JdbcClient jdbc;
    private final FaultStore faults;

    public AdminController(JdbcClient jdbc, FaultStore faults) {
        this.jdbc = jdbc;
        this.faults = faults;
    }

    @GetMapping("/faults")
    public Faults faults() {
        return faults.get();
    }

    @PutMapping("/faults")
    public Faults put(@RequestBody Faults f) {
        faults.put(f);
        return faults.get();
    }

    @PostMapping("/faults/reset")
    public Faults reset() {
        faults.put(new Faults());
        return faults.get();
    }

    /** Готовые демонстрационные ситуации: включают нужные сбои одной кнопкой. */
    @PostMapping("/scenarios/{name}")
    public Faults scenario(@PathVariable String name) {
        Faults f = new Faults();
        switch (name) {
            case "normal" -> { }
            case "outage" -> f.unavailable = true;
            case "lost-response" -> {
                f.loseResponse = true;
                f.remaining = 1;
            }
            case "duplicate-result" -> f.duplicateResult = true;
            case "delayed-result" -> {
                f.resultDelaySeconds = 20;
                f.lateReceived = true;
            }
            case "access-denied" -> f.accessDenied = true;
            case "contract-broken" -> f.contractBroken = true;
            case "content-rejection" -> {
                f.rejectContent = true;
                f.remaining = 1;
            }
            case "technical-rejection" -> {
                f.rejectTechnical = true;
                f.remaining = 1;
            }
            case "garbage-response" -> {
                f.garbageResponse = true;
                f.remaining = 1;
            }
            case "garbage-message" -> f.garbageMessage = true;
            case "execution-failure" -> f.failExecution = "CONTENT";
            case "technical-failure" -> f.failExecution = "TECHNICAL";
            case "slow-execution" -> f.executionDelayMs = 120_000;
            default -> throw new IllegalArgumentException("Неизвестный сценарий: " + name);
        }
        faults.put(f);
        return faults.get();
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("operations", jdbc.sql("select count(*) from operation").query(Long.class).single());
        m.put("executions", jdbc.sql("select count(*) from execution").query(Long.class).single());
        m.put("executedMoreThanOnce", jdbc.sql("""
                select count(*) from (select operation_id from execution group by operation_id having count(*) > 1) x
                """).query(Long.class).single());
        m.put("receipts", jdbc.sql("select count(*) from receipt").query(Long.class).single());
        m.put("undeliveredMessages", jdbc.sql("select count(*) from outbound_event where delivered_at is null")
                .query(Long.class).single());
        jdbc.sql("select state, count(*) from operation group by state")
                .query((rs, n) -> m.put("state_" + rs.getString(1), rs.getLong(2))).list();
        return m;
    }

    @GetMapping("/operations")
    public List<Map<String, Object>> operations(@RequestParam(defaultValue = "50") int limit) {
        return jdbc.sql("""
                        select o.operation_id, o.recipient, o.state, o.seq, o.received_at, o.updated_at,
                               o.result_code, o.result_message,
                               (select count(*) from execution e where e.operation_id = o.operation_id) as executions,
                               (select count(*) from receipt r where r.operation_id = o.operation_id::text
                                                                 and r.action = 'SUBMIT') as deliveries
                        from operation o order by o.received_at desc limit ?
                        """)
                .param(Math.min(Math.max(limit, 1), 500)).query().listOfRows();
    }

    /** Подробности операции: исполнения, обращения с идентификаторами попыток, отправленные сообщения. */
    @GetMapping("/operations/{id}")
    public Map<String, Object> operation(@PathVariable UUID id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("operation", jdbc.sql("select * from operation where operation_id = ?").param(id).query().listOfRows());
        m.put("executions", jdbc.sql("select executed_at, outcome from execution where operation_id = ? order by id")
                .param(id).query().listOfRows());
        m.put("receipts", jdbc.sql("""
                select at, attempt_id, action, http_status, outcome from receipt where operation_id = ? order by id
                """).param(id.toString()).query().listOfRows());
        m.put("messages", jdbc.sql("""
                select event_id, seq, created_at, deliver_at, delivered_at, attempts, last_error
                from outbound_event where operation_id = ? order by id
                """).param(id).query().listOfRows());
        return m;
    }
}
