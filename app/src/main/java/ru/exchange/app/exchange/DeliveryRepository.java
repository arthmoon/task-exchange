package ru.exchange.app.exchange;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Очередь исходящих действий (одна строка на задание) и журнал попыток доставки.
 * Строка очереди создаётся в одной транзакции с заданием (D07).
 */
@Repository
public class DeliveryRepository {
    public record Claimed(UUID taskId, String kind) {
    }

    /** Отправлялось ли задание хоть раз: число учтённых попыток, идёт ли попытка сейчас, записи журнала. */
    public record SendState(int attempts, boolean inFlight, long logged) {
        public boolean neverSent() {
            return attempts == 0 && !inFlight && logged == 0;
        }
    }

    private final JdbcClient jdbc;

    public DeliveryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void create(UUID taskId) {
        jdbc.sql("insert into delivery (task_id, kind, state) values (?, 'SUBMIT', 'PENDING')").param(taskId).update();
    }

    /**
     * Берёт пачку готовых к отправке строк в аренду. SKIP LOCKED позволяет нескольким обработчикам
     * работать одновременно; аренда истекает сама, если обработчик остановился посреди попытки.
     */
    public List<Claimed> claimDue(double leaseSeconds, int limit) {
        return jdbc.sql("""
                        update delivery d set locked_until = now() + make_interval(secs => ?)
                        where d.task_id in (
                            select task_id from delivery
                            where state = 'PENDING' and next_attempt_at <= now()
                              and (locked_until is null or locked_until < now())
                            order by next_attempt_at
                            limit ?
                            for update skip locked)
                        returning d.task_id, d.kind
                        """)
                .params(leaseSeconds, limit)
                .query((rs, n) -> new Claimed(rs.getObject(1, UUID.class), rs.getString(2))).list();
    }

    /** Берёт в аренду самую старую ожидающую строку независимо от паузы — для пробной отправки. */
    public java.util.Optional<Claimed> claimOldest(double leaseSeconds) {
        return jdbc.sql("""
                        update delivery d set locked_until = now() + make_interval(secs => ?)
                        where d.task_id = (
                            select task_id from delivery
                            where state = 'PENDING' and (locked_until is null or locked_until < now())
                            order by next_attempt_at limit 1 for update skip locked)
                        returning d.task_id, d.kind
                        """)
                .param(leaseSeconds)
                .query((rs, n) -> new Claimed(rs.getObject(1, UUID.class), rs.getString(2))).optional();
    }

    /** Ждёт ли ещё задание именно этого действия: пока шла попытка, действие могло смениться или завершиться. */
    public boolean isPending(UUID taskId, String kind) {
        return jdbc.sql("select count(*) from delivery where task_id = ? and kind = ? and state = 'PENDING'")
                .params(taskId, kind).query(Integer.class).single() > 0;
    }

    public SendState lockSendState(UUID taskId) {
        return jdbc.sql("""
                        select attempts, (locked_until is not null and locked_until > now()) as in_flight,
                               (select count(*) from delivery_attempt a where a.task_id = d.task_id) as logged
                        from delivery d where task_id = ? for update
                        """)
                .param(taskId)
                .query((rs, n) -> new SendState(rs.getInt("attempts"), rs.getBoolean("in_flight"), rs.getLong("logged")))
                .single();
    }

    public void done(UUID taskId) {
        jdbc.sql("update delivery set state = 'DONE', locked_until = null where task_id = ?").param(taskId).update();
    }

    /** Получение подтверждено: отправка больше не нужна, но ожидающая отмена остаётся. */
    public void doneIfSubmit(UUID taskId) {
        jdbc.sql("update delivery set state = 'DONE', locked_until = null where task_id = ? and kind = 'SUBMIT'")
                .param(taskId).update();
    }

    /** Останавливает автоматические повторы до решения оператора. */
    public void hold(UUID taskId, String error) {
        jdbc.sql("""
                        update delivery set state = 'HELD', locked_until = null, attempts = attempts + 1,
                               last_error = ?, last_error_at = now() where task_id = ?
                        """)
                .params(error, taskId).update();
    }

    /** Неудача из-за сбоя канала: попытка в счёт задания не идёт, строка остаётся готовой к отправке. */
    public void releaseAfterChannelError(UUID taskId, String error) {
        jdbc.sql("""
                        update delivery set locked_until = null, next_attempt_at = now(),
                               last_error = ?, last_error_at = now() where task_id = ?
                        """)
                .params(error, taskId).update();
    }

