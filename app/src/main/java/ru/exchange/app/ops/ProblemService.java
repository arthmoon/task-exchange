package ru.exchange.app.ops;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.exchange.app.common.ApiException;
import ru.exchange.app.exchange.ChannelRepository;
import ru.exchange.app.task.History;
import ru.exchange.app.task.TaskStatus;

/** Проблемы заданий: очереди оператора «Текущие» и «Отложенные» (D06). */
@Service
public class ProblemService {
    private final ProblemRepository problems;
    private final ChannelRepository channel;
    private final History history;

    public ProblemService(ProblemRepository problems, ChannelRepository channel, History history) {
        this.problems = problems;
        this.channel = channel;
        this.history = history;
    }

    @Transactional
    public void open(ProblemKind kind, UUID taskId, String details) {
        var opened = problems.openForTask(kind, taskId, details);
        if (opened.created()) {
            problems.addLog(opened.id(), History.SYSTEM, "OPENED", details);
            history.technical(taskId, History.SYSTEM, "PROBLEM_OPENED", "Проблема: " + kind.label() + ". " + details);
        }
    }

    @Transactional
    public void openForMessage(long inboundId, String details) {
        problems.addLog(problems.openForMessage(inboundId, details), History.SYSTEM, "OPENED", details);
    }

    /** Причина исчезла — проблема закрывается сама, из любой очереди. */
    @Transactional
    public void closeResolved(UUID taskId, String note, ProblemKind... kinds) {
        for (ProblemKind kind : kinds) {
            for (Long id : problems.closeOpen(taskId, kind, History.SYSTEM, note)) {
                problems.addLog(id, History.SYSTEM, "CLOSED", note);
                history.technical(taskId, History.SYSTEM, "PROBLEM_CLOSED",
                        "Проблема закрыта: " + kind.label() + ". " + note);
            }
        }
    }

    /** Задание получило итог: все проблемы, которые закрываются сами, больше не актуальны. */
    @Transactional
    public void closeAllSelfClosing(UUID taskId, String note) {
        closeResolved(taskId, note, ProblemKind.DELIVERY_STALLED, ProblemKind.UNKNOWN_OUTCOME,
                ProblemKind.RESULT_OVERDUE, ProblemKind.CANCEL_STALLED, ProblemKind.TECHNICAL_REJECTION);
    }

    /** Откладывает проблему. Статус задания при этом не меняется, обмен по нему продолжается. */
    @Transactional
    public void defer(long id, String actor, String reason) {
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("Укажите причину, по которой проблема откладывается");
        }
        String text = reason.trim();
        // если идёт сбой канала, запоминаем его: после восстановления проблема вернётся сама
        if (!problems.defer(id, actor, text, channel.activeIncidentId().orElse(null))) {
            throw ApiException.conflict("Проблема уже отложена или закрыта");
        }
        problems.addLog(id, actor, "DEFERRED", text);
        problems.taskOf(id).ifPresent(t -> history.technical(t, actor, "PROBLEM_DEFERRED",
                "Проблема отложена оператором. Причина: " + text));
    }

    @Transactional
    public void returnToQueue(long id, String actor, String note) {
        if (!problems.returnToCurrent(id)) {
            throw ApiException.conflict("Проблема не находится в отложенных");
        }
        problems.addLog(id, actor, "RETURNED", note);
        problems.taskOf(id).ifPresent(t -> history.technical(t, actor, "PROBLEM_RETURNED",
                "Проблема возвращена в текущие. " + note));
    }

    /**
     * Ручное закрытие — только для проблем, которые не закрываются сами. Пояснение обязательно:
     * оно и есть основание закрытия, сохраняется в журнале проблемы и в истории задания.
     */
    @Transactional
    public void closeByOperator(long id, String actor, String note) {
        ProblemKind kind = problems.lockOpenKind(id).orElseThrow(() -> ApiException.conflict("Проблема уже закрыта"));
        if (kind.closesItself() || kind == ProblemKind.TECHNICAL_REJECTION) {
            throw ApiException.conflict("Эта проблема закрывается, когда исчезает её причина");
        }
        if (note == null || note.isBlank()) {
            throw ApiException.badRequest("Укажите, что выяснилось: пояснение сохраняется в истории");
        }
        String text = note.trim();
        problems.close(id, actor, text);
        problems.addLog(id, actor, "CLOSED", text);
        problems.taskOf(id).ifPresent(t -> history.technical(t, actor, "PROBLEM_CLOSED",
                "Проблема закрыта оператором. " + text));
    }

    /** После восстановления канала: отложенные во время сбоя и не закрывшиеся сами возвращаются в текущие. */
    @Transactional
    public int returnDeferredAfterIncident(long incidentId) {
        List<Long> ids = problems.returnDeferredDuring(incidentId);
        String note = "Возвращена автоматически после восстановления канала (сбой № " + incidentId + ")";
        for (Long id : ids) {
            problems.addLog(id, History.SYSTEM, "RETURNED", note);
            problems.taskOf(id).ifPresent(t -> history.technical(t, History.SYSTEM, "PROBLEM_RETURNED",
                    "Проблема: " + note));
        }
        return ids.size();
    }

    public record ProblemView(long id, String kind, String kindLabel, boolean closesItself, String state,
                              UUID taskId, Long taskNumber, String taskStatus, String taskStatusLabel,
                              Long inboundId, String inboundRaw, String details, OffsetDateTime openedAt,
                              OffsetDateTime deferredAt, String deferredBy, String deferReason,
                              Long deferredIncidentId, OffsetDateTime closedAt, String closedBy,
                              String closeNote) {
    }

    public List<ProblemView> list(String state, int limit) {
        boolean blocked = channel.isBlocked();
        return problems.list(state, limit).stream()
                .map(r -> new ProblemView(r.id(), r.kind().name(), r.kind().label(), r.kind().closesItself(),
                        r.state(), r.taskId(), r.taskNumber(), r.taskStatus(),
                        statusLabel(r.taskStatus(), r.taskAttempts(), blocked), r.inboundId(),
                        r.inboundRaw(), r.details(), r.openedAt(), r.deferredAt(), r.deferredBy(), r.deferReason(),
                        r.deferredIncidentId(), r.closedAt(), r.closedBy(), r.closeNote()))
                .toList();
    }

    /** Тот же отображаемый статус, что в реестре: «Отправляется» с неудачами или при сбое — «Задерживается». */
    private static String statusLabel(String status, int attempts, boolean blocked) {
        if (status == null) {
            return null;
        }
        TaskStatus s = TaskStatus.valueOf(status);
        return s == TaskStatus.SENDING && (attempts > 0 || blocked) ? "Задерживается" : s.label();
    }

    public Map<String, Long> counts() {
        return Map.of("current", problems.count("CURRENT"), "deferred", problems.count("DEFERRED"),
                "closed", problems.count("CLOSED"));
    }

    public List<Map<String, Object>> log(long problemId) {
        return problems.log(problemId);
    }
}
