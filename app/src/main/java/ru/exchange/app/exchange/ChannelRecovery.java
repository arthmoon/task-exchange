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

    /** Итог пробы: описание неудачи (канал не работает) либо примечание к успешной пробе. */
    private record Probe(String failure, String note) {
    }

    /** Оператор сообщает, что причина устранена. */
    public void resume(String by) {
        if (!channel.isBlocked()) {
            throw ApiException.conflict("Канал уже работает");
        }
        int waited = deliveries.countWaiting();
        Probe probe = probe();
        if (probe.failure() != null) {
            channel.noteProbeFailure(probe.failure());
            throw ApiException.conflict("Канал не восстановлен: " + probe.failure());
        }
        channel.close(by, "Возобновлён оператором: " + probe.note(), waited);
    }

    /** Недоступность восстанавливается сама: раз в интервал делается проба. */
    public void probeIfDue() {
        if (!channel.unavailableProbeDue()) {
            return;
        }
        int waited = deliveries.countWaiting();
        Probe probe = probe();
        if (probe.failure() != null) {
            channel.noteProbeFailure(probe.failure());
        } else {
            channel.close(History.SYSTEM, "Восстановлен автоматически: " + probe.note(), waited);
        }
    }

    private Probe probe() {
        Reply ping = external.ping();
        if (ping.kind() != Reply.Kind.OK) {
            return new Probe("пробное обращение не прошло — " + ping.describe(), null);
        }
        // пробное обращение не проходит путь самой операции, поэтому следом уходит одно задание из очереди
        var probe = deliveries.claimOldest(30);
        if (probe.isEmpty()) {
            return new Probe(null, "пробное обращение прошло, заданий в очереди не было");
        }
        Reply reply;
        try {
            reply = worker.attempt(probe.get().taskId(), probe.get().kind(), "PROBE");
        } catch (RuntimeException e) {
            // сбой при самой пробе не должен оставлять канал в неопределённом состоянии:
            // сбой остаётся открытым, следующая проба — через обычный интервал
            return new Probe("пробная отправка завершилась внутренней ошибкой — " + e.getMessage(), null);
        }
        if (STILL_BROKEN.contains(reply.kind())) {
            return new Probe("пробная отправка не прошла — " + reply.describe(), null);
        }
        if (reply.kind() == Reply.Kind.OK || reply.kind() == Reply.Kind.TOO_LATE) {
            return new Probe(null, "пробная отправка прошла");
        }
        // канал работает: внешняя система ответила по существу. Отказ относится к пробному заданию,
        // и останавливать из-за него отправку остальным нельзя — оно обрабатывается как проблема задания
        return new Probe(null, "канал отвечает, но пробное задание внешняя система отвергла — " + reply.describe()
                + "; оно обрабатывается как проблема задания");
    }
}
