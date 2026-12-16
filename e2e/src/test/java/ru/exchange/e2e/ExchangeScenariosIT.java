package ru.exchange.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.exchange.e2e.Stack.app;
import static ru.exchange.e2e.Stack.awaitStatus;
import static ru.exchange.e2e.Stack.channel;
import static ru.exchange.e2e.Stack.createTask;
import static ru.exchange.e2e.Stack.emulator;
import static ru.exchange.e2e.Stack.operation;
import static ru.exchange.e2e.Stack.scenario;
import static ru.exchange.e2e.Stack.status;
import static ru.exchange.e2e.Stack.task;

import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Сквозные сценарии: основное приложение и эмулятор запущены как отдельные процессы со своими базами.
 * Число исполнений операции проверяется по данным эмулятора, независимо от основного приложения (D08).
 * Запускаются, когда задана переменная E2E=true и оба приложения доступны.
 */
class ExchangeScenariosIT {
    private static final String INITIATOR = "initiator1";
    private static final String OPERATOR = "operator1";

    @BeforeAll
    static void requireRunningStack() {
        Assumptions.assumeTrue("true".equals(System.getenv("E2E")), "сквозные тесты включаются переменной E2E=true");
        // когда тесты запрошены явно, недоступный стенд — ошибка, а не повод молча их пропустить
        org.assertj.core.api.Assertions.assertThat(Stack.reachable())
                .as("приложение и эмулятор должны быть запущены и доступны").isTrue();
    }

    @BeforeEach
    @AfterEach
    void normalMode() {
        scenario("normal");
        if ("BLOCKED".equals(channel().path("state").asString())) {
            app("POST", "/api/ops/channel/resume", OPERATOR, null);
            Awaitility.await().atMost(Duration.ofSeconds(30))
                    .until(() -> "OPEN".equals(channel().path("state").asString()));
        }
    }

    private static int executions(UUID task) {
        return operation(task).path("executions").size();
    }

    private static List<JsonNode> submits(UUID task) {
        List<JsonNode> result = new ArrayList<>();
        for (JsonNode r : operation(task).path("receipts")) {
            if ("SUBMIT".equals(r.path("action").asString())) {
                result.add(r);
            }
        }
        return result;
    }

    @Test
    void taskIsAcceptedThenCompletedAndExecutedOnce() {
        UUID task = createTask(INITIATOR, "ООО Ромашка");

        // получение и исполнение разнесены во времени: сначала «Принято в работу»
        Awaitility.await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(50))
                .until(() -> !"SENDING".equals(status(task)));
        awaitStatus(task, "COMPLETED");

