package ru.exchange.emulator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

/** Контракт эмулятора на его собственной базе: идемпотентность по идентификатору операции (D03, D08). */
@SpringBootTest
@ActiveProfiles("test")
class OperationContractTest {
    private static final String BODY = "{\"kind\":\"PAYMENT\",\"recipient\":\"ООО Ромашка\",\"amount\":10.5,\"comment\":\"\"}";

    @Autowired
    OperationService ops;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    OperationRepository operations;

    @BeforeEach
    void clean() {
        jdbc.sql("truncate execution, receipt, outbound_event, operation restart identity cascade").update();
        jdbc.sql("update settings set faults = '{}' where id = 1").update();
    }

    private long executions(UUID id) {
        return jdbc.sql("select count(*) from execution where operation_id = ?").param(id).query(Long.class).single();
    }

    @Test
    void repeatedDeliveryReturnsCurrentStateAndDoesNotExecuteAgain() {
        UUID id = UUID.randomUUID();

        var first = ops.receive(id, BODY, new Faults(), false);
        ops.executeIfReceived(id, new Faults());
        var second = ops.receive(id, BODY, new Faults(), false);
        ops.executeIfReceived(id, new Faults());

        assertThat(first.status()).isEqualTo(202);
        assertThat(first.body().get("state")).isEqualTo("RECEIVED");
        assertThat(second.status()).isEqualTo(200);
        assertThat(second.body().get("state")).isEqualTo("COMPLETED");
        assertThat(second.body().get("duplicate")).isEqualTo(true);
        assertThat(executions(id)).isEqualTo(1);
    }

    @Test
    void parallelDeliveriesOfOneOperationExecuteItOnce() throws Exception {
        UUID id = UUID.randomUUID();
        List<Callable<Integer>> jobs = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            jobs.add(() -> {
                int status = ops.receive(id, BODY, new Faults(), false).status();
                ops.executeIfReceived(id, new Faults());
                return status;
            });
        }
        int accepted = 0;
        try (var pool = Executors.newFixedThreadPool(16)) {
            for (Future<Integer> f : pool.invokeAll(jobs)) {
                accepted += f.get() == 202 ? 1 : 0;
            }
        }

        assertThat(accepted).isEqualTo(1);
        assertThat(executions(id)).isEqualTo(1);
        assertThat(jdbc.sql("select execution_count from operation where operation_id = ?").param(id)
                .query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void sameIdentifierWithDifferentContentIsRefused() {
        UUID id = UUID.randomUUID();
        ops.receive(id, BODY, new Faults(), false);

        var other = ops.receive(id, BODY.replace("10.5", "99"), new Faults(), false);

        assertThat(other.status()).isEqualTo(409);
        assertThat(other.body().toString()).contains("PAYLOAD_MISMATCH");
    }

    @Test
    void cancelledOperationIsNeverExecutedEvenIfDeliveryArrivesLater() {
        UUID id = UUID.randomUUID();

        // отмена пришла раньше самой операции (запоздавшая доставка)
        var cancel = ops.cancel(id);
        var late = ops.receive(id, BODY, new Faults(), false);
        ops.executeIfReceived(id, new Faults());

        assertThat(cancel.status()).isEqualTo(200);
        assertThat(late.body().get("state")).isEqualTo("CANCELLED");
        assertThat(executions(id)).isZero();
    }

    @Test
    void executedOperationCannotBeCancelled() {
        UUID id = UUID.randomUUID();
        ops.receive(id, BODY, new Faults(), false);
        ops.executeIfReceived(id, new Faults());

        var cancel = ops.cancel(id);

        assertThat(cancel.status()).isEqualTo(409);
        assertThat(cancel.body().toString()).contains("ALREADY_EXECUTED");
        assertThat(executions(id)).isEqualTo(1);
    }

    @Test
    void rejectedContentIsNotStoredAndNotExecuted() {
        UUID id = UUID.randomUUID();

        var rejected = ops.receive(id, BODY.replace("ООО Ромашка", "FAIL-CONTENT"), new Faults(), false);

        assertThat(rejected.status()).isEqualTo(422);
        assertThat(rejected.body().toString()).contains("CONTENT").contains("retryable=false");
        assertThat(ops.find(id)).isEmpty();
    }

    @Test
    void successfulAndFailedExecutionsAreCountedSeparately() {
        UUID ok = UUID.randomUUID();
        UUID failed = UUID.randomUUID();
        ops.receive(ok, BODY, new Faults(), false);
        ops.executeIfReceived(ok, new Faults());
        ops.receive(failed, BODY.replace("ООО Ромашка", "EXEC-FAIL ООО"), new Faults(), false);
        ops.executeIfReceived(failed, new Faults());

        var stats = operations.stats();
        var rows = operations.recent(10);

        // попыток исполнения две, успешных — одна: именно она соответствует «Выполнено» в основном приложении
        assertThat(stats.get("executions")).isEqualTo(2L);
        assertThat(stats.get("completed")).isEqualTo(1L);
        assertThat(stats.get("failed")).isEqualTo(1L);
        assertThat(stats.get("executedMoreThanOnce")).isEqualTo(0L);
        assertThat(rows).anySatisfy(r -> {
            assertThat(r.get("operation_id")).isEqualTo(failed);
            assertThat(r.get("executions")).isEqualTo(1L);
            assertThat(r.get("completed")).isEqualTo(0L);
        });
    }

    @Test
    void stateNumbersGrowWithEveryChange() {
        UUID id = UUID.randomUUID();

        Object received = ops.receive(id, BODY, new Faults(), false).body().get("seq");
        ops.executeIfReceived(id, new Faults());

        assertThat(received).isEqualTo(1L);
        assertThat(ops.find(id).orElseThrow().seq()).isEqualTo(2);
        // на каждое изменение состояния — сообщение основному приложению
        assertThat(jdbc.sql("select count(*) from outbound_event where operation_id = ?").param(id)
                .query(Long.class).single()).isEqualTo(2);
    }
}
