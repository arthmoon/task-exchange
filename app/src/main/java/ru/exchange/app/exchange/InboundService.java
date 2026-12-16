package ru.exchange.app.exchange;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import ru.exchange.app.ops.ProblemService;
import ru.exchange.app.task.History;
import ru.exchange.app.task.Task;
import ru.exchange.app.task.TaskRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Входящие сообщения внешней системы. Сообщение сначала сохраняется как есть и только потом
 * обрабатывается: повторные, запоздавшие и неразобранные сообщения не теряются и видны в истории.
 */
@Service
public class InboundService {
    private static final Logger log = LoggerFactory.getLogger(InboundService.class);

    private final InboundRepository inbound;
    private final TaskRepository tasks;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final FactApplier facts;
    private final ProblemService problems;
    private final History history;

    public InboundService(InboundRepository inbound, TaskRepository tasks, TransactionTemplate tx,
                          ObjectMapper json, FactApplier facts, ProblemService problems, History history) {
        this.inbound = inbound;
        this.tasks = tasks;
        this.tx = tx;
        this.json = json;
        this.facts = facts;
        this.problems = problems;
        this.history = history;
    }

    /** Принимает сообщение: сохраняет и сразу пробует обработать. Возвращает итог обработки. */
    public String receive(String raw) {
        // нулевой байт PostgreSQL в текст не принимает; заменяем его, чтобы сообщение всё равно сохранилось
        long id = inbound.store(raw == null ? "" : raw.replace('\u0000', '\uFFFD'));
        try {
            return tx.execute(s -> process(id));
        } catch (Exception e) {
            // сообщение сохранено; обработку повторит фоновая задача
            log.error("Не удалось обработать входящее сообщение {}", id, e);
            return "RECEIVED";
        }
    }

    @Scheduled(fixedDelay = 5000)
    public void retryUnprocessed() {
        for (Long id : inbound.unprocessedOlderThanFiveSeconds(100)) {
            try {
                tx.execute(s -> process(id));
            } catch (Exception e) {
                log.error("Повторная обработка входящего сообщения {} не удалась", id, e);
            }
        }
    }

    private String process(long id) {
        String raw = inbound.lockUnprocessed(id).orElse(null);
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
            inbound.finish(id, "UNPARSEABLE", null, "Сообщение не удалось разобрать");
            problems.openForMessage(id, "Сообщение внешней системы не удалось разобрать. "
                    + "Состояние заданий уточняется сверкой.");
            return "UNPARSEABLE";
        }
        inbound.describe(id, eventId, s);
        UUID taskId = tasks.idByOperation(s.operationId()).orElse(null);
        if (taskId == null) {
            inbound.finish(id, "UNKNOWN_OPERATION", null, "Операция не найдена среди заданий");
            problems.openForMessage(id, "Сообщение относится к операции " + s.operationId()
                    + ", которой нет среди заданий.");
            return "UNKNOWN_OPERATION";
        }
        Task task = tasks.lock(taskId);
        // то же сообщение уже приходило — не применяем повторно (D04)
        if (inbound.alreadyProcessed(eventId, id)) {
            inbound.finish(id, "DUPLICATE", taskId, "Повтор уже полученного сообщения, не применено");
            history.technical(taskId, History.EXTERNAL, "MESSAGE_DUPLICATE",
                    "Получен повтор сообщения № " + s.seq() + " («" + s.stateLabel() + "»): не применён.");
            return "DUPLICATE";
        }
        FactApplier.Outcome outcome = facts.apply(task, s, "входящее сообщение");
        if (outcome == FactApplier.Outcome.APPLIED) {
            inbound.finish(id, "APPLIED", taskId, null);
            return "APPLIED";
        }
        if (outcome == FactApplier.Outcome.CONFLICT) {
            inbound.finish(id, "CONFLICT", taskId, "Состояние противоречит итогу задания «" + task.status().label()
                    + "»: не применено, показано оператору");
            return "CONFLICT";
        }
        if (s.seq() == task.externalSeq()) {
            // обычный случай: то же состояние уже получено в ответе на запрос
            inbound.finish(id, "STALE", taskId, "Состояние № " + s.seq() + " уже известно, не применено");
            return "STALE";
        }
        inbound.finish(id, "STALE", taskId,
                "Создано раньше уже применённого состояния № " + task.externalSeq() + ", не применено");
        history.technical(taskId, History.EXTERNAL, "MESSAGE_STALE",
                "Получено запоздавшее сообщение № " + s.seq() + " («" + s.stateLabel()
                        + "»): не применено, актуально состояние № " + task.externalSeq() + ".");
        return "STALE";
    }
}
