package ru.exchange.app.exchange;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.exchange.app.common.ApiException;
import ru.exchange.app.config.AppProperties;
import ru.exchange.app.exchange.ChannelRepository.Incident;
import ru.exchange.app.ops.ProblemService;
import ru.exchange.app.task.History;

/**
 * Состояние канала обмена. Сбой канала — общая проблема, не зависящая от содержания задания:
 * заводится одна запись, отправка приостанавливается, задания ждут (D05).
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

    public boolean isBlocked() {
        return channel.isBlocked();
    }

    /** Внешняя система ответила осмысленно — счётчик подряд идущих неудач сбрасывается. */
    public void recordSuccess() {
        channel.resetFailures();
    }

    /** Временная неудача. Если их набралось подряд больше порога — открывается сбой «недоступность». */
    @Transactional
    public void recordTemporaryFailure(UUID taskId, String error) {
        var failures = channel.incrementFailures();
        if (failures.consecutive() >= props.channel().unavailableAfterFailures() && !failures.blocked()) {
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
        history.addForWaitingTasks("CHANNEL_BLOCKED", "Отправка приостановлена: сбой канала № " + id + " — "
                + kind.label() + ". Задание будет отправлено автоматически после восстановления.");
        log.warn("Открыт сбой канала №{}: {} ({})", id, kind, error);
    }

    public Optional<Incident> active() {
        return channel.activeIncident();
    }

    public List<Incident> journal(int limit) {
        return channel.journal(limit);
    }

    public Map<String, Object> status() {
        int waiting = deliveries.countWaiting();
        return active().<Map<String, Object>>map(i -> Map.of("state", "BLOCKED", "incident", i, "waiting", waiting))
                .orElseGet(() -> Map.of("state", "OPEN", "waiting", waiting));
    }

    /** Закрывает сбой и возобновляет отправку: накопившаяся очередь уходит сама. */
    @Transactional
    public void close(String by, String reason) {
        if (!channel.lockAndCheckBlocked()) {
            return;
        }
        long id = channel.closeActiveIncident(by, reason, deliveries.countWaiting());
        channel.unblock();
        history.addForWaitingTasks("CHANNEL_RESUMED", "Канал восстановлен (сбой № " + id + "), отправка возобновлена.");
        deliveries.makeAllDueNow();
        log.info("Сбой канала №{} закрыт: {}", id, reason);
    }

    /** Оператор сообщает, что причина устранена: проверяем канал пробным обращением. */
    public void resume(ExternalSystem external, String by) {
        if (active().isEmpty()) {
            throw ApiException.conflict("Канал уже работает");
        }
        Reply reply = external.ping();
        if (reply.kind() == Reply.Kind.OK) {
            close(by, "Возобновлён оператором, пробное обращение прошло");
            return;
        }
        channel.setActiveError("Пробное обращение не прошло — " + reply.describe());
        throw ApiException.conflict("Канал не восстановлен: пробное обращение не прошло — " + reply.describe());
    }

    /** Недоступность восстанавливается сама: раз в интервал делаем пробное обращение. */
    public void probeIfDue(ExternalSystem external) {
        if (!channel.unavailableProbeDue()) {
            return;
        }
        Reply reply = external.ping();
        if (reply.kind() == Reply.Kind.OK) {
            close(History.SYSTEM, "Пробное обращение прошло, канал восстановлен автоматически");
        } else {
            channel.scheduleProbe(seconds(props.channel().probeInterval()));
            channel.setActiveError(reply.describe());
        }
    }

    /** Возврат проблем, отложенных во время сбоя, после паузы на то, чтобы обмен догнал накопившееся (D06). */
    public void returnDeferredIfDue() {
        for (Long id : channel.closedAwaitingReturn(seconds(props.channel().returnDeferredAfter()))) {
            int n = problems.returnDeferredAfterIncident(id);
            channel.markDeferredReturned(id);
            if (n > 0) {
                log.info("После сбоя канала №{} в текущие возвращено отложенных проблем: {}", id, n);
            }
        }
    }

    private static double seconds(java.time.Duration d) {
        return d.toMillis() / 1000.0;
    }
}
