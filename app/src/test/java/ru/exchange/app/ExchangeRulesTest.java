package ru.exchange.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.exchange.app.exchange.Reply;
import ru.exchange.app.support.FakeExternalSystem;
import ru.exchange.app.support.IntegrationTest;

/** Правила обмена: что считается фактом, как обрабатываются повторы, задержки и отказы (D02–D05). */
class ExchangeRulesTest extends IntegrationTest {

    // --- D02: «Выполнено» только по результату ---

    @Test
    void acknowledgementMeansAcceptedNotCompleted() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");

        deliver();

        Response view = get("/api/tasks/" + task, anna);
        assertThat(view.body().path("status").asString()).isEqualTo("ACCEPTED");
        assertThat(view.body().path("statusLabel").asString()).isEqualTo("Принято в работу");
        assertThat(view.body().path("actionRequired").asBoolean()).isFalse();
        assertThat(get("/api/report", anna).body().path("completed").asLong()).isZero();
    }

    @Test
    void completedOnlyAfterResultAndOnlyThenInReport() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        deliver();

        message(operationId(task), 2, "COMPLETED");

        assertThat(status(task)).isEqualTo("COMPLETED");
        Response report = get("/api/report", anna);
        assertThat(report.body().path("completed").asLong()).isEqualTo(1);
        assertThat(report.body().path("items").get(0).path("number").asLong())
                .isEqualTo(get("/api/tasks/" + task, anna).body().path("number").asLong());
    }

    @Test
    void notExecutedRejectedAndCancelledTasksAreNotInReport() {
        String anna = login("initiator1");
        UUID failed = createTask(anna, "А");
        UUID rejected = createTask(anna, "Б");
        external.onSubmit(op -> FakeExternalSystem.ok(op, 1, "RECEIVED"))
                .onSubmit(op -> FakeExternalSystem.error(Reply.Kind.REJECTED_CONTENT, 422, "нет получателя"));
        jdbc.sql("update delivery set next_attempt_at = now() - interval '1 second' where task_id = ?")
                .param(failed).update();
        worker.runOnce();
        message(operationId(failed), 2, "FAILED");

        assertThat(List.of(status(failed), status(rejected))).containsExactlyInAnyOrder("NOT_EXECUTED", "REJECTED");
        assertThat(get("/api/report", anna).body().path("completed").asLong()).isZero();
    }

    // --- D03, D04: постоянный идентификатор операции, свой идентификатор у каждой попытки ---

    @Test
    void retriesKeepOperationIdAndUseNewAttemptIdEachTime() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        external.onSubmit(op -> Reply.of(Reply.Kind.TEMPORARY, 0, "истекло время ожидания"))
                .onSubmit(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));

        deliver();
        deliver();
        deliver();

        var submits = external.calls.stream().filter(c -> c.kind().equals("SUBMIT")).toList();
        assertThat(submits).hasSize(3);
        assertThat(submits).allMatch(c -> c.operationId().equals(operationId(task)));
        assertThat(submits.stream().map(FakeExternalSystem.Call::attemptId).distinct()).hasSize(3);
        assertThat(count("select count(distinct attempt_id) from delivery_attempt where task_id = ?", task))
                .isEqualTo(3);
        assertThat(status(task)).isEqualTo("ACCEPTED");
    }

    @Test
    void lostResponseAfterExecutionIsRecoveredByRedelivery() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        // первая попытка: внешняя система исполнила операцию, но ответ потерян
        external.onSubmit(op -> Reply.of(Reply.Kind.TEMPORARY, 502, "ответ без описания ошибки"))
                .onSubmit(op -> FakeExternalSystem.alreadyKnown(op, 2, "COMPLETED"));

        deliver();
        assertThat(status(task)).isEqualTo("SENDING");
        deliver();

        assertThat(status(task)).isEqualTo("COMPLETED");
        assertThat(count("select count(*) from delivery where task_id = ? and state = 'DONE'", task)).isEqualTo(1);
        assertThat(deliver()).isZero();
    }

    @Test
    void redeliveryStopsEvenWhenAnswerBringsNothingNew() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        external.onSubmit(op -> Reply.of(Reply.Kind.TEMPORARY, 0, "истекло время ожидания"));
        deliver();
        // результат успел прийти сообщением раньше, чем повтор доставки получил ответ
        message(operationId(task), 2, "COMPLETED");
        jdbc.sql("update delivery set state = 'PENDING' where task_id = ?").param(task).update();
        external.onSubmit(op -> FakeExternalSystem.alreadyKnown(op, 2, "COMPLETED"));

        deliver();

        assertThat(status(task)).isEqualTo("COMPLETED");
        assertThat(deliver()).isZero();
    }

    // --- D04: актуальность по номеру состояния источника, а не по времени прихода ---

    @Test
    void repeatedMessageIsStoredButNotAppliedTwice() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        deliver();
        String eventId = UUID.randomUUID().toString();

        assertThat(message(operationId(task), 2, "COMPLETED", eventId)).isEqualTo("APPLIED");
        assertThat(message(operationId(task), 2, "COMPLETED", eventId)).isEqualTo("DUPLICATE");

        assertThat(status(task)).isEqualTo("COMPLETED");
        assertThat(count("select count(*) from inbound_message where task_id = ?", task)).isEqualTo(2);
        assertThat(count("select count(*) from task_event where task_id = ? and type = 'FACT_COMPLETED'", task))
                .isEqualTo(1);
    }

    @Test
    void lateMessageCreatedEarlierDoesNotOverrideNewerState() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        external.onSubmit(op -> Reply.of(Reply.Kind.TEMPORARY, 0, "истекло время ожидания"));
        deliver();

        // результат (№ 2) пришёл раньше сообщения о получении (№ 1)
        assertThat(message(operationId(task), 2, "COMPLETED")).isEqualTo("APPLIED");
        assertThat(message(operationId(task), 1, "RECEIVED")).isEqualTo("STALE");

        assertThat(status(task)).isEqualTo("COMPLETED");
        assertThat(count("select count(*) from inbound_message where task_id = ? and disposition = 'STALE'", task))
                .isEqualTo(1);
        assertThat(count("select count(*) from task_event where task_id = ? and type = 'MESSAGE_STALE'", task))
                .isEqualTo(1);
    }

    @Test
    void finalStatusIsNeverOverwritten() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        deliver();
        message(operationId(task), 2, "COMPLETED");

        assertThat(message(operationId(task), 3, "FAILED")).isEqualTo("STALE");
        assertThat(message(operationId(task), 4, "CANCELLED")).isEqualTo("STALE");

        assertThat(status(task)).isEqualTo("COMPLETED");
        // противоречащие сведения не применяются, но и не теряются: оператор видит расхождение
        assertThat(count("select count(*) from problem where task_id = ? and kind = 'FACT_CONFLICT'", task))
                .isEqualTo(1);
    }

    // --- D05: временные ошибки повторяются без ограничения; отказы — нет ---

    @Test
    void temporaryErrorsAreRetriedWithoutLimitAndShownToOperatorAfterThreshold() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        external.submitAlways(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));
        for (int i = 0; i < 12; i++) {
            deliver();
        }

        assertThat(external.count("SUBMIT")).isEqualTo(12);
        assertThat(status(task)).isEqualTo("SENDING");
        assertThat(get("/api/tasks/" + task, anna).body().path("displayStatus").asString()).isEqualTo("DELAYED");
        assertThat(count("select count(*) from delivery where task_id = ? and state = 'PENDING'", task)).isEqualTo(1);
        assertThat(count("select count(*) from problem where task_id = ? and kind = 'DELIVERY_STALLED' "
                + "and state = 'CURRENT'", task)).isEqualTo(1);

        // причина исчезла — проблема закрывается сама
        external.submitAlways(op -> FakeExternalSystem.ok(op, 1, "RECEIVED"));
        deliver();

        assertThat(status(task)).isEqualTo("ACCEPTED");
        assertThat(count("select count(*) from problem where task_id = ? and state = 'CLOSED'", task)).isEqualTo(1);
    }

    @Test
    void contentRejectionGoesToInitiatorAndIsNotRetried() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        external.onSubmit(op -> FakeExternalSystem.error(Reply.Kind.REJECTED_CONTENT, 422, "Получатель не найден"));

        deliver();

        Response view = get("/api/tasks/" + task, anna);
        assertThat(view.body().path("status").asString()).isEqualTo("REJECTED");
        assertThat(view.body().path("actionRequired").asBoolean()).isTrue();
        assertThat(view.body().path("canRetry").asBoolean()).isTrue();
        assertThat(view.body().path("hint").asString()).contains("Получатель не найден");
        assertThat(deliver()).isZero();
        assertThat(count("select count(*) from problem")).isZero();
    }

    @Test
    void technicalRejectionGoesToOperatorWhoCanResend() {
        String anna = login("initiator1");
        String operator = login("operator1");
        UUID task = createTask(anna, "ООО Ромашка");
        external.onSubmit(op -> FakeExternalSystem.error(Reply.Kind.REJECTED_TECHNICAL, 400, "не тот формат"));

        deliver();

        Response view = get("/api/tasks/" + task, anna);
        assertThat(view.body().path("status").asString()).isEqualTo("OPERATOR_REVIEW");
        assertThat(view.body().path("actionRequired").asBoolean()).isFalse();
        assertThat(deliver()).isZero();
        assertThat(get("/api/ops/problems?state=CURRENT", operator).body().path("items").get(0).path("kind")
                .asString()).isEqualTo("TECHNICAL_REJECTION");

        assertThat(post("/api/ops/tasks/" + task + "/resend", operator, null).status()).isEqualTo(200);
        deliver();

        assertThat(status(task)).isEqualTo("ACCEPTED");
        assertThat(external.calls).allMatch(c -> c.operationId().equals(operationId(task)));
        assertThat(count("select count(*) from problem where state <> 'CLOSED'")).isZero();
    }

    @Test
    void operatorCanHandTechnicalRejectionOverToInitiatorButOnlyWithExplanation() {
        String anna = login("initiator1");
        String operator = login("operator1");
        UUID task = createTask(anna, "ООО Ромашка");
        external.onSubmit(op -> FakeExternalSystem.error(Reply.Kind.REJECTED_TECHNICAL, 400, "не тот формат"));
        deliver();

        assertThat(post("/api/ops/tasks/" + task + "/hand-over", operator, Map.of("note", " ")).status())
                .isEqualTo(400);
        assertThat(post("/api/ops/tasks/" + task + "/hand-over", operator,
                Map.of("note", "Неверный код валюты")).status()).isEqualTo(200);

        Response view = get("/api/tasks/" + task, anna);
        assertThat(view.body().path("status").asString()).isEqualTo("REJECTED");
        assertThat(view.body().path("hint").asString()).contains("Неверный код валюты");
        assertThat(count("select count(*) from problem where state <> 'CLOSED'")).isZero();
    }

    @Test
    void operatorCannotResendTaskThatIsAcceptedOrFinished() {
        String operator = login("operator1");
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        deliver();

        assertThat(post("/api/ops/tasks/" + task + "/resend", operator, null).status()).isEqualTo(409);
        assertThat(post("/api/ops/tasks/" + task + "/send-now", operator, null).status()).isEqualTo(409);
        message(operationId(task), 2, "COMPLETED");
        assertThat(post("/api/ops/tasks/" + task + "/resend", operator, null).status()).isEqualTo(409);
        assertThat(external.count("SUBMIT")).isEqualTo(1);
    }

    @Test
    void notExecutedIsFinalAndTechnicalReasonIsShownToOperatorForInformation() {
        String anna = login("initiator1");
        String operator = login("operator1");
        UUID task = createTask(anna, "ООО Ромашка");
        deliver();

        inbound.receive(json.writeValueAsString(Map.of("eventId", "e-1", "operationId",
                operationId(task).toString(), "seq", 2, "state", "FAILED",
                "result", Map.of("category", "TECHNICAL", "code", "INTERNAL", "message", "Внутренний сбой"))));

        Response view = get("/api/tasks/" + task, anna);
        assertThat(view.body().path("status").asString()).isEqualTo("NOT_EXECUTED");
        assertThat(view.body().path("canRetry").asBoolean()).isTrue();
        assertThat(deliver()).isZero();
        var problem = get("/api/ops/problems?state=CURRENT", operator).body().path("items").get(0);
        assertThat(problem.path("kind").asString()).isEqualTo("TECHNICAL_FAILURE_INFO");
        assertThat(post("/api/ops/tasks/" + task + "/resend", operator, null).status()).isEqualTo(409);

        assertThat(post("/api/ops/problems/" + problem.path("id").asLong() + "/close", operator,
                Map.of("note", "Разобрался")).status()).isEqualTo(200);
        assertThat(status(task)).isEqualTo("NOT_EXECUTED");
    }

    @Test
    void notExecutedForContentReasonDoesNotBotherOperator() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        deliver();

        inbound.receive(json.writeValueAsString(Map.of("eventId", "e-2", "operationId",
                operationId(task).toString(), "seq", 2, "state", "FAILED",
                "result", Map.of("category", "CONTENT", "code", "FUNDS", "message", "Недостаточно средств"))));

        assertThat(status(task)).isEqualTo("NOT_EXECUTED");
        assertThat(count("select count(*) from problem")).isZero();
    }

    @Test
    void unparseableReplyOpensProblemAndIsResolvedByStatusRequest() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        external.onSubmit(op -> Reply.of(Reply.Kind.UNPARSEABLE, 200, "ответ не удалось разобрать"));
        external.onStatus(op -> FakeExternalSystem.ok(op, 1, "RECEIVED"));

        deliver();

        assertThat(external.count("STATUS")).isEqualTo(1);
        assertThat(status(task)).isEqualTo("ACCEPTED");
        assertThat(count("select count(*) from problem where task_id = ? and kind = 'UNKNOWN_OUTCOME' "
                + "and state = 'CLOSED'", task)).isEqualTo(1);
        assertThat(deliver()).isZero();
    }

    @Test
    void unparseableIncomingMessageIsKeptAndShownToOperator() {
        createTask(login("initiator1"), "ООО Ромашка");

        assertThat(inbound.receive("%%% не JSON %%%")).isEqualTo("UNPARSEABLE");
        assertThat(inbound.receive("{\"eventId\":\"x\",\"seq\":1}")).isEqualTo("UNPARSEABLE");

        assertThat(count("select count(*) from inbound_message where disposition = 'UNPARSEABLE'")).isEqualTo(2);
        var items = get("/api/ops/problems?state=CURRENT", login("operator1")).body().path("items");
        assertThat(items.size()).isEqualTo(2);
        assertThat(items.get(0).path("inboundRaw").asString()).contains("не JSON");
    }

    @Test
    void messageAboutUnknownOperationIsKeptAndShownToOperator() {
        assertThat(message(UUID.randomUUID(), 1, "RECEIVED")).isEqualTo("UNKNOWN_OPERATION");

        assertThat(count("select count(*) from problem where kind = 'UNPROCESSED_MESSAGE' and state = 'CURRENT'"))
                .isEqualTo(1);
    }

    // --- D07: сверка ---

    @Test
    void reconciliationAppliesFactMissedByUs() {
        String operator = login("operator1");
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        deliver();
        // сообщение о результате потерялось; внешняя система на запрос состояния сообщает «исполнено»
        external.onStatus(op -> FakeExternalSystem.ok(op, 2, "COMPLETED"));

        Response r = post("/api/ops/tasks/" + task + "/reconcile", operator, null);

        assertThat(r.body().path("verdict").asString()).isEqualTo("FIXED");
        assertThat(r.body().path("executionCount").asInt()).isEqualTo(1);
        assertThat(status(task)).isEqualTo("COMPLETED");
        assertThat(count("select count(*) from task_event where task_id = ? and type = 'RECONCILE'", task))
                .isEqualTo(1);
    }

    @Test
    void reconciliationReportsMismatchItCannotFix() {
        String operator = login("operator1");
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        deliver();
        // у нас «Принято в работу», а внешняя система операции не знает

        Response r = post("/api/ops/tasks/" + task + "/reconcile", operator, null);

        assertThat(r.body().path("verdict").asString()).isEqualTo("MISMATCH");
        assertThat(status(task)).isEqualTo("ACCEPTED");
    }

    @Test
    void massReconciliationCoversUnfinishedSentTasks() {
        String operator = login("operator1");
        String anna = login("initiator1");
        UUID sent = createTask(anna, "А");
        deliver();
        UUID notSent = createTask(anna, "Б");
        external.onStatus(op -> FakeExternalSystem.ok(op, 2, "COMPLETED"));

        Response r = post("/api/ops/reconcile", operator, null);

        assertThat(r.body().size()).isEqualTo(1);
        assertThat(r.body().get(0).path("taskId").asString()).isEqualTo(sent.toString());
        assertThat(status(sent)).isEqualTo("COMPLETED");
        assertThat(status(notSent)).isEqualTo("SENDING");
    }
}
