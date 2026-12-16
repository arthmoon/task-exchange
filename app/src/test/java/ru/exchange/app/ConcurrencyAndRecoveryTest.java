package ru.exchange.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.exchange.app.exchange.ChannelService;
import ru.exchange.app.exchange.DeliveryRepository;
import ru.exchange.app.exchange.Reply;
import ru.exchange.app.support.FakeExternalSystem;
import ru.exchange.app.support.IntegrationTest;

/** Одновременные действия и восстановление после остановки (D03, D07). */
class ConcurrencyAndRecoveryTest extends IntegrationTest {
    @Autowired
    ChannelService channel;
    @Autowired
    DeliveryRepository deliveries;

    private <T> List<T> inParallel(int threads, Callable<T> job) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<T>> jobs = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            jobs.add(() -> {
                start.await();
                return job.call();
            });
        }
        try (var pool = Executors.newFixedThreadPool(threads)) {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> j : jobs) {
                futures.add(pool.submit(j));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        }
    }

    /**
     * Много заданий одновременно получают временную ошибку, и по ходу открывается сбой канала.
     * Раньше здесь возникала взаимная блокировка транзакций: одна держала задание и ждала состояние
     * канала, другая — наоборот. Ни одна попытка не должна завершиться ошибкой базы данных.
     */
    @Test
    void parallelFailuresOpenSingleIncidentWithoutDeadlock() {
        String anna = login("initiator1");
        List<UUID> tasks = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            tasks.add(createTask(anna, "Получатель " + i));
        }
        external.submitAlways(op -> Reply.of(Reply.Kind.TEMPORARY, 503, "недоступно"));

        for (int round = 0; round < 3; round++) {
            deliver();
            channel.close("тест", "следующий круг");
        }

        // каждая попытка доведена до конца: у всех записан исход, аренда снята
        assertThat(count("select count(*) from delivery_attempt where outcome is null")).isZero();
        assertThat(count("select count(*) from delivery where locked_until is not null")).isZero();
        assertThat(count("select count(*) from delivery_attempt where outcome = 'TEMPORARY'"))
                .isEqualTo(external.count("SUBMIT"));
        assertThat(count("select count(*) from channel_incident where closed_at is null")).isZero();
        assertThat(count("select count(*) from task where status = 'SENDING'")).isEqualTo(40);
    }

    @Test
    void sameResultMessageDeliveredConcurrentlyIsAppliedOnce() throws Exception {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        deliver();
        UUID op = operationId(task);
        String eventId = UUID.randomUUID().toString();

        List<String> outcomes = inParallel(12, () -> message(op, 2, "COMPLETED", eventId));

        assertThat(outcomes.stream().filter("APPLIED"::equals)).hasSize(1);
        assertThat(outcomes.stream().filter("DUPLICATE"::equals)).hasSize(11);
        assertThat(count("select count(*) from task_event where task_id = ? and type = 'FACT_COMPLETED'", task))
                .isEqualTo(1);
        assertThat(count("select count(*) from inbound_message where task_id = ?", task)).isEqualTo(12);
    }

    @Test
    void conflictingResultsArrivingConcurrentlyLeaveOneConsistentFinalState() throws Exception {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        deliver();
        UUID op = operationId(task);
        List<Callable<String>> jobs = List.of(() -> message(op, 2, "COMPLETED"), () -> message(op, 3, "FAILED"),
                () -> message(op, 2, "CANCELLED"), () -> message(op, 1, "RECEIVED"));
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (Future<String> f : pool.invokeAll(jobs)) {
                f.get();
            }
        }

        // применён ровно один окончательный исход, остальные сообщения сохранены как неприменённые
        assertThat(count("select count(*) from inbound_message where task_id = ? and disposition = 'APPLIED'", task))
                .isEqualTo(1);
        assertThat(count("select count(*) from task_event where task_id = ? and type like 'FACT\\_%' "
                + "and type not in ('FACT_SOURCE', 'FACT_RECEIVED', 'FACT_CONFLICT')", task)).isEqualTo(1);
        assertThat(status(task)).isIn("COMPLETED", "NOT_EXECUTED", "CANCELLED");
    }

    @Test
    void cancelAndResultRacingNeverProduceCancelledTaskThatWasExecuted() throws Exception {
        String anna = login("initiator1");
        for (int i = 0; i < 15; i++) {
            UUID task = createTask(anna, "Получатель " + i);
            deliver();
            UUID op = operationId(task);
            // внешняя система исполнила операцию; запрос отмены, если дойдёт, получит «поздно»
            external.onCancel(o -> new Reply(Reply.Kind.TOO_LATE, 409,
                    FakeExternalSystem.snapshot(o, 2, "COMPLETED", null, false), "ALREADY_EXECUTED", "поздно", null));
            try (var pool = Executors.newFixedThreadPool(2)) {
                var cancel = pool.submit(() -> post("/api/tasks/" + task + "/cancel", anna, null).status());
                var result = pool.submit(() -> message(op, 2, "COMPLETED"));
                assertThat(cancel.get()).isIn(200, 409);
                result.get();
            }
            deliver();
            assertThat(status(task)).isEqualTo("COMPLETED");
            external.reset();
        }
    }

    @Test
    void twoWorkersNeverTakeTheSameDelivery() throws Exception {
        String anna = login("initiator1");
        for (int i = 0; i < 30; i++) {
            createTask(anna, "Получатель " + i);
        }

        List<List<DeliveryRepository.Claimed>> claimed = inParallel(4, () -> deliveries.claimDue(30, 10));

        List<UUID> all = claimed.stream().flatMap(List::stream).map(DeliveryRepository.Claimed::taskId).toList();
        assertThat(all).hasSize(30);
        assertThat(all).doesNotHaveDuplicates();
    }

    @Test
    void parallelWorkerPassesSendEachTaskOnce() throws Exception {
        String anna = login("initiator1");
        for (int i = 0; i < 30; i++) {
            createTask(anna, "Получатель " + i);
        }

        inParallel(4, () -> worker.runOnce());
        worker.runOnce();

        assertThat(external.count("SUBMIT")).isEqualTo(30);
        assertThat(external.calls.stream().map(FakeExternalSystem.Call::operationId).distinct()).hasSize(30);
        assertThat(count("select count(*) from task where status = 'ACCEPTED'")).isEqualTo(30);
    }

    // --- восстановление после остановки ---

    @Test
    void attemptInterruptedByShutdownIsRepeatedAfterLeaseExpires() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        // приложение взяло строку в работу и остановилось до получения ответа
        assertThat(deliveries.claimDue(30, 10)).hasSize(1);
        assertThat(worker.runOnce()).isZero();

        // после перезапуска аренда истекает, и попытка повторяется с тем же идентификатором операции
        jdbc.sql("update delivery set locked_until = now() - interval '1 second' where task_id = ?")
                .param(task).update();
        assertThat(worker.runOnce()).isEqualTo(1);

        assertThat(status(task)).isEqualTo("ACCEPTED");
        assertThat(external.calls.get(0).operationId()).isEqualTo(operationId(task));
    }

    @Test
    void messageStoredButNotProcessedBeforeShutdownIsProcessedLater() {
        UUID task = createTask(login("initiator1"), "ООО Ромашка");
        deliver();
        // сообщение сохранено, но обработать его приложение не успело
        jdbc.sql("""
                insert into inbound_message (raw, disposition, received_at)
                values (?, 'RECEIVED', now() - interval '1 minute')
                """)
                .param("{\"eventId\":\"late\",\"operationId\":\"" + operationId(task)
                        + "\",\"seq\":2,\"state\":\"COMPLETED\"}")
                .update();

        inbound.retryUnprocessed();

        assertThat(status(task)).isEqualTo("COMPLETED");
        assertThat(count("select count(*) from inbound_message where disposition = 'RECEIVED'")).isZero();
    }

    @Test
    void acceptedTaskWithoutResultIsReconciledAutomaticallyAndShownToOperatorIfStillPending() {
        UUID done = createTask(login("initiator1"), "А");
        UUID pending = createTask(login("initiator1"), "Б");
        deliver();
        // по первому заданию результат потерялся, но внешняя система его знает; второе ещё не исполнено
        UUID doneOp = operationId(done);
        external.onStatus(op -> FakeExternalSystem.ok(op, op.equals(doneOp) ? 2 : 1,
                        op.equals(doneOp) ? "COMPLETED" : "RECEIVED"))
                .onStatus(op -> FakeExternalSystem.ok(op, op.equals(doneOp) ? 2 : 1,
                        op.equals(doneOp) ? "COMPLETED" : "RECEIVED"));
        jdbc.sql("update task set next_reconcile_at = now() - interval '1 second'").update();

        reconcile.checkOverdueNow();

        assertThat(status(done)).isEqualTo("COMPLETED");
        assertThat(status(pending)).isEqualTo("ACCEPTED");
        assertThat(count("select count(*) from problem where task_id = ? and kind = 'RESULT_OVERDUE'", pending))
                .isEqualTo(1);
        assertThat(count("select count(*) from problem where task_id = ?", done)).isZero();

        // результат пришёл — проблема закрылась сама
        message(operationId(pending), 2, "COMPLETED");
        assertThat(count("select count(*) from problem where state <> 'CLOSED'")).isZero();
    }

    @Autowired
    ru.exchange.app.exchange.ReconcileService reconcile;
}
