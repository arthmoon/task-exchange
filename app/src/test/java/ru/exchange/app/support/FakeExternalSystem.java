package ru.exchange.app.support;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import ru.exchange.app.exchange.ExternalSystem;
import ru.exchange.app.exchange.Reply;
import ru.exchange.app.exchange.Snapshot;
import ru.exchange.app.task.Task;

/**
 * Управляемая подмена внешней системы для проверки правил основного приложения: тест задаёт,
 * чем ответить на очередное обращение. Обмен с настоящим эмулятором проверяется в модуле e2e.
 */
public class FakeExternalSystem implements ExternalSystem {
    public record Call(String kind, UUID operationId, UUID attemptId) {
    }

    public final List<Call> calls = new CopyOnWriteArrayList<>();
    private final Deque<Function<UUID, Reply>> submitScript = new ArrayDeque<>();
    private final Deque<Function<UUID, Reply>> cancelScript = new ArrayDeque<>();
    private final Deque<Function<UUID, Reply>> statusScript = new ArrayDeque<>();
    private volatile Function<UUID, Reply> submitDefault = op -> ok(op, 1, "RECEIVED");
    private volatile Reply pingReply = Reply.of(Reply.Kind.OK, 200, null);

    public synchronized void reset() {
        calls.clear();
        submitScript.clear();
        cancelScript.clear();
        statusScript.clear();
        submitDefault = op -> ok(op, 1, "RECEIVED");
        pingReply = Reply.of(Reply.Kind.OK, 200, null);
    }

    public static Reply ok(UUID op, long seq, String state) {
        return new Reply(Reply.Kind.OK, 200, snapshot(op, seq, state, null, false), null, null, null);
    }

    public static Reply alreadyKnown(UUID op, long seq, String state) {
        return new Reply(Reply.Kind.OK, 200, snapshot(op, seq, state, null, true), null, null, null);
    }

    public static Snapshot snapshot(UUID op, long seq, String state, String category, boolean duplicate) {
        return new Snapshot(op, seq, state, category, category == null ? null : "CODE",
                category == null ? null : "причина", "COMPLETED".equals(state) ? 1 : 0, null, duplicate);
    }

    public static Reply error(Reply.Kind kind, int status, String message) {
        return new Reply(kind, status, null, "CODE", message, null);
    }

    public synchronized FakeExternalSystem onSubmit(Function<UUID, Reply> reply) {
        submitScript.add(reply);
        return this;
    }

    public synchronized FakeExternalSystem onCancel(Function<UUID, Reply> reply) {
        cancelScript.add(reply);
        return this;
    }

    public synchronized FakeExternalSystem onStatus(Function<UUID, Reply> reply) {
        statusScript.add(reply);
        return this;
    }

    public void submitAlways(Function<UUID, Reply> reply) {
        submitDefault = reply;
    }

    public void ping(Reply reply) {
        pingReply = reply;
    }

    public long count(String kind) {
        return calls.stream().filter(c -> c.kind().equals(kind)).count();
    }

    private synchronized Function<UUID, Reply> next(Deque<Function<UUID, Reply>> script, Function<UUID, Reply> def) {
        Function<UUID, Reply> f = script.poll();
        return f != null ? f : def;
    }

    @Override
    public Reply submit(Task task, UUID attemptId) {
        calls.add(new Call("SUBMIT", task.operationId(), attemptId));
        return next(submitScript, submitDefault).apply(task.operationId());
    }

    @Override
    public Reply cancel(UUID operationId, UUID attemptId) {
        calls.add(new Call("CANCEL", operationId, attemptId));
        return next(cancelScript, op -> ok(op, 2, "CANCELLED")).apply(operationId);
    }

    @Override
    public Reply status(UUID operationId, UUID attemptId) {
        calls.add(new Call("STATUS", operationId, attemptId));
        return next(statusScript, op -> error(Reply.Kind.UNKNOWN_OPERATION, 404, "нет операции")).apply(operationId);
    }

    @Override
    public Reply ping() {
        calls.add(new Call("PING", null, null));
        return pingReply;
    }
}
