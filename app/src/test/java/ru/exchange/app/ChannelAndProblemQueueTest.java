package ru.exchange.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.exchange.app.exchange.ChannelService;
import ru.exchange.app.exchange.Reply;
import ru.exchange.app.support.FakeExternalSystem;
import ru.exchange.app.support.IntegrationTest;

/** Сбой канала как общая проблема (D05) и очереди проблем оператора «Текущие» / «Отложенные» (D06). */
class ChannelAndProblemQueueTest extends IntegrationTest {
    @Autowired
    ChannelService channel;

    private long problemOf(UUID task) {
        return jdbc.sql("select id from problem where task_id = ? and state <> 'CLOSED'")
                .param(task).query(Long.class).single();
    }

    private UUID taskWithTechnicalRejection(String token) {
        UUID task = createTask(token, "ООО Ромашка");
        external.onSubmit(op -> FakeExternalSystem.error(Reply.Kind.REJECTED_TECHNICAL, 400, "не тот формат"));
        deliver();
        return task;
    }

    // --- сбой канала ---

    @Test
    void accessErrorOpensOneIncidentAndPausesSendingForAllTasks() {
        String anna = login("initiator1");
        UUID first = createTask(anna, "А");
        UUID second = createTask(anna, "Б");
        external.submitAlways(op -> Reply.of(Reply.Kind.CHANNEL_ACCESS, 403, "ответ без описания ошибки"));

        deliver();

        assertThat(count("select count(*) from channel_incident where closed_at is null and kind = 'ACCESS'"))
                .isEqualTo(1);
        // задания не отклонены и не стали проблемами: они ждут
        assertThat(status(first)).isEqualTo("SENDING");
        assertThat(status(second)).isEqualTo("SENDING");
        assertThat(count("select count(*) from problem")).isZero();
        long callsBefore = external.count("SUBMIT");
        assertThat(deliver()).isZero();
        assertThat(external.count("SUBMIT")).isEqualTo(callsBefore);
        Response view = get("/api/tasks/" + first, anna);
        assertThat(view.body().path("displayStatus").asString()).isEqualTo("DELAYED");
        assertThat(view.body().path("hint").asString()).contains("Нет связи");
        assertThat(count("select count(*) from task_event where task_id = ? and type = 'CHANNEL_BLOCKED'", first))
                .isEqualTo(1);
    }

    @Test
    void tasksCreatedDuringIncidentAreAcceptedAndSentAfterResume() {
        String anna = login("initiator1");
        String operator = login("operator1");
        createTask(anna, "А");
        external.submitAlways(op -> Reply.of(Reply.Kind.CHANNEL_ACCESS, 401, "нет доступа"));
        deliver();

        UUID during = createTask(anna, "Б");
        assertThat(status(during)).isEqualTo("SENDING");

        // причина не устранена: возобновление не проходит, сбой остаётся
        external.ping(Reply.of(Reply.Kind.CHANNEL_ACCESS, 401, "нет доступа"));
        assertThat(post("/api/ops/channel/resume", operator, null).status()).isEqualTo(409);
        assertThat(channel.isBlocked()).isTrue();

        // причина устранена
        external.ping(Reply.of(Reply.Kind.OK, 200, null));
        external.submitAlways(op -> FakeExternalSystem.ok(op, 1, "RECEIVED"));
        assertThat(post("/api/ops/channel/resume", operator, null).status()).isEqualTo(200);
        worker.runOnce();

        assertThat(channel.isBlocked()).isFalse();
        assertThat(count("select count(*) from task where status = 'ACCEPTED'")).isEqualTo(2);
        var journal = get("/api/ops/channel/incidents", operator).body();
        assertThat(journal.get(0).path("closedBy").asString()).isEqualTo("operator1");
        assertThat(journal.get(0).path("waitingAtClose").asInt()).isEqualTo(2);
    }

    @Test
    void singleTemporaryErrorIsNotAnIncidentButSeveralInARowAre() {
        String anna = login("initiator1");
        for (int i = 0; i < 6; i++) {
            createTask(anna, "Получатель " + i);
        }
        external.onSubmit(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));
        jdbc.sql("update delivery set next_attempt_at = now() + interval '1 hour'").update();
        jdbc.sql("update delivery set next_attempt_at = now() where task_id = (select id from task order by number limit 1)")
                .update();
        worker.runOnce();
        assertThat(channel.isBlocked()).isFalse();

