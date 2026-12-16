package ru.exchange.app.ops;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.exchange.app.auth.CurrentUser;
import ru.exchange.app.task.TaskService;

@RestController
@RequestMapping("/api")
public class ReportController {
    private final ReportService reports;

    public ReportController(ReportService reports) {
        this.reports = reports;
    }

    @GetMapping("/report")
    public ReportService.Report report(@AuthenticationPrincipal CurrentUser user,
                                       @RequestParam(required = false) LocalDate from,
                                       @RequestParam(required = false) LocalDate to,
                                       @RequestParam(required = false) String zone) {
        return reports.report(user, from, to, zone, 500);
    }

    @GetMapping("/report.csv")
    public ResponseEntity<String> csv(@AuthenticationPrincipal CurrentUser user,
                                      @RequestParam(required = false) LocalDate from,
                                      @RequestParam(required = false) LocalDate to,
                                      @RequestParam(required = false) String zone) {
        // те же слова и то же время, что на экране: названия видов поручений и часовой пояс пользователя
        ZoneId zoneId = ReportService.zone(zone);
        DateTimeFormatter time = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss");
        StringBuilder sb = new StringBuilder("\uFEFFНомер;Инициатор;Вид;Получатель;Сумма;Создано;Выполнено\n");
        for (var row : reports.report(user, from, to, zone, 100_000).items()) {
            sb.append(row.number()).append(';').append(cell(row.ownerName())).append(';')
                    .append(TaskService.KIND_LABELS.getOrDefault(row.kind(), row.kind())).append(';')
                    .append(cell(row.recipient())).append(';').append(row.amount()).append(';')
                    .append(time.format(row.createdAt().atZoneSameInstant(zoneId))).append(';')
                    .append(time.format(row.finishedAt().atZoneSameInstant(zoneId))).append('\n');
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

    @GetMapping("/summary")
    public Map<String, Object> summary(@AuthenticationPrincipal CurrentUser user) {
        return reports.summary(user);
    }
}
