package ru.exchange.app.ops;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import ru.exchange.app.auth.CurrentUser;
import ru.exchange.app.auth.Role;
import ru.exchange.app.exchange.ChannelService;
import ru.exchange.app.exchange.DeliveryRepository;
import ru.exchange.app.task.TaskRepository;

/** Отчёт о выполнении и сводка состояния обмена. */
@Service
public class ReportService {
    public record Report(OffsetDateTime from, OffsetDateTime to, long completed, java.math.BigDecimal amount,
                         List<ReportRepository.Row> items) {
    }

    private final ReportRepository reports;
    private final TaskRepository tasks;
    private final DeliveryRepository deliveries;
    private final ChannelService channel;
    private final ProblemService problems;

    public ReportService(ReportRepository reports, TaskRepository tasks, DeliveryRepository deliveries,
                         ChannelService channel, ProblemService problems) {
        this.reports = reports;
        this.tasks = tasks;
        this.deliveries = deliveries;
        this.channel = channel;
        this.problems = problems;
    }

    /**
     * Отчёт включает только задания, по которым получен результат работы (D02).
     * Инициатор получает отчёт по своим заданиям; оператор и наблюдатель — по всем.
     */
    public Report report(CurrentUser user, LocalDate from, LocalDate to, String zone, int limit) {
        // границы дня считаются в часовом поясе пользователя: иначе задание, выполненное ночью,
        // попадало бы в соседний день
        ZoneId zoneId = zone(zone);
        LocalDate last = to == null ? LocalDate.now(zoneId) : to;
        LocalDate first = from == null ? last.minusDays(30) : from;
        OffsetDateTime start = first.atStartOfDay(zoneId).toOffsetDateTime();
        OffsetDateTime end = last.plusDays(1).atStartOfDay(zoneId).toOffsetDateTime();
        Long owner = user.is(Role.INITIATOR) ? user.id() : null;
        var total = reports.total(start, end, owner);
        return new Report(start, end, total.completed(), total.amount(), reports.rows(start, end, owner, limit));
    }

    public static ZoneId zone(String zone) {
        try {
            return zone == null || zone.isBlank() ? ZoneOffset.UTC : ZoneId.of(zone);
        } catch (DateTimeException e) {
            return ZoneOffset.UTC;
        }
    }

    /** Сводка состояния обмена — для оператора и наблюдателя. */
    public Map<String, Object> summary(CurrentUser user) {
        user.require(Role.OPERATOR, Role.OBSERVER);
        Map<String, Long> byStatus = tasks.countByStatus();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("byStatus", byStatus);
        // «Задерживается» — часть «Отправляется»: при сбое канала ждут все, иначе — задания с неудачными попытками
        out.put("delayed", channel.isBlocked() ? byStatus.get("SENDING") : deliveries.countSendingWithFailures());
        out.put("total", byStatus.values().stream().mapToLong(Long::longValue).sum());
        out.put("problems", problems.counts());
        out.put("channel", channel.status());
        out.put("retrying", deliveries.countRetrying());
        return out;
    }
}
