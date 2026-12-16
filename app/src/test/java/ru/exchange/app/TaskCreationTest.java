package ru.exchange.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import ru.exchange.app.support.IntegrationTest;

/** D01: повторная отправка формы не создаёт дубль, а одинаковые заявки — разные задания. */
class TaskCreationTest extends IntegrationTest {

    @Test
    void repeatedSubmitOfSameFormReturnsSameTask() {
        String token = login("initiator1");
        var body = taskBody("form-1", "ООО Ромашка");

        Response first = post("/api/tasks", token, body);
        Response second = post("/api/tasks", token, body);

        assertThat(first.status()).isEqualTo(201);
        assertThat(second.status()).isEqualTo(200);
        assertThat(second.body().path("id").asString()).isEqualTo(first.body().path("id").asString());
        assertThat(count("select count(*) from task")).isEqualTo(1);
        assertThat(count("select count(*) from delivery")).isEqualTo(1);
    }

    @Test
    void identicalContentWithDifferentKeysIsTwoTasks() {
        String token = login("initiator1");

        Response a = post("/api/tasks", token, taskBody("form-a", "ООО Ромашка"));
        Response b = post("/api/tasks", token, taskBody("form-b", "ООО Ромашка"));

        assertThat(a.status()).isEqualTo(201);
        assertThat(b.status()).isEqualTo(201);
        assertThat(a.body().path("id").asString()).isNotEqualTo(b.body().path("id").asString());
        assertThat(count("select count(distinct operation_id) from task")).isEqualTo(2);
    }

    @Test
    void sameKeyFromDifferentInitiatorsIsTwoTasks() {
        Response a = post("/api/tasks", login("initiator1"), taskBody("same-key", "ООО Ромашка"));
        Response b = post("/api/tasks", login("initiator2"), taskBody("same-key", "ООО Ромашка"));

        assertThat(a.status()).isEqualTo(201);
        assertThat(b.status()).isEqualTo(201);
        assertThat(count("select count(*) from task")).isEqualTo(2);
    }

    @Test
    void parallelSubmitsOfSameFormCreateExactlyOneTask() throws Exception {
        String token = login("initiator1");
        var body = taskBody("form-parallel", "ООО Ромашка");
        List<Callable<Response>> jobs = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            jobs.add(() -> post("/api/tasks", token, body));
        }
        Set<String> ids = new HashSet<>();
        int created = 0;
        try (var pool = Executors.newFixedThreadPool(20)) {
            for (Future<Response> f : pool.invokeAll(jobs)) {
                Response r = f.get();
                assertThat(r.status()).isIn(200, 201);
                ids.add(r.body().path("id").asString());
                created += r.status() == 201 ? 1 : 0;
            }
        }
        assertThat(created).isEqualTo(1);
        assertThat(ids).hasSize(1);
        assertThat(count("select count(*) from task")).isEqualTo(1);
        assertThat(count("select count(*) from delivery")).isEqualTo(1);
    }

    @Test
    void taskAndDeliveryQueueRowAreCreatedTogether() {
        UUID id = createTask(login("initiator1"), "ООО Ромашка");

        assertThat(status(id)).isEqualTo("SENDING");
        assertThat(count("select count(*) from delivery where task_id = ? and state = 'PENDING'", id)).isEqualTo(1);
        assertThat(count("select count(*) from task_event where task_id = ? and type = 'CREATED'", id)).isEqualTo(1);
    }

    @Test
    void invalidContentIsRejectedWithExplanation() {
        String token = login("initiator1");

        assertThat(post("/api/tasks", token, Map.of("requestKey", "k1", "kind", "PAYMENT", "recipient", "",
                "amount", 10)).status()).isEqualTo(400);
        assertThat(post("/api/tasks", token, Map.of("requestKey", "k2", "kind", "PAYMENT", "recipient", "А",
                "amount", 0)).status()).isEqualTo(400);
        assertThat(post("/api/tasks", token, Map.of("requestKey", "k3", "kind", "UNKNOWN", "recipient", "А",
                "amount", 10)).status()).isEqualTo(400);
        assertThat(post("/api/tasks", token, Map.of("kind", "PAYMENT", "recipient", "А", "amount", 10)).status())
                .isEqualTo(400);
        assertThat(count("select count(*) from task")).isZero();
    }

    @Test
    void retryCreatesNewLinkedTaskWithNewOperation() {
        String token = login("initiator1");
        UUID origin = createTask(token, "ООО Ромашка");
        deliver();
        message(operationId(origin), 2, "FAILED");
        assertThat(status(origin)).isEqualTo("NOT_EXECUTED");

        var body = new java.util.HashMap<>(taskBody("retry-1", "ООО Ромашка"));
        body.put("retryOf", origin.toString());
        Response retry = post("/api/tasks", token, body);

        assertThat(retry.status()).isEqualTo(201);
        UUID retryId = UUID.fromString(retry.body().path("id").asString());
        assertThat(retry.body().path("retryOf").path("id").asString()).isEqualTo(origin.toString());
        assertThat(operationId(retryId)).isNotEqualTo(operationId(origin));
        assertThat(status(origin)).isEqualTo("NOT_EXECUTED");
        Response originView = get("/api/tasks/" + origin, token);
        assertThat(originView.body().path("retriedBy").get(0).path("id").asString()).isEqualTo(retryId.toString());
        assertThat(originView.body().path("actionRequired").asBoolean()).isFalse();
    }

    @Test
    void unfinishedTaskCannotBeRetried() {
        String token = login("initiator1");
        UUID origin = createTask(token, "ООО Ромашка");

        var body = new java.util.HashMap<>(taskBody("retry-2", "ООО Ромашка"));
        body.put("retryOf", origin.toString());

        assertThat(post("/api/tasks", token, body).status()).isEqualTo(409);
        assertThat(count("select count(*) from task")).isEqualTo(1);
    }
}
