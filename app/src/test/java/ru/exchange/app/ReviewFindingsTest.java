package ru.exchange.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.exchange.app.exchange.Reply;
import ru.exchange.app.support.FakeExternalSystem;
import ru.exchange.app.support.IntegrationTest;

/** Проверки по находкам независимого ревью: каждая сначала воспроизводила ошибку, затем ошибка исправлена. */
class ReviewFindingsTest extends IntegrationTest {
    @org.springframework.beans.factory.annotation.Autowired
    ru.exchange.app.exchange.ChannelRecovery recovery;

    private long openProblems(UUID task) {
        return count("select count(*) from problem where task_id = ? and state <> 'CLOSED'", task);
    }

    private UUID technicallyRejected(String anna) {
        UUID task = createTask(anna, "ООО Ромашка");
        external.onSubmit(op -> FakeExternalSystem.error(Reply.Kind.REJECTED_TECHNICAL, 400, "не тот формат"));
        deliver();
        return task;
    }

    // --- «Передать инициатору» только после сверки ---

    @Test
    void handOverIsRefusedWhenExternalSystemAlreadyKnowsTheOperation() {
        String operator = login("operator1");
        UUID task = technicallyRejected(login("initiator1"));
        // первая отправка на самом деле дошла и исполнена, технический отказ получил повтор
        external.onStatus(op -> FakeExternalSystem.ok(op, 2, "COMPLETED"));

        Response r = post("/api/ops/tasks/" + task + "/hand-over", operator, Map.of("note", "неверные данные"));

        assertThat(r.status()).isEqualTo(409);
        assertThat(status(task)).isEqualTo("COMPLETED");
        assertThat(openProblems(task)).isZero();
    }

    @Test
    void handOverIsRefusedWhenStateCannotBeChecked() {
        String operator = login("operator1");
        UUID task = technicallyRejected(login("initiator1"));
        external.onStatus(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));

        Response r = post("/api/ops/tasks/" + task + "/hand-over", operator, Map.of("note", "неверные данные"));

