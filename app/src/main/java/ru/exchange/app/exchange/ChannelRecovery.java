package ru.exchange.app.exchange;

import java.util.Set;
import org.springframework.stereotype.Service;
import ru.exchange.app.common.ApiException;
import ru.exchange.app.task.History;

/**
 * Восстановление канала после сбоя (D05). Канал считается восстановленным, когда прошло пробное
 * обращение и затем одна пробная отправка задания: если ошибка повторилась, сбой остаётся открытым,
 * а остальная очередь не трогается.
 */
@Service
public class ChannelRecovery {
    private static final Set<Reply.Kind> STILL_BROKEN =
            Set.of(Reply.Kind.TEMPORARY, Reply.Kind.CHANNEL_ACCESS, Reply.Kind.CHANNEL_CONTRACT);

    private final ChannelService channel;
    private final DeliveryRepository deliveries;
    private final DeliveryWorker worker;
    private final ExternalSystem external;

    public ChannelRecovery(ChannelService channel, DeliveryRepository deliveries, DeliveryWorker worker,
                           ExternalSystem external) {
        this.channel = channel;
        this.deliveries = deliveries;
        this.worker = worker;
        this.external = external;
    }

    /** Оператор сообщает, что причина устранена. */
    public void resume(String by) {
        if (!channel.isBlocked()) {
            throw ApiException.conflict("Канал уже работает");
        }
        int waited = deliveries.countWaiting();
        String failure = probe();
        if (failure != null) {
            channel.noteProbeFailure(failure);
            throw ApiException.conflict("Канал не восстановлен: " + failure);
        }
        channel.close(by, "Возобновлён оператором, проба прошла", waited);
    }

    /** Недоступность восстанавливается сама: раз в интервал делается проба. */
    public void probeIfDue() {
        if (!channel.unavailableProbeDue()) {
            return;
        }
        int waited = deliveries.countWaiting();
        String failure = probe();
        if (failure != null) {
            channel.noteProbeFailure(failure);
        } else {
            channel.close(History.SYSTEM, "Проба прошла, канал восстановлен автоматически", waited);
        }
    }

    /** Возвращает описание неудачи или null, если канал работает. */
    private String probe() {
        Reply ping = external.ping();
        if (ping.kind() != Reply.Kind.OK) {
            return "пробное обращение не прошло — " + ping.describe();
        }
        // пробное обращение не проходит путь самой операции, поэтому следом уходит одно задание из очереди
        var probe = deliveries.claimOldest(30);
        if (probe.isEmpty()) {
            return null;
        }
        Reply reply;
        try {
            reply = worker.attempt(probe.get().taskId(), probe.get().kind(), "PROBE");
        } catch (RuntimeException e) {
            // сбой при самой пробе не должен оставлять канал в неопределённом состоянии:
            // сбой остаётся открытым, следующая проба — через обычный интервал
            return "пробная отправка завершилась внутренней ошибкой — " + e.getMessage();
        }
        return STILL_BROKEN.contains(reply.kind()) ? "пробная отправка не прошла — " + reply.describe() : null;
    }
}