        external.submitAlways(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));
        deliver();

        assertThat(count("select count(*) from channel_incident where closed_at is null and kind = 'UNAVAILABLE'"))
                .isEqualTo(1);
        assertThat(count("select count(*) from problem")).isZero();
    }

    @Test
    void unavailabilityIsRecoveredAutomaticallyByProbe() {
        createTask(login("initiator1"), "А");
        external.submitAlways(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));
        for (int i = 0; i < 5; i++) {
            deliver();
        }
        assertThat(channel.isBlocked()).isTrue();

        external.ping(Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));
        channel.probeIfDue(external);
        assertThat(channel.isBlocked()).isTrue();

        external.ping(Reply.of(Reply.Kind.OK, 200, null));
        external.submitAlways(op -> FakeExternalSystem.ok(op, 1, "RECEIVED"));
        channel.probeIfDue(external);
        worker.runOnce();

        assertThat(channel.isBlocked()).isFalse();
        assertThat(count("select count(*) from task where status = 'ACCEPTED'")).isEqualTo(1);
        assertThat(count("select count(*) from channel_incident where closed_by = 'система'")).isEqualTo(1);
    }

    @Test
    void accessIncidentIsNotClosedByAutomaticProbe() {
        createTask(login("initiator1"), "А");
        external.submitAlways(op -> Reply.of(Reply.Kind.CHANNEL_ACCESS, 403, "нет доступа"));
        deliver();

        channel.probeIfDue(external);

        assertThat(channel.isBlocked()).isTrue();
        assertThat(external.count("PING")).isZero();
    }

    @Test
    void operatorCanReclassifyTechnicalRejectionAsChannelIncident() {
        String operator = login("operator1");
        UUID task = taskWithTechnicalRejection(login("initiator1"));

        assertThat(post("/api/ops/tasks/" + task + "/escalate", operator, Map.of("note", "сменился адрес")).status())
                .isEqualTo(200);

        assertThat(status(task)).isEqualTo("SENDING");
        assertThat(channel.isBlocked()).isTrue();
        assertThat(count("select count(*) from problem where state <> 'CLOSED'")).isZero();
        assertThat(count("select count(*) from channel_incident where kind = 'CONTRACT' and opened_by = 'operator1'"))
                .isEqualTo(1);
    }

    // --- очереди проблем ---

    @Test
    void deferringRequiresReasonAndDoesNotChangeTaskStatus() {
        String operator = login("operator1");
        String anna = login("initiator1");
        UUID task = taskWithTechnicalRejection(anna);
        long problem = problemOf(task);

        assertThat(post("/api/ops/problems/" + problem + "/defer", operator, Map.of("note", "")).status())
                .isEqualTo(400);
        assertThat(post("/api/ops/problems/" + problem + "/defer", operator,
                Map.of("note", "Ждём ответа поставщика")).status()).isEqualTo(200);

        // проблема в отложенных, задание — в прежнем фактическом статусе, в отчёте его нет
        assertThat(get("/api/ops/problems?state=CURRENT", operator).body().path("items").size()).isZero();
        var deferred = get("/api/ops/problems?state=DEFERRED", operator).body().path("items").get(0);
        assertThat(deferred.path("deferReason").asString()).isEqualTo("Ждём ответа поставщика");
        assertThat(deferred.path("deferredBy").asString()).isEqualTo("operator1");
        assertThat(status(task)).isEqualTo("OPERATOR_REVIEW");
        assertThat(get("/api/report", anna).body().path("completed").asLong()).isZero();
        assertThat(get("/api/tasks/" + task, anna).body().path("statusLabel").asString())
                .isEqualTo("Разбирается оператором");
    }

    @Test
    void deferredProblemCanBeReturnedManually() {
        String operator = login("operator1");
        long problem = problemOf(taskWithTechnicalRejection(login("initiator1")));
        post("/api/ops/problems/" + problem + "/defer", operator, Map.of("note", "позже"));

        assertThat(post("/api/ops/problems/" + problem + "/return", operator, null).status()).isEqualTo(200);
        assertThat(post("/api/ops/problems/" + problem + "/return", operator, null).status()).isEqualTo(409);

        assertThat(get("/api/ops/problems?state=CURRENT", operator).body().path("items").size()).isEqualTo(1);
        var log = get("/api/ops/problems/" + problem + "/log", operator).body();
        assertThat(log.size()).isEqualTo(3);
        assertThat(log.get(1).path("action").asString()).isEqualTo("DEFERRED");
        assertThat(log.get(2).path("action").asString()).isEqualTo("RETURNED");
    }

    @Test
    void deferredProblemClosesItselfWhenCauseDisappears() {
        String operator = login("operator1");
        UUID task = taskWithTechnicalRejection(login("initiator1"));
        long problem = problemOf(task);
        post("/api/ops/problems/" + problem + "/defer", operator, Map.of("note", "позже"));

        post("/api/ops/tasks/" + task + "/resend", operator, null);
        deliver();

        assertThat(status(task)).isEqualTo("ACCEPTED");
        assertThat(count("select count(*) from problem where id = ? and state = 'CLOSED'", problem)).isEqualTo(1);
        // в истории задания видна вся цепочка действий
        assertThat(count("select count(*) from task_event where task_id = ? and type in "
                + "('PROBLEM_OPENED', 'PROBLEM_DEFERRED', 'PROBLEM_CLOSED')", task)).isEqualTo(3);
    }

    @Test
    void problemsDeferredDuringIncidentReturnAutomaticallyAfterRecovery() {
        String operator = login("operator1");
        String anna = login("initiator1");
        long before = problemOf(taskWithTechnicalRejection(anna));
        post("/api/ops/problems/" + before + "/defer", operator, Map.of("note", "отложено в спокойное время"));
        long during = problemOf(taskWithTechnicalRejection(anna));

        channel.open(ChannelService.IncidentKind.ACCESS, 403, "нет доступа", null, "система");
        post("/api/ops/problems/" + during + "/defer", operator, Map.of("note", "разберу после сбоя"));
        channel.close("operator1", "устранено");
        channel.returnDeferredIfDue();

        // вернулась только проблема, отложенная во время сбоя
        var current = get("/api/ops/problems?state=CURRENT", operator).body().path("items");
        assertThat(current.size()).isEqualTo(1);
        assertThat(current.get(0).path("id").asLong()).isEqualTo(during);
        assertThat(get("/api/ops/problems?state=DEFERRED", operator).body().path("items").get(0).path("id").asLong())
                .isEqualTo(before);
        var log = get("/api/ops/problems/" + during + "/log", operator).body();
        assertThat(log.get(log.size() - 1).path("note").asString()).contains("после восстановления канала");
        assertThat(log.get(log.size() - 1).path("actor").asString()).isEqualTo("система");
    }

    @Test
    void selfClosingProblemCannotBeClosedManually() {
        String operator = login("operator1");
        long problem = problemOf(taskWithTechnicalRejection(login("initiator1")));

        assertThat(post("/api/ops/problems/" + problem + "/close", operator, null).status()).isEqualTo(409);
        assertThat(count("select count(*) from problem where state = 'CURRENT'")).isEqualTo(1);
    }

    @Test
    void summaryShowsQueuesAndChannelState() {
        String operator = login("operator1");
        long problem = problemOf(taskWithTechnicalRejection(login("initiator1")));
        post("/api/ops/problems/" + problem + "/defer", operator, Map.of("note", "позже"));
        taskWithTechnicalRejection(login("initiator1"));

        var summary = get("/api/summary", login("manager1")).body();

        assertThat(summary.path("problems").path("current").asLong()).isEqualTo(1);
        assertThat(summary.path("problems").path("deferred").asLong()).isEqualTo(1);
        assertThat(summary.path("byStatus").path("OPERATOR_REVIEW").asLong()).isEqualTo(2);
        assertThat(summary.path("channel").path("state").asString()).isEqualTo("OPEN");
    }
}
