package ru.exchange.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.exchange.app.exchange.Reply;
import ru.exchange.app.support.FakeExternalSystem;
import ru.exchange.app.support.IntegrationTest;

/** Отмена задания инициатором: «Отменено» только когда внешняя система задание не исполнила и не исполнит. */
class CancelTest extends IntegrationTest {

    @Test
    void taskThatWasNeverSentIsCancelledImmediatelyWithoutCallingExternalSystem() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");

        Response r = post("/api/tasks/" + task + "/cancel", anna, null);

        assertThat(r.body().path("status").asString()).isEqualTo("CANCELLED");
        assertThat(deliver()).isZero();
        assertThat(external.calls).isEmpty();
    }

    @Test
    void sentTaskIsCancelledOnlyAfterExternalConfirmation() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        deliver();

        Response r = post("/api/tasks/" + task + "/cancel", anna, null);
        assertThat(r.body().path("status").asString()).isEqualTo("CANCEL_REQUESTED");
        assertThat(r.body().path("canCancel").asBoolean()).isFalse();

        deliver();

        assertThat(external.count("CANCEL")).isEqualTo(1);
        assertThat(status(task)).isEqualTo("CANCELLED");
    }

    @Test
    void cancelAfterLostResponseGoesThroughExternalSystem() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        // отправка была, ответа нет: дошло ли задание — неизвестно, поэтому отменять у себя нельзя
        external.onSubmit(op -> Reply.of(Reply.Kind.TEMPORARY, 0, "истекло время ожидания"));
        deliver();

        post("/api/tasks/" + task + "/cancel", anna, null);
        assertThat(status(task)).isEqualTo("CANCEL_REQUESTED");
        deliver();

        assertThat(external.count("CANCEL")).isEqualTo(1);
        assertThat(external.count("SUBMIT")).isEqualTo(1);
        assertThat(status(task)).isEqualTo("CANCELLED");
    }

    @Test
    void cancelThatComesTooLateKeepsActualResult() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        deliver();
        post("/api/tasks/" + task + "/cancel", anna, null);
        external.onCancel(op -> new Reply(Reply.Kind.TOO_LATE, 409,
                FakeExternalSystem.snapshot(op, 2, "COMPLETED", null, false), "ALREADY_EXECUTED", "уже исполнено", null));

        deliver();

        Response view = get("/api/tasks/" + task, anna);
        assertThat(view.body().path("status").asString()).isEqualTo("COMPLETED");
        assertThat(view.body().path("cancelNote").asString()).contains("Отмена не состоялась");
        assertThat(deliver()).isZero();
    }

    @Test
    void resultArrivingWhileCancelIsPendingWins() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        deliver();
        post("/api/tasks/" + task + "/cancel", anna, null);

        message(operationId(task), 2, "COMPLETED");

        assertThat(status(task)).isEqualTo("COMPLETED");
        assertThat(deliver()).isZero();
        assertThat(external.count("CANCEL")).isZero();
    }

    @Test
    void temporaryErrorOnCancelIsRetried() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        deliver();
        post("/api/tasks/" + task + "/cancel", anna, null);
        external.onCancel(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));

        deliver();
        assertThat(status(task)).isEqualTo("CANCEL_REQUESTED");
        deliver();

        assertThat(external.count("CANCEL")).isEqualTo(2);
        assertThat(status(task)).isEqualTo("CANCELLED");
    }

    @Test
    void finishedTaskCannotBeCancelled() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        deliver();
        message(operationId(task), 2, "COMPLETED");

        assertThat(post("/api/tasks/" + task + "/cancel", anna, null).status()).isEqualTo(409);
        assertThat(status(task)).isEqualTo("COMPLETED");
    }

    @Test
    void repeatedCancelRequestIsHarmless() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        deliver();

        post("/api/tasks/" + task + "/cancel", anna, null);
        assertThat(post("/api/tasks/" + task + "/cancel", anna, null).status()).isEqualTo(200);
        deliver();

        assertThat(external.count("CANCEL")).isEqualTo(1);
        assertThat(status(task)).isEqualTo("CANCELLED");
    }
}