    /** Учитывает неудачную попытку и возвращает их число. */
    public int registerFailure(UUID taskId, String error) {
        return jdbc.sql("""
                        update delivery set attempts = attempts + 1, locked_until = null, last_error = ?,
                               last_error_at = now() where task_id = ? returning attempts
                        """)
                .params(error, taskId).query(Integer.class).single();
    }

    public void scheduleNext(UUID taskId, double afterSeconds) {
        jdbc.sql("update delivery set next_attempt_at = now() + make_interval(secs => ?) where task_id = ?")
                .params(afterSeconds, taskId).update();
    }

    public void switchToCancel(UUID taskId) {
        jdbc.sql("""
                        update delivery set kind = 'CANCEL', state = 'PENDING', attempts = 0,
                               next_attempt_at = now(), locked_until = null, last_error = null where task_id = ?
                        """)
                .param(taskId).update();
    }

    public void requeueSubmit(UUID taskId) {
        jdbc.sql("""
                        update delivery set state = 'PENDING', kind = 'SUBMIT', next_attempt_at = now(),
                               locked_until = null where task_id = ?
                        """)
                .param(taskId).update();
    }

    /** Возвращает задание в очередь отправки с отсрочкой первой попытки. */
    public void requeueSubmitAfter(UUID taskId, double afterSeconds) {
        jdbc.sql("""
                        update delivery set state = 'PENDING', kind = 'SUBMIT', locked_until = null,
                               next_attempt_at = now() + make_interval(secs => ?) where task_id = ?
                        """)
                .params(afterSeconds, taskId).update();
    }

    /** Снимает паузу перед следующей попыткой; возвращает false, если отправлять нечего. */
    public boolean makeDueNow(UUID taskId) {
        return jdbc.sql("update delivery set next_attempt_at = now() where task_id = ? and state = 'PENDING'")
                .param(taskId).update() > 0;
    }

    public void makeAllDueNow() {
        jdbc.sql("update delivery set next_attempt_at = now() where state = 'PENDING'").update();
    }

    public String lastError(UUID taskId) {
        return jdbc.sql("select coalesce(last_error, '') from delivery where task_id = ?")
                .param(taskId).query(String.class).single();
    }

    public int countWaiting() {
        return jdbc.sql("select count(*) from delivery where state = 'PENDING'").query(Integer.class).single();
    }

    /** Задания в статусе «Отправляется», у которых уже были неудачные попытки. */
    public long countSendingWithFailures() {
        return jdbc.sql("""
                        select count(*) from delivery d join task t on t.id = d.task_id
                        where t.status = 'SENDING' and d.attempts > 0
                        """).query(Long.class).single();
    }

    public long countRetrying() {
        return jdbc.sql("select count(*) from delivery where state = 'PENDING' and attempts > 0")
                .query(Long.class).single();
    }

    // --- журнал попыток: у каждой попытки свой идентификатор для трассировки (D04) ---

    public long startAttempt(UUID taskId, UUID attemptId, String kind, String trigger) {
        return jdbc.sql("""
                        insert into delivery_attempt (task_id, attempt_id, kind, trigger) values (?, ?, ?, ?)
                        returning id
                        """)
                .params(taskId, attemptId, kind, trigger).query(Long.class).single();
    }

    public void finishAttempt(long id, String outcome, Integer httpStatus, String detail) {
        jdbc.sql("update delivery_attempt set finished_at = now(), outcome = ?, http_status = ?, detail = ? where id = ?")
                .params(outcome, httpStatus, detail, id).update();
    }

    /** Число попыток отправки или отмены (запросы состояния не считаются). */
    public int countSent(UUID taskId) {
        return jdbc.sql("select count(*) from delivery_attempt where task_id = ? and kind <> 'STATUS'")
                .param(taskId).query(Integer.class).single();
    }

    public List<Map<String, Object>> attempts(UUID taskId) {
        return jdbc.sql("""
                        select attempt_id, kind, trigger, started_at, finished_at, outcome, http_status, detail
                        from delivery_attempt where task_id = ? order by id
                        """)
                .param(taskId).query().listOfRows();
    }
}