        assertThat(r.status()).isEqualTo(409);
        assertThat(status(task)).isEqualTo("OPERATOR_REVIEW");
    }

    @Test
    void factContradictingFinalStatusSetWithoutExternalSystemIsShownToOperator() {
        String operator = login("operator1");
        UUID task = technicallyRejected(login("initiator1"));
        assertThat(post("/api/ops/tasks/" + task + "/hand-over", operator, Map.of("note", "неверные данные"))
                .status()).isEqualTo(200);
        assertThat(status(task)).isEqualTo("REJECTED");

        // позже выясняется, что внешняя система операцию всё-таки исполнила
        message(operationId(task), 2, "COMPLETED");

        // финальный статус не перезаписывается, но расхождение не теряется: оно видно оператору
        assertThat(status(task)).isEqualTo("REJECTED");
        assertThat(count("select count(*) from problem where task_id = ? and kind = 'FACT_CONFLICT' "
                + "and state = 'CURRENT'", task)).isEqualTo(1);
    }

    // --- проблемы не остаются открытыми после финального статуса ---

    @Test
    void selfClosingProblemsAreClosedWhenOperatorFinishesTheTask() {
        String operator = login("operator1");
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        external.onSubmit(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"))
                .onSubmit(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"))
                .onSubmit(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"))
                .onSubmit(op -> FakeExternalSystem.error(Reply.Kind.REJECTED_TECHNICAL, 400, "не тот формат"));
        for (int i = 0; i < 4; i++) {
            deliver();
        }
        assertThat(openProblems(task)).isEqualTo(2);

        post("/api/ops/tasks/" + task + "/hand-over", operator, Map.of("note", "неверные данные"));

        assertThat(status(task)).isEqualTo("REJECTED");
        assertThat(openProblems(task)).isZero();
    }

    @Test
    void resendClosesTechnicalRejectionProblemAsOperatorAction() {
        String operator = login("operator1");
        UUID task = technicallyRejected(login("initiator1"));

        post("/api/ops/tasks/" + task + "/resend", operator, null);

        assertThat(status(task)).isEqualTo("SENDING");
        assertThat(openProblems(task)).isZero();
    }

    // --- сбой недоступности — только по разным заданиям ---

    @Test
    void repeatedFailuresOfSingleTaskDoNotBlockTheChannel() {
        String anna = login("initiator1");
        UUID failing = createTask(anna, "Одно невезучее задание");
        external.submitAlways(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));
        for (int i = 0; i < 10; i++) {
            deliver();
        }

        assertThat(count("select count(*) from channel_incident")).isZero();
        // задание показано оператору как проблема задания, а не как сбой канала
        assertThat(count("select count(*) from problem where task_id = ? and kind = 'DELIVERY_STALLED'", failing))
                .isEqualTo(1);

        // остальные задания продолжают уходить
        external.submitAlways(op -> FakeExternalSystem.ok(op, 1, "RECEIVED"));
        UUID other = createTask(anna, "Другое задание");
        deliver();
        assertThat(status(other)).isEqualTo("ACCEPTED");
    }

    // --- прочее ---

    @Test
    void operatorActionsOnUnknownTaskAnswerNotFound() {
        String operator = login("operator1");
        String id = UUID.randomUUID().toString();

        assertThat(post("/api/ops/tasks/" + id + "/resend", operator, null).status()).isEqualTo(404);
        assertThat(post("/api/ops/tasks/" + id + "/send-now", operator, null).status()).isEqualTo(404);
        assertThat(post("/api/ops/tasks/" + id + "/reconcile", operator, null).status()).isEqualTo(404);
        assertThat(post("/api/ops/tasks/" + id + "/hand-over", operator, Map.of("note", "x")).status())
                .isEqualTo(404);
        assertThat(post("/api/ops/tasks/" + id + "/escalate", operator, null).status()).isEqualTo(404);
    }

    @Test
    void incomingMessageWithZeroByteIsStillStored() {
        assertThat(inbound.receive("abc\u0000def")).isEqualTo("UNPARSEABLE");

        assertThat(count("select count(*) from inbound_message where disposition = 'UNPARSEABLE'")).isEqualTo(1);
    }

    @Test
    void sameRequestKeyWithDifferentContentIsRefused() {
        String anna = login("initiator1");
        post("/api/tasks", anna, taskBody("form-1", "ООО Ромашка"));

        Map<String, Object> other = new HashMap<>(taskBody("form-1", "ООО Лютик"));
        Response r = post("/api/tasks", anna, other);

        assertThat(r.status()).isEqualTo(409);
        assertThat(count("select count(*) from task")).isEqualTo(1);
        assertThat(jdbc.sql("select recipient from task").query(String.class).single()).isEqualTo("ООО Ромашка");
    }

    @Test
    void retryAfterFromExternalSystemIsBounded() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        external.onSubmit(op -> new Reply(Reply.Kind.TEMPORARY, 429, null, null, "много запросов",
                Duration.ofDays(30)));

        deliver();

        assertThat(count("select count(*) from delivery where task_id = ? "
                + "and next_attempt_at <= now() + interval '1 hour 1 minute'", task)).isEqualTo(1);
    }

    @Test
    void unexpectedFailureInsideAttemptIsRecordedAndRetried() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        external.onSubmit(op -> {
            throw new IllegalStateException("сбой внутри клиента\u0000");
        });

        deliver();

        assertThat(count("select count(*) from delivery_attempt where task_id = ? and outcome is null", task))
                .isZero();
        assertThat(count("select count(*) from delivery where task_id = ? and attempts = 1 "
                + "and locked_until is null", task)).isEqualTo(1);
        deliver();
        assertThat(status(task)).isEqualTo("ACCEPTED");
    }

    @Test
    void cancelOfOperationUnknownToExternalSystemIsShownToOperatorAtOnce() {
        String anna = login("initiator1");
        UUID task = createTask(anna, "ООО Ромашка");
        deliver();
        post("/api/tasks/" + task + "/cancel", anna, null);
        // по контракту отмена неизвестной операции подтверждается; такой ответ — нарушение контракта
        external.onCancel(op -> FakeExternalSystem.error(Reply.Kind.UNKNOWN_OPERATION, 404, "нет операции"));

        deliver();

        assertThat(status(task)).isEqualTo("CANCEL_REQUESTED");
        assertThat(count("select count(*) from problem where task_id = ? and kind = 'CANCEL_STALLED' "
                + "and state = 'CURRENT'", task)).isEqualTo(1);
    }

    @Test
    void cancelOfTaskUnderOperatorReviewGoesThroughExternalSystem() {
        String anna = login("initiator1");
        UUID task = technicallyRejected(anna);

        post("/api/tasks/" + task + "/cancel", anna, null);
        assertThat(status(task)).isEqualTo("CANCEL_REQUESTED");
        deliver();

        assertThat(status(task)).isEqualTo("CANCELLED");
        assertThat(openProblems(task)).isZero();
    }

    // --- второе ревью ---

    @Test
    void singleFailureRightAfterIncidentDoesNotReopenIt() {
        String anna = login("initiator1");
        for (int i = 0; i < 3; i++) {
            createTask(anna, "Получатель " + i);
        }
        external.submitAlways(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));
        deliver();
        assertThat(count("select count(*) from channel_incident where closed_at is null")).isEqualTo(1);
        // канал восстановился, накопившееся ушло
        external.submitAlways(op -> FakeExternalSystem.ok(op, 1, "RECEIVED"));
        recovery.probeIfDue();
        deliver();
        assertThat(count("select count(*) from task where status = 'ACCEPTED'")).isEqualTo(3);

        // сразу после этого одно новое задание получает одну временную ошибку
        UUID single = createTask(anna, "Одиночная ошибка");
        external.onSubmit(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));
        deliver();

        // прежние неудачи остались до восстановления и в счёт не идут
        assertThat(count("select count(*) from channel_incident")).isEqualTo(1);
        assertThat(count("select count(*) from channel_incident where closed_at is null")).isZero();
        deliver();
        assertThat(status(single)).isEqualTo("ACCEPTED");
    }

    @Test
    void failuresSeparatedBySuccessesAreNotInARow() {
        String anna = login("initiator1");
        for (int i = 0; i < 4; i++) {
            // у каждого задания: одна временная ошибка, затем успех
            UUID task = createTask(anna, "Получатель " + i);
            external.onSubmit(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));
            deliver();
            deliver();
            assertThat(status(task)).isEqualTo("ACCEPTED");
        }

        assertThat(count("select count(*) from channel_incident")).isZero();
    }

    @Test
    void conflictingFactIsLabelledAsConflictAndReportedOnce() {
        String operator = login("operator1");
        UUID task = technicallyRejected(login("initiator1"));
        post("/api/ops/tasks/" + task + "/hand-over", operator, Map.of("note", "неверные данные"));

        assertThat(message(operationId(task), 2, "COMPLETED")).isEqualTo("CONFLICT");
        long problem = jdbc.sql("select id from problem where task_id = ? and kind = 'FACT_CONFLICT'")
                .param(task).query(Long.class).single();
        // сообщение новее итога, а не «запоздавшее»
        assertThat(jdbc.sql("select note from inbound_message where task_id = ? order by id desc limit 1")
                .param(task).query(String.class).single()).contains("противоречит");
        assertThat(count("select count(*) from task_event where task_id = ? and type = 'MESSAGE_STALE'", task))
                .isZero();

        // оператор разобрался; то же состояние, пришедшее ещё раз, не открывает проблему заново
        post("/api/ops/problems/" + problem + "/close", operator, Map.of("note", "выяснили"));
        message(operationId(task), 2, "COMPLETED");
        external.onStatus(op -> FakeExternalSystem.ok(op, 2, "COMPLETED"));
        post("/api/ops/tasks/" + task + "/reconcile", operator, null);

        assertThat(count("select count(*) from problem where task_id = ? and kind = 'FACT_CONFLICT'", task))
                .isEqualTo(1);
        assertThat(status(task)).isEqualTo("REJECTED");
    }

    @Test
    void failureInsideProbeDeliveryKeepsIncidentAndPostponesNextProbe() {
        String anna = login("initiator1");
        for (int i = 0; i < 3; i++) {
            createTask(anna, "Получатель " + i);
        }
        external.submitAlways(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));
        deliver();
        // пробное обращение проходит, а пробная отправка падает из-за сбоя базы при записи исхода
        jdbc.sql("""
                create function fail_attempt() returns trigger language plpgsql as
                $$ begin raise exception 'сбой базы'; end $$
                """).update();
        jdbc.sql("create trigger fail_attempt before update on delivery_attempt for each row "
                + "execute function fail_attempt()").update();
        try {
            recovery.probeIfDue();
        } finally {
            jdbc.sql("drop trigger fail_attempt on delivery_attempt").update();
            jdbc.sql("drop function fail_attempt()").update();
        }

        assertThat(count("select count(*) from channel_incident where closed_at is null")).isEqualTo(1);
        assertThat(jdbc.sql("select last_error from channel_incident where closed_at is null")
                .query(String.class).single()).contains("пробная отправка");
    }

    @Test
    void escalationRefusedForWrongStatusDoesNotBlockTheChannel() {
        String operator = login("operator1");
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        deliver();

        assertThat(post("/api/ops/tasks/" + task + "/escalate", operator, Map.of("note", "x")).status())
                .isEqualTo(409);

        assertThat(count("select count(*) from channel_incident")).isZero();
    }
}
