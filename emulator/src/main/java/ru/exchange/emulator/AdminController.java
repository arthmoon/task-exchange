package ru.exchange.emulator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
    private final OperationRepository operations;
    private final MessageRepository messages;
    private final ReceiptRepository receipts;
    private final FaultRepository faults;

    public AdminController(OperationRepository operations, MessageRepository messages, ReceiptRepository receipts,
                           FaultRepository faults) {
        this.operations = operations;
        this.messages = messages;
        this.receipts = receipts;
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
            case "timeout" -> f.hangSeconds = 8;
            case "lost-response" -> {
                // ответ потерян, а сообщения о состоянии задерживаются: отправитель узнаёт исход
                // только повторной доставкой
                f.loseResponse = true;
                f.remaining = 1;
                f.resultDelaySeconds = 8;
                f.lateReceived = true;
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
        Map<String, Object> m = operations.stats();
        m.put("receipts", receipts.count());
        m.put("undeliveredMessages", messages.countUndelivered());
        return m;
    }

    @GetMapping("/operations")
    public List<Map<String, Object>> operations(@RequestParam(defaultValue = "50") int limit) {
        return operations.recent(Math.min(Math.max(limit, 1), 500));
    }

    /** Подробности операции: исполнения, обращения с идентификаторами попыток, отправленные сообщения. */
    @GetMapping("/operations/{id}")
    public Map<String, Object> operation(@PathVariable UUID id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("operation", operations.row(id));
        m.put("executions", operations.executions(id));
        m.put("receipts", receipts.forOperation(id.toString()));
        m.put("messages", messages.forOperation(id));
        return m;
    }
}
