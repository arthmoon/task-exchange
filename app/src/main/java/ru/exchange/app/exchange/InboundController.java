package ru.exchange.app.exchange;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.exchange.app.config.AppProperties;

/** Точка приёма сообщений внешней системы о состоянии операций. */
@RestController
@RequestMapping("/api/external")
public class InboundController {
    private final InboundService inbound;
    private final AppProperties props;

    public InboundController(InboundService inbound, AppProperties props) {
        this.inbound = inbound;
        this.props = props;
    }

    @PostMapping(value = "/events", consumes = "*/*")
    public ResponseEntity<Map<String, Object>> event(
            @RequestHeader(value = "X-Callback-Key", required = false) String key,
            @RequestBody(required = false) String body) {
        if (key == null || !MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8),
                props.external().callbackKey().getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(401).body(Map.of("code", "UNAUTHORIZED", "message", "Неверный ключ"));
        }
        // 200 означает «сохранено»: внешней системе не нужно повторять сообщение, даже если оно не применено
        String disposition = inbound.receive(body);
        return ResponseEntity.ok(Map.of("received", true, "disposition", disposition));
    }
}
