package ru.exchange.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.exchange.app.exchange.ChannelRecovery;
import ru.exchange.app.exchange.ReconcileService;
import ru.exchange.app.exchange.Reply;
import ru.exchange.app.support.FakeExternalSystem;
import ru.exchange.app.support.IntegrationTest;

/** Проверки по замечаниям приёмочного ревью. */
class AcceptanceFindingsTest extends IntegrationTest {
    @Autowired
    ChannelRecovery recovery;
    @Autowired
    ReconcileService reconcile;
    @Autowired
    ru.exchange.app.task.TaskRepository tasks;
    @Autowired
    ru.exchange.app.exchange.ChannelService channel;

    @Test
    void staffCanFindTaskByOperationIdAndByInitiator() {
        String operator = login("operator1");
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        createTask(login("initiator2"), "ООО Лютик");

        Response byOperation = get("/api/tasks?q=" + operationId(task), operator);
        Response byOwner = get("/api/tasks?q=" + URLEncoder.encode("Борис", StandardCharsets.UTF_8), operator);

        assertThat(byOperation.body().path("total").asLong()).isEqualTo(1);
        assertThat(byOperation.body().path("items").get(0).path("id").asString()).isEqualTo(task.toString());
        assertThat(byOwner.body().path("total").asLong()).isEqualTo(1);
        assertThat(byOwner.body().path("items").get(0).path("recipient").asString()).isEqualTo("ООО Лютик");
    }

    @Test
    void initiatorCannotSearchByOperationId() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");

