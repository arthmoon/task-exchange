package ru.exchange.app.ops;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.exchange.app.auth.CurrentUser;
import ru.exchange.app.auth.Role;
import ru.exchange.app.exchange.ChannelService;
import ru.exchange.app.task.TaskStatus;

/** Сводка и отчёт о выполнении. В отчёт попадают только задания с полученным результатом работы (D02). */
@RestController
@RequestMapping("/api")
public class ReportController {
    private final JdbcClient jdbc;
    private final ChannelService channel;
    private final ProblemService problems;

    public ReportController(JdbcClient jdbc, ChannelService channel, ProblemService problems) {
        this.jdbc = jdbc;
        this.channel = channel;
        this.problems = problems;
    }

    public record Row(long number, String ownerName, String kind, String recipient, BigDecimal amount,
                      OffsetDateTime createdAt, OffsetDateTime finishedAt) {
    }

    private record Range(OffsetDateTime from, OffsetDateTime to) {
    }

    private static Range range(LocalDate from, LocalDate to) {
        LocalDate t = to == null ? LocalDate.now(ZoneOffset.UTC) : to;
        LocalDate f = from == null ? t.minusDays(30) : from;
        return new Range(f.atStartOfDay().atOffset(ZoneOffset.UTC), t.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC));
    }

    private List<Row> rows(CurrentUser user, Range r, int limit) {
        List<Object> params = new ArrayList<>(List.of(r.from(), r.to()));
        String scope = "";
        if (user.is(Role.INITIATOR)) {
            scope = " and t.owner_id = ?";
            params.add(user.id());
        }
        params.add(limit);
        return jdbc.sql("""
                        select t.number, u.display_name, t.kind, t.recipient, t.amount, t.created_at, t.finished_at
                        from task t join app_user u on u.id = t.owner_id
                        where t.status = 'COMPLETED' and t.finished_at >= ? and t.finished_at < ?""" + scope
                        + " order by t.finished_at desc limit ?")
                .params(params)
                .query((rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getBigDecimal(5), rs.getObject(6, OffsetDateTime.class),
                        rs.getObject(7, OffsetDateTime.class)))
                .list();
    }

    @GetMapping("/report")
    public Map<String, Object> report(@AuthenticationPrincipal CurrentUser user,
                                      @RequestParam(required = false) LocalDate from,
                                      @RequestParam(required = false) LocalDate to) {
        Range r = range(from, to);
        List<Object> params = new ArrayList<>(List.of(r.from(), r.to()));
        String scope = "";
        if (user.is(Role.INITIATOR)) {
            scope = " and owner_id = ?";
            params.add(user.id());
        }
        var total = jdbc.sql("select count(*), coalesce(sum(amount), 0) from task "
                        + "where status = 'COMPLETED' and finished_at >= ? and finished_at < ?" + scope)
                .params(params).query((rs, n) -> new Object[] {rs.getLong(1), rs.getBigDecimal(2)}).single();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", r.from());
        out.put("to", r.to());
        out.put("completed", total[0]);
        out.put("amount", total[1]);
        out.put("items", rows(user, r, 500));
        return out;
    }

    @GetMapping("/report.csv")
    public ResponseEntity<String> csv(@AuthenticationPrincipal CurrentUser user,
                                      @RequestParam(required = false) LocalDate from,
                                      @RequestParam(required = false) LocalDate to) {
        StringBuilder sb = new StringBuilder("﻿Номер;Инициатор;Вид;Получатель;Сумма;Создано;Выполнено\n");
        for (Row row : rows(user, range(from, to), 100_000)) {
            sb.append(row.number()).append(';').append(cell(row.ownerName())).append(';').append(row.kind())
                    .append(';').append(cell(row.recipient())).append(';').append(row.amount()).append(';')
                    .append(row.createdAt()).append(';').append(row.finishedAt()).append('\n');
        }
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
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
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (TaskStatus s : TaskStatus.values()) {
            byStatus.put(s.name(), 0L);
        }
        jdbc.sql("select status, count(*) from task group by status")
                .query((rs, n) -> byStatus.put(rs.getString(1), rs.getLong(2))).list();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("byStatus", byStatus);
        out.put("total", byStatus.values().stream().mapToLong(Long::longValue).sum());
        out.put("problems", problems.counts());
        out.put("channel", channel.status());
        out.put("retrying", jdbc.sql("select count(*) from delivery where state = 'PENDING' and attempts > 0")
                .query(Long.class).single());
        return out;
    }
}
