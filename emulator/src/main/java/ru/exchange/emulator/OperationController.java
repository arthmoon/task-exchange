package ru.exchange.emulator;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

/** Внешний API эмулятора — то, с чем работает основное приложение. Контракт: docs/contract.md. */
@RestController
@RequestMapping("/api/v1")
public class OperationController {
    private final OperationService ops;
    private final FaultRepository faults;
    private final ReceiptRepository receipts;
    private final EmulatorProperties props;
    private final ObjectMapper json;

    public OperationController(OperationService ops, FaultRepository faults, ReceiptRepository receipts,
                               EmulatorProperties props, ObjectMapper json) {
        this.receipts = receipts;
        this.ops = ops;
        this.faults = faults;
        this.props = props;
        this.json = json;
    }

    @GetMapping("/ping")
    public ResponseEntity<String> ping(@RequestHeader(value = "X-Api-Key", required = false) String key,
                                       @RequestHeader(value = "X-Attempt-Id", required = false) String attempt) {
        Faults f = faults.get();
        ResponseEntity<String> blocked = gate(key, f, null, attempt, "PING");
        return blocked != null ? blocked : reply(200, Map.of("status", "ok"));
    }

    @PutMapping("/operations/{id}")
    public ResponseEntity<String> submit(@PathVariable String id,
                                         @RequestHeader(value = "X-Api-Key", required = false) String key,
                                         @RequestHeader(value = "X-Attempt-Id", required = false) String attempt,
                                         @RequestBody(required = false) String body) {
        Faults f = faults.takeForRequest();
        ResponseEntity<String> blocked = gate(key, f, id, attempt, "SUBMIT");
        if (blocked != null) {
            return blocked;
        }
        UUID opId = uuid(id);
        if (opId == null) {
            return log(id, attempt, "SUBMIT", 400, "MALFORMED_ID", reply(400, OperationService.error(
                    "MALFORMED_ID", "Идентификатор операции должен быть UUID", false, "TECHNICAL")));
        }
        boolean lose = f.loseResponse || recipientHas(body, "LOSE-RESPONSE") && ops.find(opId).isEmpty();
        OperationService.Result r = ops.receive(opId, body, f, lose);
        if (lose && r.status() / 100 == 2) {
            // операция принята и исполнена, но ответ до отправителя не доходит
            return log(id, attempt, "SUBMIT", 502, "RESPONSE_LOST_AFTER_EXECUTION",
                    ResponseEntity.status(502).body(""));
        }
        if (f.garbageResponse && r.status() / 100 == 2) {
            return log(id, attempt, "SUBMIT", 200, "GARBAGE_RESPONSE", ResponseEntity.ok()
                    .contentType(MediaType.TEXT_PLAIN).body("<<< ответ повреждён при передаче >>>"));
        }
        return log(id, attempt, "SUBMIT", r.status(), outcome(r), reply(r.status(), r.body()));
    }

    @PostMapping("/operations/{id}/cancel")
    public ResponseEntity<String> cancel(@PathVariable String id,
                                         @RequestHeader(value = "X-Api-Key", required = false) String key,
                                         @RequestHeader(value = "X-Attempt-Id", required = false) String attempt) {
        Faults f = faults.takeForRequest();
        ResponseEntity<String> blocked = gate(key, f, id, attempt, "CANCEL");
        if (blocked != null) {
            return blocked;
        }
        UUID opId = uuid(id);
        if (opId == null) {
            return log(id, attempt, "CANCEL", 400, "MALFORMED_ID", reply(400, OperationService.error(
                    "MALFORMED_ID", "Идентификатор операции должен быть UUID", false, "TECHNICAL")));
        }
        OperationService.Result r = ops.cancel(opId);
        return log(id, attempt, "CANCEL", r.status(), outcome(r), reply(r.status(), r.body()));
    }

    @GetMapping("/operations/{id}")
    public ResponseEntity<String> status(@PathVariable String id,
                                         @RequestHeader(value = "X-Api-Key", required = false) String key,
                                         @RequestHeader(value = "X-Attempt-Id", required = false) String attempt) {
        Faults f = faults.get();
        ResponseEntity<String> blocked = gate(key, f, id, attempt, "STATUS");
        if (blocked != null) {
            return blocked;
        }
        UUID opId = uuid(id);
        var op = opId == null ? java.util.Optional.<OperationRepository.Op>empty() : ops.find(opId);
        if (op.isEmpty()) {
            return log(id, attempt, "STATUS", 404, "UNKNOWN_OPERATION", reply(404, OperationService.error(
                    "UNKNOWN_OPERATION", "Операция с таким идентификатором не получена", false, "TECHNICAL")));
        }
        return log(id, attempt, "STATUS", 200, op.get().state(), reply(200, OperationService.snapshot(op.get(), false)));
    }

    /** Проверка доступа и сбои, при которых запрос вообще не обрабатывается. */
    private ResponseEntity<String> gate(String key, Faults f, String id, String attempt, String action) {
        if (f.hangSeconds > 0) {
            // отправитель не дождётся ответа: для него это истёкшее время ожидания
            try {
                Thread.sleep(f.hangSeconds * 1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return log(id, attempt, action, 503, "FAULT_HANG", ResponseEntity.status(503).body(""));
        }
        if (f.unavailable) {
            return log(id, attempt, action, 503, "FAULT_UNAVAILABLE", ResponseEntity.status(503).body(""));
        }
        if (f.contractBroken) {
            return log(id, attempt, action, 404, "FAULT_CONTRACT", ResponseEntity.status(404).body(""));
        }
        boolean keyOk = key != null && MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8),
                props.apiKey().getBytes(StandardCharsets.UTF_8));
        if (f.accessDenied || !keyOk) {
            return log(id, attempt, action, 403, f.accessDenied ? "FAULT_ACCESS_DENIED" : "BAD_API_KEY",
                    ResponseEntity.status(403).body(""));
        }
        return null;
    }

    private ResponseEntity<String> log(String id, String attempt, String action, int status, String outcome,
                                       ResponseEntity<String> response) {
        receipts.insert(id, attempt, action, status, outcome);
        return response;
    }

    private ResponseEntity<String> reply(int status, Map<String, Object> body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsString(body));
    }

    @SuppressWarnings("unchecked")
    private static String outcome(OperationService.Result r) {
        Object err = r.body().get("error");
        if (err instanceof Map<?, ?> m) {
            return String.valueOf(m.get("code"));
        }
        return r.body().get("state") + (r.body().containsKey("duplicate") ? "_DUPLICATE_DELIVERY" : "");
    }

    private boolean recipientHas(String body, String marker) {
        try {
            return json.readTree(body).path("recipient").asString("").toUpperCase().contains(marker);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static UUID uuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
