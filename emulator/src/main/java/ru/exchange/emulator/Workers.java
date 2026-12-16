package ru.exchange.emulator;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Фоновая работа эмулятора: исполнение принятых операций и доставка сообщений о состоянии. */
@Component
public class Workers {
    private static final Logger log = LoggerFactory.getLogger(Workers.class);

    private final MessageRepository messages;
    private final OperationService ops;
    private final FaultRepository faults;
    private final EmulatorProperties props;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public Workers(MessageRepository messages, OperationService ops, FaultRepository faults,
                   EmulatorProperties props) {
        this.messages = messages;
        this.ops = ops;
        this.faults = faults;
        this.props = props;
    }

    /** Исполнение происходит позже получения — в этом смысл раздельных «получено» и «исполнено» (D03). */
    @Scheduled(fixedDelay = 200)
    public void executeDue() {
        if (!props.workersEnabled()) {
            return;
        }
        List<UUID> due = ops.claimDue(50);
        if (due.isEmpty()) {
            return;
        }
        Faults f = faults.get();
        for (UUID id : due) {
            try {
                ops.executeIfReceived(id, f);
            } catch (Exception e) {
                log.error("Исполнение операции {} не удалось", id, e);
            }
        }
    }

    /** Сообщения доставляются, пока получатель не ответит 2xx. */
    @Scheduled(fixedDelay = 200)
    public void deliverEvents() {
        if (!props.workersEnabled()) {
            return;
        }
        var due = messages.claimDue(50);
        if (due.isEmpty()) {
            return;
        }
        Faults f = faults.get();
        if (f.garbageMessage) {
            f.garbageMessage = false;
            faults.put(f);
            post("%%% сообщение повреждено при передаче %%%");
        }
        for (var e : due) {
            String error = post(e.body());
            if (error == null) {
                messages.delivered(e.id());
            } else {
                messages.failed(e.id(), error);
            }
        }
    }

    private String post(String body) {
        try {
            HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(props.callbackUrl()))
                            .timeout(Duration.ofSeconds(5))
                            .header("Content-Type", "application/json")
                            .header("X-Callback-Key", props.callbackKey())
                            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                    HttpResponse.BodyHandlers.ofString());
            return res.statusCode() / 100 == 2 ? null : "HTTP " + res.statusCode();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "прервано";
        } catch (Exception e) {
            return e.getClass().getSimpleName();
        }
    }
}