        assertThat(executions(task)).isEqualTo(1);
        assertThat(submits(task)).hasSize(1);
        JsonNode events = app("GET", "/api/tasks/" + task + "/events", INITIATOR, null).body();
        List<String> types = new ArrayList<>();
        events.forEach(e -> types.add(e.path("type").asString()));
        assertThat(types).containsSubsequence("CREATED", "FACT_RECEIVED", "FACT_COMPLETED");
    }

    @Test
    void doubleSubmitOfTheSameFormProducesOneOperation() {
        Map<String, Object> body = Map.of("requestKey", UUID.randomUUID().toString(), "kind", "PAYMENT",
                "recipient", "ООО Двойной щелчок", "amount", 10, "comment", "");

        var first = app("POST", "/api/tasks", INITIATOR, body);
        var second = app("POST", "/api/tasks", INITIATOR, body);

        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).isEqualTo(200);
        UUID task = UUID.fromString(first.body().path("id").asString());
        assertThat(second.body().path("id").asString()).isEqualTo(task.toString());
        awaitStatus(task, "COMPLETED");
        assertThat(executions(task)).isEqualTo(1);
    }

    @Test
    void responseLostAfterExecutionDoesNotCauseSecondExecution() {
        scenario("lost-response");

        UUID task = createTask(INITIATOR, "ООО Потерянный ответ");
        awaitStatus(task, "COMPLETED");

        // эмулятор получил операцию как минимум дважды, но исполнил один раз
        List<JsonNode> submits = submits(task);
        assertThat(submits.size()).isGreaterThanOrEqualTo(2);
        assertThat(submits.get(0).path("outcome").asString()).isEqualTo("RESPONSE_LOST_AFTER_EXECUTION");
        assertThat(executions(task)).isEqualTo(1);
        // у каждой попытки свой идентификатор, идентификатор операции один
        Set<String> attempts = new HashSet<>();
        submits.forEach(s -> attempts.add(s.path("attempt_id").asString()));
        assertThat(attempts).hasSize(submits.size());
    }

    @Test
    void outagePausesSendingAndRecoversWithoutLossOrDuplicates() {
        scenario("outage");
        List<UUID> tasks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            tasks.add(createTask(INITIATOR, "Недоступность " + i));
        }

        Awaitility.await().atMost(Duration.ofSeconds(40))
                .until(() -> "BLOCKED".equals(channel().path("state").asString()));
        assertThat(channel().path("incident").path("kind").asString()).isEqualTo("UNAVAILABLE");
        // задания не потеряны и не отклонены — они ждут
        for (UUID t : tasks) {
            assertThat(task(t).path("displayStatus").asString()).isEqualTo("DELAYED");
        }
        UUID during = createTask(INITIATOR, "Создано во время сбоя");
        tasks.add(during);

        scenario("normal");

        // канал восстанавливается сам, очередь уходит
        for (UUID t : tasks) {
            awaitStatus(t, "COMPLETED");
            assertThat(executions(t)).isEqualTo(1);
        }
        assertThat(channel().path("state").asString()).isEqualTo("OPEN");
    }

    @Test
    void timeoutIsRetriedAndDoesNotCauseSecondExecution() {
        // эмулятор отвечает позже, чем отправитель готов ждать
        scenario("timeout");
        UUID task = createTask(INITIATOR, "ООО Нет ответа");
        Awaitility.await().atMost(Duration.ofSeconds(40))
                .until(() -> "DELAYED".equals(task(task).path("displayStatus").asString()));

        scenario("normal");

        awaitStatus(task, "COMPLETED");
        assertThat(executions(task)).isEqualTo(1);
        // зависшее обращение эмулятор записывает в журнал, только когда оно завершится
        Awaitility.await().atMost(Duration.ofSeconds(20)).until(() -> submits(task).size() >= 2);
        assertThat(submits(task)).anyMatch(s -> "FAULT_HANG".equals(s.path("outcome").asString()));
    }

    @Test
    void accessFailureNeedsOperatorToResume() {
        scenario("access-denied");
        UUID task = createTask(INITIATOR, "ООО Нет доступа");

        Awaitility.await().atMost(Duration.ofSeconds(20))
                .until(() -> "BLOCKED".equals(channel().path("state").asString()));
        assertThat(channel().path("incident").path("kind").asString()).isEqualTo("ACCESS");
        // пока причина не устранена, возобновление не проходит
        assertThat(app("POST", "/api/ops/channel/resume", OPERATOR, null).status()).isEqualTo(409);
        assertThat(status(task)).isEqualTo("SENDING");

        scenario("normal");
        assertThat(app("POST", "/api/ops/channel/resume", OPERATOR, null).status()).isEqualTo(200);

        awaitStatus(task, "COMPLETED");
        assertThat(executions(task)).isEqualTo(1);
    }

    @Test
    void duplicateAndLateMessagesDoNotChangeTheOutcome() {
        // метки в получателе: результат отправляется дважды, а сообщение «получено» приходит позже результата
        UUID task = createTask(INITIATOR, "DUP LATE ООО Сообщения");
        awaitStatus(task, "COMPLETED");

        Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> {
            Set<String> seen = new HashSet<>();
            app("GET", "/api/tasks/" + task + "/exchange", OPERATOR, null).body().path("messages")
                    .forEach(m -> seen.add(m.path("disposition").asString()));
            return seen.contains("DUPLICATE") && seen.contains("STALE");
        });
        assertThat(status(task)).isEqualTo("COMPLETED");
        assertThat(executions(task)).isEqualTo(1);
    }

    @Test
    void contentRejectionGoesToInitiatorAndNothingIsExecuted() {
        UUID task = createTask(INITIATOR, "FAIL-CONTENT ООО");
        awaitStatus(task, "REJECTED");

        assertThat(task(task).path("reasonCategory").asString()).isEqualTo("CONTENT");
        assertThat(operation(task).path("operation").size()).isZero();
        assertThat(operation(task).path("executions").size()).isZero();
    }

    @Test
    void technicalRejectionGoesToOperatorAndResendUsesTheSameOperation() {
        scenario("technical-rejection");
        UUID task = createTask(INITIATOR, "ООО Технический отказ");
        awaitStatus(task, "OPERATOR_REVIEW");

        assertThat(app("POST", "/api/ops/tasks/" + task + "/resend", OPERATOR, null).status()).isEqualTo(200);
        awaitStatus(task, "COMPLETED");

        assertThat(submits(task)).hasSize(2);
        assertThat(executions(task)).isEqualTo(1);
    }

    @Test
    void failedExecutionIsFinalAndRetryIsANewOperation() {
        UUID task = createTask(INITIATOR, "EXEC-FAIL ООО");
        awaitStatus(task, "NOT_EXECUTED");
        String firstOperation = task(task).path("exchange").path("operationId").asString();

        var retry = app("POST", "/api/tasks", INITIATOR, Map.of("requestKey", UUID.randomUUID().toString(),
                "kind", "PAYMENT", "recipient", "ООО Исправлено", "amount", 250.75, "comment", "",
                "retryOf", task.toString()));
        UUID retryId = UUID.fromString(retry.body().path("id").asString());
        awaitStatus(retryId, "COMPLETED");

        assertThat(task(retryId).path("exchange").path("operationId").asString()).isNotEqualTo(firstOperation);
        assertThat(status(task)).isEqualTo("NOT_EXECUTED");
        assertThat(executions(task)).isEqualTo(1);
        assertThat(executions(retryId)).isEqualTo(1);
    }

    @Test
    void cancelBeforeExecutionPreventsExecution() {
        UUID task = createTask(INITIATOR, "SLOW ООО Отмена");
        awaitStatus(task, "ACCEPTED");

        assertThat(app("POST", "/api/tasks/" + task + "/cancel", INITIATOR, null).status()).isEqualTo(200);
        awaitStatus(task, "CANCELLED");

        assertThat(executions(task)).isZero();
        assertThat(operation(task).path("operation").get(0).path("state").asString()).isEqualTo("CANCELLED");
    }

    @Test
    void cancelAfterExecutionKeepsTheResult() {
        UUID task = createTask(INITIATOR, "ООО Поздняя отмена");
        awaitStatus(task, "COMPLETED");

        assertThat(app("POST", "/api/tasks/" + task + "/cancel", INITIATOR, null).status()).isEqualTo(409);
        assertThat(status(task)).isEqualTo("COMPLETED");
        assertThat(executions(task)).isEqualTo(1);
    }

    @Test
    void garbageResponseIsResolvedByStatusRequest() {
        scenario("garbage-response");
        UUID task = createTask(INITIATOR, "ООО Неразбираемый ответ");

        awaitStatus(task, "COMPLETED");

        assertThat(executions(task)).isEqualTo(1);
        boolean statusRequested = false;
        for (JsonNode r : operation(task).path("receipts")) {
            statusRequested |= "STATUS".equals(r.path("action").asString());
        }
        assertThat(statusRequested).isTrue();
    }

    @Test
    void reconciliationShowsBothSidesAgree() {
        UUID task = createTask(INITIATOR, "ООО Сверка");
        awaitStatus(task, "COMPLETED");

        // завершённое задание тоже можно сверить вручную
        var r = app("POST", "/api/ops/tasks/" + task + "/reconcile", OPERATOR, null);

        assertThat(r.body().path("verdict").asString()).isEqualTo("MATCH");
        assertThat(r.body().path("externalState").asString()).isEqualTo("COMPLETED");
        assertThat(r.body().path("executionCount").asInt()).isEqualTo(1);
    }

    /** Итоговая независимая проверка по данным эмулятора: ни одна операция не исполнена дважды. */
    @AfterAll
    static void noOperationWasExecutedTwice() throws Exception {
        if (!"true".equals(System.getenv("E2E")) || !Stack.reachable()) {
            return;
        }
        assertThat(emulator("GET", "/admin/stats", null).body().path("executedMoreThanOnce").asLong()).isZero();
        // если доступна база эмулятора, проверяем и напрямую по таблице исполнений
        String db = System.getenv("E2E_EMULATOR_DB_URL");
        if (db != null && !db.isBlank()) {
            try (var c = DriverManager.getConnection(db, Stack.env("E2E_EMULATOR_DB_USER", "postgres"),
                    Stack.env("E2E_EMULATOR_DB_PASSWORD", "postgres"));
                 var rs = c.createStatement().executeQuery(
                         "select count(*) from (select operation_id from execution group by operation_id "
                                 + "having count(*) > 1) x")) {
                rs.next();
                assertThat(rs.getLong(1)).isZero();
            }
        }
    }
}
