package ru.exchange.app.ops;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.exchange.app.auth.CurrentUser;
import ru.exchange.app.auth.Role;
import ru.exchange.app.exchange.ChannelService;
import ru.exchange.app.exchange.DeliveryRepository;
import ru.exchange.app.task.TaskRepository;

/** Сводка и отчёт о выполнении. В отчёт попадают только задания с полученным результатом работы (D02). */
@RestController
@RequestMapping("/api")
public class ReportController {
    private final ReportRepository reports;
    private final TaskRepository tasks;
    private final DeliveryRepository deliveries;
    private final ChannelService channel;
    private final ProblemService problems;

    public ReportController(ReportRepository reports, TaskRepository tasks, DeliveryRepository deliveries,
                            ChannelService channel, ProblemService problems) {
        this.reports = reports;
        this.tasks = tasks;
        this.deliveries = deliveries;
        this.channel = channel;
        this.problems = problems;
    }

    private record Range(OffsetDateTime from, OffsetDateTime to) {
    }

    private static Range range(LocalDate from, LocalDate to) {
        LocalDate t = to == null ? LocalDate.now(ZoneOffset.UTC) : to;
        LocalDate f = from == null ? t.minusDays(30) : from;
        return new Range(f.atStartOfDay().atOffset(ZoneOffset.UTC),
                t.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC));
    }

    /** Инициатор получает отчёт только по своим заданиям; оператор и наблюдатель — по всем. */
    private static Long ownerScope(CurrentUser user) {
        return user.is(Role.INITIATOR) ? user.id() : null;
    }

    @GetMapping("/report")
    public Map<String, Object> report(@AuthenticationPrincipal CurrentUser user,
                                      @RequestParam(required = false) LocalDate from,
                                      @RequestParam(required = false) LocalDate to) {
        Range r = range(from, to);
        var total = reports.total(r.from(), r.to(), ownerScope(user));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", r.from());
        out.put("to", r.to());
        out.put("completed", total.completed());
        out.put("amount", total.amount());
        out.put("items", reports.rows(r.from(), r.to(), ownerScope(user), 500));
        return out;
    }

    @GetMapping("/report.csv")
    public ResponseEntity<String> csv(@AuthenticationPrincipal CurrentUser user,
                                      @RequestParam(required = false) LocalDate from,
                                      @RequestParam(required = false) LocalDate to) {
        Range r = range(from, to);
        StringBuilder sb = new StringBuilder("﻿Номер;Инициатор;Вид;Получатель;Сумма;Создано;Выполнено\n");
        for (var row : reports.rows(r.from(), r.to(), ownerScope(user), 100_000)) {
            sb.append(row.number()).append(';').append(cell(row.ownerName())).append(';').append(row.kind())
                    .append(';').append(cell(row.recipient())).append(';').append(row.amount()).append(';')
                    .append(row.createdAt()).append(';').append(row.finishedAt()).append('\n');
        }
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .header("Content-Disposition", "attachment; filename=\"report.csv\"")
                .body(sb.toString());
    }

    private static String cell(String v) {
        String s = v == null ? "" : v;
        // защита от формул при открытии в табличном редакторе
        if (!s.isEmpty() && "=+-@".indexOf(s.charAt(0)) >= 0) {
            s = "'" + s;
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    /** Сводка состояния обмена — для оператора и наблюдателя. */
    @GetMapping("/summary")
    public Map<String, Object> summary(@AuthenticationPrincipal CurrentUser user) {
        user.require(Role.OPERATOR, Role.OBSERVER);
        Map<String, Long> byStatus = tasks.countByStatus();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("byStatus", byStatus);
        out.put("total", byStatus.values().stream().mapToLong(Long::longValue).sum());
        out.put("problems", problems.counts());
        out.put("channel", channel.status());
        out.put("retrying", deliveries.countRetrying());
        return out;
    }
}
