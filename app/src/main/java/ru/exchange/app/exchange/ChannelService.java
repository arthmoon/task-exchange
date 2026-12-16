package ru.exchange.app.exchange;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.exchange.app.config.AppProperties;
import ru.exchange.app.exchange.ChannelRepository.Incident;
import ru.exchange.app.ops.ProblemService;
import ru.exchange.app.task.History;

/**
 * Состояние канала обмена. Сбой канала — общая проблема, не зависящая от содержания задания:
 * заводится одна запись, отправка приостанавливается, задания ждут (D05).
 * Восстановление канала (пробные обращения, возобновление оператором) — в {@link ChannelRecovery}.
 */
@Service
public class ChannelService {
    private static final Logger log = LoggerFactory.getLogger(ChannelService.class);

    public enum IncidentKind {
        ACCESS("Нет доступа к внешней системе"),
        CONTRACT("Не сходится контракт обмена"),
        UNAVAILABLE("Внешняя система недоступна");

        private final String label;

        IncidentKind(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    private final ChannelRepository channel;
    private final DeliveryRepository deliveries;
    private final History history;
    private final ProblemService problems;
    private final AppProperties props;

    public ChannelService(ChannelRepository channel, DeliveryRepository deliveries, History history,
                          ProblemService problems, AppProperties props) {
        this.channel = channel;
        this.deliveries = deliveries;
        this.history = history;
        this.problems = problems;
        this.props = props;
    }

    /** Единственный признак приостановки отправки — состояние канала; по нему же строится экран оператора. */
    public boolean isBlocked() {
        return channel.isBlocked();
    }

    /** Внешняя система ответила осмысленно — счётчик подряд идущих неудач сбрасывается. */
    public void recordSuccess() {
        channel.resetFailures();
    }

    /**
     * Временная неудача отправки. Сбой «недоступность» открывается, только когда подряд не прошли
     * отправки нескольких разных заданий: повторы одного задания — проблема задания, а не канала.
     */
    @Transactional
    public void recordTemporaryFailure(UUID taskId, String error) {
        if (channel.incrementFailures().blocked()) {
            return;
        }
        if (channel.distinctFailingTasks() >= props.channel().unavailableAfterFailures()) {
            open(IncidentKind.UNAVAILABLE, null, error, taskId, History.SYSTEM);
        }
    }

    /** Открывает сбой канала; если сбой уже идёт — только обновляет последнюю ошибку. */
    @Transactional
    public void open(IncidentKind kind, Integer httpStatus, String error, UUID triggerTaskId, String by) {
        if (channel.lockAndCheckBlocked()) {
            channel.setActiveError(error);
            return;
        }
        long id = channel.insertIncident(kind.name(), by, httpStatus, error, triggerTaskId,
                deliveries.countWaiting());
        channel.block(id, seconds(props.channel().probeInterval()));
        // в истории каждого ожидающего задания видно, что оно ждёт из-за сбоя канала
        history.addForWaitingTasks("CHANNEL_BLOCKED",
                "Отправка приостановлена: нет связи с внешней системой. Задание будет отправлено автоматически "
                        + "после восстановления.",
                "Сбой канала № " + id + " — " + kind.label() + ": " + error);
        log.warn("Открыт сбой канала №{}: {} ({})", id, kind, error);
    }

    public Optional<Incident> active() {
        return channel.isBlocked() ? channel.activeIncident() : Optional.empty();
    }

    public List<Incident> journal(int limit) {
        return channel.journal(limit);
    }

    public Map<String, Object> status() {
        int waiting = deliveries.countWaiting();
        return active().<Map<String, Object>>map(i -> Map.of("state", "BLOCKED", "incident", i, "waiting", waiting))
                .orElseGet(() -> Map.of("state", "OPEN", "waiting", waiting));
    }

    /**
     * Закрывает сбой и возобновляет отправку одной транзакцией: либо запись о сбое закрыта и канал
     * открыт, либо не изменилось ничего. Накопившаяся очередь после этого уходит сама.
     */
    @Transactional
    public void close(String by, String reason) {
        close(by, reason, deliveries.countWaiting());
    }

    /** waited — сколько заданий ждало отправки до пробы: пробное задание к моменту закрытия уже ушло. */
    @Transactional
    public void close(String by, String reason, int waited) {
        if (!channel.lockAndCheckBlocked()) {
            return;
        }
        var id = channel.closeActiveIncident(by, reason, waited);
        channel.unblock();
        history.addForWaitingTasks("CHANNEL_RESUMED", "Связь с внешней системой восстановлена, отправка возобновлена.",
                "Сбой канала" + id.map(i -> " № " + i).orElse("") + " закрыт: " + reason);
        deliveries.makeAllDueNow();
        log.info("Сбой канала {} закрыт: {}", id.map(String::valueOf).orElse("—"), reason);
    }

    public void noteProbeFailure(String error) {
        channel.setActiveError(error);
        channel.scheduleProbe(seconds(props.channel().probeInterval()));
    }

    public boolean unavailableProbeDue() {
        return channel.unavailableProbeDue();
    }

    /** Возврат проблем, отложенных во время сбоя, после паузы на то, чтобы обмен догнал накопившееся (D06). */
    public void returnDeferredIfDue() {
        for (Long id : channel.closedAwaitingReturn(seconds(props.channel().returnDeferredAfter()))) {
            int n = problems.returnDeferredAfterIncident(id);
            channel.markDeferredReturned(id, n);
            if (n > 0) {
                log.info("После сбоя канала №{} в текущие возвращено отложенных проблем: {}", id, n);
            }
        }
    }

    private static double seconds(Duration d) {
        return d.toMillis() / 1000.0;
    }
}
