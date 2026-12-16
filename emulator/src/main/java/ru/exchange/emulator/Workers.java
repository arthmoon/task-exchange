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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Фоновая работа эмулятора: исполнение принятых операций и доставка сообщений о состоянии. */
@Component
public class Workers {
    private static final Logger log = LoggerFactory.getLogger(Workers.class);

    private final JdbcClient jdbc;
    private final OperationService ops;
    private final FaultStore faults;
    private final EmulatorProperties props;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public Workers(JdbcClient jdbc, OperationService ops, FaultStore faults, EmulatorProperties props) {
        this.jdbc = jdbc;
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

    private record Event(long id, String body) {
    }

    /** Сообщения доставляются, пока получатель не ответит 2xx. */
    @Scheduled(fixedDelay = 200)
    public void deliverEvents() {
        if (!props.workersEnabled()) {
            return;
        }
        List<Event> due = jdbc.sql("""
                        update outbound_event set deliver_at = now() + interval '10 seconds'
                        where id in (select id from outbound_event
                                     where delivered_at is null and deliver_at <= now()
                                     order by deliver_at, id limit 50 for update skip locked)
                        returning id, body
                        """)
                .query((rs, n) -> new Event(rs.getLong(1), rs.getString(2))).list();
        if (due.isEmpty()) {
            return;
        }
        Faults f = faults.get();
        if (f.garbageMessage) {
            f.garbageMessage = false;
            faults.put(f);
            post("%%% сообщение повреждено при передаче %%%");
        }
        for (Event e : due) {
            String error = post(e.body());
            if (error == null) {
                jdbc.sql("update outbound_event set delivered_at = now(), attempts = attempts + 1 where id = ?")
                        .param(e.id()).update();
            } else {
                jdbc.sql("""
                                update outbound_event set attempts = attempts + 1, last_error = ?,
                                       deliver_at = now() + make_interval(secs => least(30, power(2, attempts)))
                                where id = ?
                                """).params(error, e.id()).update();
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
