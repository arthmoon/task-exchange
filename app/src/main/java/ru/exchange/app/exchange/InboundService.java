package ru.exchange.app.exchange;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import ru.exchange.app.ops.ProblemService;
import ru.exchange.app.task.History;
import ru.exchange.app.task.Task;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Входящие сообщения внешней системы. Сообщение сначала сохраняется как есть и только потом
 * обрабатывается: повторные, запоздавшие и неразобранные сообщения не теряются и видны в истории.
 */
@Service
public class InboundService {
    private static final Logger log = LoggerFactory.getLogger(InboundService.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final FactApplier facts;
    private final ProblemService problems;
    private final History history;

    public InboundService(JdbcClient jdbc, TransactionTemplate tx, ObjectMapper json, FactApplier facts,
                          ProblemService problems, History history) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
        this.facts = facts;
        this.problems = problems;
        this.history = history;
    }

    /** Принимает сообщение: сохраняет и сразу пробует обработать. Возвращает итог обработки. */
    public String receive(String raw) {
        long id = jdbc.sql("insert into inbound_message (raw, disposition) values (?, 'RECEIVED') returning id")
                .param(raw == null ? "" : raw).query(Long.class).single();
        try {
            return tx.execute(s -> process(id));
        } catch (Exception e) {
            // сообщение сохранено; обработку повторит фоновая задача
            log.error("Не удалось обработать входящее сообщение {}", id, e);
            return "RECEIVED";
        }
    }

    @Scheduled(fixedDelay = 5000)
    public void retryPending() {
        List<Long> ids = jdbc.sql("""
                        select id from inbound_message
                        where disposition = 'RECEIVED' and received_at < now() - interval '5 seconds'
                        order by id limit 100
                        """)
                .query(Long.class).list();
        for (Long id : ids) {
            try {
                tx.execute(s -> process(id));
            } catch (Exception e) {
                log.error("Повторная обработка входящего сообщения {} не удалась", id, e);
            }
        }
    }

    private String process(long id) {
        String raw = jdbc.sql("select raw from inbound_message where id = ? and disposition = 'RECEIVED' for update")
                .param(id).query(String.class).optional().orElse(null);
        if (raw == null) {
            return "DONE";
        }
        JsonNode node;
        try {
            node = json.readTree(raw);
        } catch (RuntimeException e) {
            node = null;
        }
        Snapshot s = Snapshot.parse(node);
        String eventId = node == null ? "" : node.path("eventId").asString("");
        if (s == null || eventId.isBlank()) {
            finish(id, "UNPARSEABLE", null, null, null, "Сообщение не удалось разобрать");
            problems.openForMessage(id, "Сообщение внешней системы не удалось разобрать. "
                    + "Состояние заданий уточняется сверкой.");
            return "UNPARSEABLE";
        }
        jdbc.sql("update inbound_message set event_id = ?, operation_id = ?, seq = ?, state = ?, source_time = ? where id = ?")
                .params(eventId, s.operationId(), s.seq(), s.state(), s.sourceTime(), id).update();
        UUID taskId = jdbc.sql("select id from task where operation_id = ?")
                .param(s.operationId()).query(UUID.class).optional().orElse(null);
        if (taskId == null) {
            finish(id, "UNKNOWN_OPERATION", null, null, null, "Операция не найдена среди заданий");
            problems.openForMessage(id, "Сообщение относится к операции " + s.operationId()
                    + ", которой нет среди заданий.");
            return "UNKNOWN_OPERATION";
        }
        Task task = facts.lock(taskId);
        // то же сообщение уже приходило — не применяем повторно (D04)
        boolean seen = jdbc.sql("""
                        select count(*) from inbound_message
                        where event_id = ? and id <> ? and disposition in ('APPLIED', 'STALE', 'DUPLICATE')
                        """)
                .params(eventId, id).query(Integer.class).single() > 0;
        if (seen) {
            finish(id, "DUPLICATE", taskId, s, eventId, "Повтор уже полученного сообщения, не применено");
            history.technical(taskId, History.EXTERNAL, "MESSAGE_DUPLICATE",
                    "Получен повтор сообщения № " + s.seq() + " (" + s.state() + "): не применён.");
            return "DUPLICATE";
        }
        if (facts.apply(task, s, "входящее сообщение") == FactApplier.Outcome.APPLIED) {
            finish(id, "APPLIED", taskId, s, eventId, null);
            return "APPLIED";
        }
        if (s.seq() == task.externalSeq()) {
            // обычный случай: то же состояние уже получено в ответе на запрос
            finish(id, "STALE", taskId, s, eventId, "Состояние № " + s.seq() + " уже известно, не применено");
            return "STALE";
        }
        finish(id, "STALE", taskId, s, eventId,
                "Создано раньше уже применённого состояния № " + task.externalSeq() + ", не применено");
        history.technical(taskId, History.EXTERNAL, "MESSAGE_STALE",
                "Получено запоздавшее сообщение № " + s.seq() + " (" + s.state()
                        + "): не применено, актуально состояние № " + task.externalSeq() + ".");
        return "STALE";
    }

    private void finish(long id, String disposition, UUID taskId, Snapshot s, String eventId, String note) {
        jdbc.sql("update inbound_message set disposition = ?, task_id = ?, note = ? where id = ?")
                .params(disposition, taskId, note, id).update();
    }
}
