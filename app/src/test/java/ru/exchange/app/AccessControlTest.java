package ru.exchange.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.exchange.app.exchange.Reply;
import ru.exchange.app.support.FakeExternalSystem;
import ru.exchange.app.support.IntegrationTest;

/** D07: возможности инициатора, оператора и наблюдателя не смешиваются; проверка — на сервере. */
class AccessControlTest extends IntegrationTest {

    @Test
    void requestsWithoutLoginAreRejected() {
        assertThat(get("/api/tasks", null).status()).isEqualTo(401);
        assertThat(get("/api/ops/problems", null).status()).isEqualTo(401);
        assertThat(get("/api/tasks", "wrong-token").status()).isEqualTo(401);
        assertThat(post("/api/auth/login", null, Map.of("login", "initiator1", "password", "wrong")).status())
                .isEqualTo(401);
    }

    @Test
    void initiatorSeesOnlyOwnTasks() {
        String anna = login("initiator1");
        String boris = login("initiator2");
        UUID annaTask = createTask(anna, "ООО Ромашка");
        createTask(boris, "ООО Лютик");

        assertThat(get("/api/tasks", anna).body().path("total").asLong()).isEqualTo(1);
        assertThat(get("/api/tasks/" + annaTask, boris).status()).isEqualTo(404);
        assertThat(get("/api/tasks/" + annaTask + "/events", boris).status()).isEqualTo(404);
        assertThat(post("/api/tasks/" + annaTask + "/cancel", boris, null).status()).isEqualTo(404);
        assertThat(status(annaTask)).isEqualTo("SENDING");
    }

    @Test
    void initiatorHasNoAccessToExchangeDetailsAndOperatorWorkplace() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");

        assertThat(get("/api/tasks/" + task, anna).body().path("exchange").isNull()).isTrue();
        assertThat(get("/api/tasks/" + task + "/exchange", anna).status()).isEqualTo(403);
        assertThat(get("/api/ops/problems", anna).status()).isEqualTo(403);
        assertThat(get("/api/ops/channel", anna).status()).isEqualTo(403);
        assertThat(get("/api/summary", anna).status()).isEqualTo(403);
        assertThat(post("/api/ops/channel/resume", anna, null).status()).isEqualTo(403);
        assertThat(post("/api/ops/tasks/" + task + "/reconcile", anna, null).status()).isEqualTo(403);
        assertThat(post("/api/ops/reconcile", anna, null).status()).isEqualTo(403);
    }

    @Test
    void initiatorDoesNotSeeTechnicalHistoryRecords() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        deliver();

        var own = get("/api/tasks/" + task + "/events", anna).body();
        var full = get("/api/tasks/" + task + "/events", login("operator1")).body();

        assertThat(own).allMatch(e -> !e.path("technical").asBoolean());
        assertThat(full.size()).isGreaterThan(own.size());
    }

    @Test
    void operatorCannotCreateOrCancelTasks() {
        String operator = login("operator1");
        UUID task = createTask(login("initiator1"), "ООО Ромашка");

        assertThat(post("/api/tasks", operator, taskBody("op-key", "ООО Ромашка")).status()).isEqualTo(403);
        assertThat(post("/api/tasks/" + task + "/cancel", operator, null).status()).isEqualTo(403);
        assertThat(count("select count(*) from task")).isEqualTo(1);
        assertThat(status(task)).isEqualTo("SENDING");
    }

    @Test
    void observerReadsEverythingButCannotAct() {
        String observer = login("manager1");
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        external.onSubmit(op -> FakeExternalSystem.error(Reply.Kind.REJECTED_TECHNICAL, 400, "не тот формат"));
        deliver();
        long problem = jdbc.sql("select id from problem where task_id = ?").param(task).query(Long.class).single();

        // чтение
        assertThat(get("/api/tasks", observer).body().path("total").asLong()).isEqualTo(1);
        assertThat(get("/api/tasks/" + task, observer).body().path("exchange").path("operationId").asString())
                .isEqualTo(operationId(task).toString());
        assertThat(get("/api/tasks/" + task + "/exchange", observer).status()).isEqualTo(200);
        assertThat(get("/api/ops/problems", observer).status()).isEqualTo(200);
        assertThat(get("/api/ops/channel", observer).status()).isEqualTo(200);
        assertThat(get("/api/ops/channel/incidents", observer).status()).isEqualTo(200);
        assertThat(get("/api/summary", observer).status()).isEqualTo(200);
        assertThat(get("/api/report", observer).status()).isEqualTo(200);

        // действия
        assertThat(post("/api/tasks", observer, taskBody("obs-key", "ООО")).status()).isEqualTo(403);
        assertThat(post("/api/tasks/" + task + "/cancel", observer, null).status()).isEqualTo(403);
        assertThat(post("/api/ops/problems/" + problem + "/defer", observer, Map.of("note", "x")).status())
                .isEqualTo(403);
        assertThat(post("/api/ops/problems/" + problem + "/return", observer, null).status()).isEqualTo(403);
        assertThat(post("/api/ops/problems/" + problem + "/close", observer, null).status()).isEqualTo(403);
        assertThat(post("/api/ops/tasks/" + task + "/resend", observer, null).status()).isEqualTo(403);
        assertThat(post("/api/ops/tasks/" + task + "/send-now", observer, null).status()).isEqualTo(403);
        assertThat(post("/api/ops/tasks/" + task + "/hand-over", observer, Map.of("note", "x")).status())
                .isEqualTo(403);
        assertThat(post("/api/ops/tasks/" + task + "/escalate", observer, null).status()).isEqualTo(403);
        assertThat(post("/api/ops/tasks/" + task + "/reconcile", observer, null).status()).isEqualTo(403);
        assertThat(post("/api/ops/reconcile", observer, null).status()).isEqualTo(403);
        assertThat(post("/api/ops/channel/resume", observer, null).status()).isEqualTo(403);

        assertThat(status(task)).isEqualTo("OPERATOR_REVIEW");
        assertThat(count("select count(*) from problem where state = 'CURRENT'")).isEqualTo(1);
    }

    @Test
    void messagesFromExternalSystemRequireItsKey() {
        // запрос без ключа внешней системы: сообщение не принимается и не сохраняется
        assertThat(post("/api/external/events", null, Map.of("eventId", "e", "operationId",
                UUID.randomUUID().toString(), "seq", 1, "state", "RECEIVED")).status()).isEqualTo(401);
        assertThat(count("select count(*) from inbound_message")).isZero();
    }

    @Test
    void reportOfInitiatorCoversOnlyOwnTasks() {
        String anna = login("initiator1");
        String boris = login("initiator2");
        UUID a = createTask(anna, "ООО Ромашка");
        UUID b = createTask(boris, "ООО Лютик");
        deliver();
        message(operationId(a), 2, "COMPLETED");
        message(operationId(b), 2, "COMPLETED");

        assertThat(get("/api/report", anna).body().path("completed").asLong()).isEqualTo(1);
        assertThat(get("/api/report", boris).body().path("completed").asLong()).isEqualTo(1);
        assertThat(get("/api/report", login("manager1")).body().path("completed").asLong()).isEqualTo(2);
    }
}
