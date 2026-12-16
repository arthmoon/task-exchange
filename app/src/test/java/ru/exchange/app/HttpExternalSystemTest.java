package ru.exchange.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ru.exchange.app.config.AppProperties;
import ru.exchange.app.exchange.HttpExternalSystem;
import ru.exchange.app.exchange.Reply;
import ru.exchange.app.task.Task;
import ru.exchange.app.task.TaskStatus;
import tools.jackson.databind.json.JsonMapper;

/** Классификация ответов внешней системы (D05): поля ответа важнее кода, без них — правило по HTTP-коду. */
class HttpExternalSystemTest {
    private record Canned(int status, String body, String retryAfter, long delayMs) {
    }

    private HttpServer server;
    private HttpExternalSystem client;
    private final AtomicReference<Canned> canned = new AtomicReference<>();
    private final UUID operation = UUID.randomUUID();
    private final Task task = new Task(UUID.randomUUID(), 1, 1, operation, "PAYMENT", "ООО", BigDecimal.TEN, "",
            TaskStatus.SENDING, null, 0, null, null, null, null, null, null, null, null);

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            Canned c = canned.get();
            try {
                Thread.sleep(c.delayMs());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] bytes = c.body().getBytes(StandardCharsets.UTF_8);
            if (c.retryAfter() != null) {
                exchange.getResponseHeaders().add("Retry-After", c.retryAfter());
            }
            exchange.sendResponseHeaders(c.status(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
        client = client("http://localhost:" + server.getAddress().getPort());
    }

    private static HttpExternalSystem client(String baseUrl) {
        return new HttpExternalSystem(new AppProperties(
                new AppProperties.External(baseUrl, "key", "cb", Duration.ofSeconds(1), Duration.ofMillis(400)),
                new AppProperties.Delivery(true, Duration.ofMillis(100), 10, Duration.ofSeconds(30),
                        Duration.ofSeconds(2), Duration.ofSeconds(60), 8),
                null, null, null, null), JsonMapper.builder().build());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private Reply submit(int status, String body) {
        canned.set(new Canned(status, body, null, 0));
        return client.submit(task, UUID.randomUUID());
    }

    private String snapshot(UUID op, int seq, String state) {
        return "{\"operationId\":\"" + op + "\",\"seq\":" + seq + ",\"state\":\"" + state + "\"}";
    }

    @ParameterizedTest(name = "{0} без тела → {1}")
    @CsvSource({"408,TEMPORARY", "425,TEMPORARY", "429,TEMPORARY", "500,TEMPORARY", "502,TEMPORARY",
            "503,TEMPORARY", "504,TEMPORARY", "401,CHANNEL_ACCESS", "403,CHANNEL_ACCESS",
            "404,CHANNEL_CONTRACT", "405,CHANNEL_CONTRACT", "415,CHANNEL_CONTRACT", "501,CHANNEL_CONTRACT",
            "505,CHANNEL_CONTRACT", "400,REJECTED_TECHNICAL", "409,REJECTED_TECHNICAL", "422,REJECTED_TECHNICAL"})
    void withoutBodyTheFixedRuleByStatusApplies(int status, Reply.Kind expected) {
        assertThat(submit(status, "").kind()).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0} с описанием ошибки без retryable и category → {1}")
    @CsvSource({"503,TEMPORARY", "429,TEMPORARY", "404,CHANNEL_CONTRACT", "400,REJECTED_TECHNICAL",
            "403,CHANNEL_ACCESS"})
    void errorBodyWithoutClassificationFieldsFallsBackToStatusRule(int status, Reply.Kind expected) {
        Reply r = submit(status, "{\"error\":{\"code\":\"BUSY\",\"message\":\"Сервис занят\"}}");

        assertThat(r.kind()).isEqualTo(expected);
        assertThat(r.message()).contains("Сервис занят");
    }

    @Test
    void fieldsOfTheReplyOverrideStatusCode() {
        assertThat(submit(400, "{\"error\":{\"code\":\"X\",\"message\":\"m\",\"retryable\":true}}").kind())
                .isEqualTo(Reply.Kind.TEMPORARY);
        assertThat(submit(503, "{\"error\":{\"code\":\"X\",\"message\":\"m\",\"retryable\":false,"
                + "\"category\":\"CONTENT\"}}").kind()).isEqualTo(Reply.Kind.REJECTED_CONTENT);
        assertThat(submit(422, "{\"error\":{\"code\":\"X\",\"message\":\"m\",\"retryable\":false,"
                + "\"category\":\"TECHNICAL\"}}").kind()).isEqualTo(Reply.Kind.REJECTED_TECHNICAL);
        // категория указана, а она непонятна — считаем отказ техническим
        assertThat(submit(422, "{\"error\":{\"code\":\"X\",\"message\":\"m\",\"category\":\"OTHER\"}}").kind())
                .isEqualTo(Reply.Kind.REJECTED_TECHNICAL);
        // доступ — всегда сбой канала, что бы ни было в теле
        assertThat(submit(403, "{\"error\":{\"code\":\"X\",\"message\":\"m\",\"retryable\":true}}").kind())
                .isEqualTo(Reply.Kind.CHANNEL_ACCESS);
    }

    @Test
    void successfulReplyCarriesOperationState() {
        Reply r = submit(202, snapshot(operation, 1, "RECEIVED"));

        assertThat(r.kind()).isEqualTo(Reply.Kind.OK);
        assertThat(r.snapshot().seq()).isEqualTo(1);
        assertThat(r.snapshot().state()).isEqualTo("RECEIVED");
    }

    @Test
    void successfulReplyThatCannotBeParsedMeansUnknownOutcome() {
        assertThat(submit(200, "<<< не JSON >>>").kind()).isEqualTo(Reply.Kind.UNPARSEABLE);
        assertThat(submit(200, "{\"state\":\"RECEIVED\"}").kind()).isEqualTo(Reply.Kind.UNPARSEABLE);
        assertThat(submit(200, "").kind()).isEqualTo(Reply.Kind.UNPARSEABLE);
    }

    @Test
    void stateOfAnotherOperationIsNotAccepted() {
        assertThat(submit(200, snapshot(UUID.randomUUID(), 2, "COMPLETED")).kind())
                .isEqualTo(Reply.Kind.UNPARSEABLE);
    }

    @Test
    void cancelTooLateAndUnknownOperationAreRecognised() {
        canned.set(new Canned(409, "{\"error\":{\"code\":\"ALREADY_EXECUTED\",\"message\":\"поздно\","
                + "\"retryable\":false,\"category\":\"TECHNICAL\"},\"operation\":" + snapshot(operation, 2, "COMPLETED")
                + "}", null, 0));
        Reply late = client.cancel(operation, UUID.randomUUID());
        canned.set(new Canned(404, "{\"error\":{\"code\":\"UNKNOWN_OPERATION\",\"message\":\"нет\","
                + "\"retryable\":false,\"category\":\"TECHNICAL\"}}", null, 0));
        Reply unknown = client.status(operation, UUID.randomUUID());

        assertThat(late.kind()).isEqualTo(Reply.Kind.TOO_LATE);
        assertThat(late.snapshot().state()).isEqualTo("COMPLETED");
        assertThat(unknown.kind()).isEqualTo(Reply.Kind.UNKNOWN_OPERATION);
    }

    @Test
    void timeoutAndRefusedConnectionAreTemporary() {
        canned.set(new Canned(200, snapshot(operation, 1, "RECEIVED"), null, 1500));
        Reply timeout = client.submit(task, UUID.randomUUID());
        Reply refused = client("http://localhost:1").submit(task, UUID.randomUUID());

        assertThat(timeout.kind()).isEqualTo(Reply.Kind.TEMPORARY);
        assertThat(timeout.httpStatus()).isZero();
        assertThat(refused.kind()).isEqualTo(Reply.Kind.TEMPORARY);
    }

    @Test
    void brokenAddressIsReportedAsErrorNotThrown() {
        Reply r = client("не адрес").submit(task, UUID.randomUUID());

        assertThat(r.kind()).isEqualTo(Reply.Kind.TEMPORARY);
    }

    @Test
    void retryAfterIsReadOnlyWhenSane() {
        canned.set(new Canned(429, "", "7", 0));
        assertThat(client.submit(task, UUID.randomUUID()).retryAfter()).isEqualTo(Duration.ofSeconds(7));
        canned.set(new Canned(429, "", "-5", 0));
        assertThat(client.submit(task, UUID.randomUUID()).retryAfter()).isNull();
        canned.set(new Canned(429, "", "завтра", 0));
        assertThat(client.submit(task, UUID.randomUUID()).retryAfter()).isNull();
    }
}