        // идентификатор операции — сведения об обмене, инициатору они не раскрываются даже поиском
        assertThat(get("/api/tasks?q=" + operationId(task), anna).body().path("total").asLong()).isZero();
    }

    @Test
    void everyStatusSaysWhetherActionIsRequired() {
        String anna = login("initiator1");
        UUID completed = createTask(anna, "А");
        UUID cancelled = createTask(anna, "Б");
        post("/api/tasks/" + cancelled + "/cancel", anna, null);
        jdbc.sql("update delivery set next_attempt_at = now() + interval '1 hour' where task_id = ?")
                .param(cancelled).update();
        deliver();
        message(operationId(completed), 2, "COMPLETED");
        UUID pending = createTask(anna, "В");
        deliver();
        post("/api/tasks/" + pending + "/cancel", anna, null);

        for (UUID id : new UUID[] {completed, cancelled, pending}) {
            assertThat(get("/api/tasks/" + id, anna).body().path("hint").asString())
                    .contains("действий не требуется");
        }
    }

    @Test
    void initiatorHistoryHasNoOperatorTermsOrCodes() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        external.submitAlways(op -> Reply.of(Reply.Kind.CHANNEL_CONTRACT, 404, "ответ без описания ошибки"));
        deliver();
        external.submitAlways(op -> FakeExternalSystem.ok(op, 1, "RECEIVED"));
        recovery.resume("operator1");
        deliver();
        inbound.receive(json.writeValueAsString(Map.of("eventId", "e-9", "operationId",
                operationId(task).toString(), "seq", 2, "state", "FAILED",
                "result", Map.of("category", "CONTENT", "code", "INSUFFICIENT_FUNDS", "message",
                        "Недостаточно средств"))));

        String own = get("/api/tasks/" + task + "/events", anna).body().toString();
        String full = get("/api/tasks/" + task + "/events", login("operator1")).body().toString();

        assertThat(own).contains("Недостаточно средств").contains("нет связи с внешней системой");
        assertThat(own).doesNotContain("INSUFFICIENT_FUNDS").doesNotContain("контракт").doesNotContain("сбой канала №");
        // оператору те же подробности доступны
        assertThat(full).contains("INSUFFICIENT_FUNDS").contains("Не сходится контракт");
    }

    @Test
    void incidentJournalCountsTasksThatWaitedIncludingTheProbe() {
        String operator = login("operator1");
        String anna = login("initiator1");
        for (int i = 0; i < 3; i++) {
            createTask(anna, "Получатель " + i);
        }
        external.submitAlways(op -> Reply.of(Reply.Kind.CHANNEL_ACCESS, 403, "нет доступа"));
        deliver();
        external.submitAlways(op -> FakeExternalSystem.ok(op, 1, "RECEIVED"));

        post("/api/ops/channel/resume", operator, null);
        channel.returnDeferredIfDue();

        var incident = get("/api/ops/channel/incidents", operator).body().get(0);
        assertThat(incident.path("waitingAtClose").asInt()).isEqualTo(3);
        // отложенных проблем не было — в журнале о возврате ничего не сказано
        assertThat(incident.path("deferredReturned").asInt()).isZero();
    }

    @Test
    void automaticReconciliationDoesNotRepeatTheSameHistoryRecord() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        deliver();
        for (int i = 0; i < 5; i++) {
            external.onStatus(op -> FakeExternalSystem.ok(op, 1, "RECEIVED"));
            jdbc.sql("update task set next_reconcile_at = now() - interval '1 second'").update();
            reconcile.checkOverdueNow();
        }

        assertThat(external.count("STATUS")).isEqualTo(5);
        assertThat(count("select count(*) from task_event where task_id = ? and type = 'RECONCILE'", task))
                .isLessThanOrEqualTo(1);
    }

    @Test
    void tooLargeAmountIsExplained() {
        Response r = post("/api/tasks", login("initiator1"), Map.of("requestKey", "k-big", "kind", "PAYMENT",
                "recipient", "ООО", "amount", 1000000000000000L, "comment", ""));

        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().path("message").asString()).contains("слишком больш");
    }

    @Test
    void problemListAndSummaryShowDelayedTasksAsDelayed() {
        String operator = login("operator1");
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        external.submitAlways(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));
        for (int i = 0; i < 3; i++) {
            deliver();
        }

        var problem = get("/api/ops/problems?state=CURRENT", operator).body().path("items").get(0);
        var summary = get("/api/summary", operator).body();

        assertThat(problem.path("taskStatusLabel").asString()).isEqualTo("Задерживается");
        assertThat(summary.path("delayed").asLong()).isEqualTo(1);
        assertThat(summary.path("byStatus").path("SENDING").asLong()).isEqualTo(1);
        assertThat(get("/api/tasks/" + task, operator).body().path("exchange").path("channelBlocked").asBoolean())
                .isFalse();
    }

    @Test
    void csvReportUsesTheSameWordsAsTheScreen() throws Exception {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        deliver();
        message(operationId(task), 2, "COMPLETED");

        var http = java.net.http.HttpClient.newHttpClient();
        var res = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                        "http://localhost:" + port + "/api/report.csv?zone=Europe/Moscow"))
                .header("Authorization", "Bearer " + anna).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());

        assertThat(res.body()).contains("Оплата").doesNotContain("PAYMENT");
        // время — в часовом поясе пользователя и в привычном виде, без «T» и «Z»
        assertThat(res.body().lines().skip(1).findFirst().orElseThrow()).doesNotContain("T").doesNotContain("Z");
    }

    @Test
    void initiatorIsToldThatOperatorKnowsAboutTechnicalFailure() {
        String anna = login("initiator1");
        UUID technical = createTask(anna, "А");
        UUID content = createTask(anna, "Б");
        deliver();
        inbound.receive(json.writeValueAsString(Map.of("eventId", "e-t", "operationId",
                operationId(technical).toString(), "seq", 2, "state", "FAILED",
                "result", Map.of("category", "TECHNICAL", "code", "INTERNAL", "message", "Внутренний сбой"))));
        inbound.receive(json.writeValueAsString(Map.of("eventId", "e-c", "operationId",
                operationId(content).toString(), "seq", 2, "state", "FAILED",
                "result", Map.of("category", "CONTENT", "code", "FUNDS", "message", "Недостаточно средств"))));

        String technicalHint = get("/api/tasks/" + technical, anna).body().path("hint").asString();
        String contentHint = get("/api/tasks/" + content, anna).body().path("hint").asString();

        // статус финальный в обоих случаях; при технической причине сказано, что оператор в курсе
        assertThat(technicalHint).contains("оператор уведомлён").contains("повторите задание");
        assertThat(contentHint).doesNotContain("оператор").contains("повторите задание");
        assertThat(get("/api/tasks/" + technical + "/events", anna).body().toString())
                .contains("Анна Иванова (initiator1)");
    }

    @Test
    void manualIncidentClosesWithHonestRecordWhenTaskIsRejectedAgain() {
        String operator = login("operator1");
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        external.submitAlways(op -> FakeExternalSystem.error(Reply.Kind.REJECTED_TECHNICAL, 400, "не тот формат"));
        deliver();
        post("/api/ops/tasks/" + task + "/escalate", operator, Map.of("note", "похоже на сбой обмена"));
        assertThat(channel.isBlocked()).isTrue();

        // оператор возобновляет канал, ничего не исправив: внешняя система отвечает, но задание снова отвергает
        assertThat(post("/api/ops/channel/resume", operator, null).status()).isEqualTo(200);

        // канал открыт — одно задание не останавливает обмен всем; в журнале сказано, что произошло на самом деле
        assertThat(channel.isBlocked()).isFalse();
        String reason = get("/api/ops/channel/incidents", operator).body().get(0).path("closeReason").asString();
        assertThat(reason).contains("канал отвечает").contains("отвергла").doesNotContain("пробная отправка прошла");
        assertThat(status(task)).isEqualTo("OPERATOR_REVIEW");
        assertThat(count("select count(*) from problem where task_id = ? and kind = 'TECHNICAL_REJECTION' "
                + "and state = 'CURRENT'", task)).isEqualTo(1);
    }

    @Test
    void demoSeedCreatesFinishedTasksWithHistoryForLoadChecks() {
        tasks.seedFinished(200);

        assertThat(count("select count(*) from task")).isEqualTo(200);
        assertThat(count("select count(*) from delivery where state = 'DONE'")).isEqualTo(200);
        assertThat(count("select count(*) from task_event")).isEqualTo(200);
        assertThat(count("select count(distinct owner_id) from task")).isGreaterThan(1);
        // реестр выводится постранично, последняя страница неполная, за её пределами пусто
        String operator = login("operator1");
        Response last = get("/api/tasks?page=9&size=20", operator);
        assertThat(last.body().path("total").asLong()).isEqualTo(200);
        assertThat(last.body().path("items").size()).isEqualTo(20);
        assertThat(get("/api/tasks?page=10&size=20", operator).body().path("items").size()).isZero();
        assertThat(get("/api/tasks?size=1000", operator).body().path("items").size()).isEqualTo(100);
    }
}
