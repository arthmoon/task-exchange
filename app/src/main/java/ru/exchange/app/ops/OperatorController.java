package ru.exchange.app.ops;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.exchange.app.auth.CurrentUser;
import ru.exchange.app.auth.Role;
import ru.exchange.app.common.ApiException;
import ru.exchange.app.exchange.ChannelService;
import ru.exchange.app.exchange.ExternalSystem;
import ru.exchange.app.exchange.ReconcileService;

/**
 * Рабочее место оператора. Чтение доступно оператору и наблюдателю, любые действия — только оператору.
 * Инициатору раздел недоступен целиком (D07).
 */
@RestController
@RequestMapping("/api/ops")
public class OperatorController {
    private final ProblemService problems;
    private final OperatorService operator;
    private final ChannelService channel;
    private final ReconcileService reconcile;
    private final ExternalSystem external;

    public OperatorController(ProblemService problems, OperatorService operator, ChannelService channel,
                              ReconcileService reconcile, ExternalSystem external) {
        this.problems = problems;
        this.operator = operator;
        this.channel = channel;
        this.reconcile = reconcile;
        this.external = external;
    }

    public record Note(String note) {
    }

    @GetMapping("/problems")
    public Map<String, Object> problems(@AuthenticationPrincipal CurrentUser user,
                                        @RequestParam(defaultValue = "CURRENT") String state) {
        user.require(Role.OPERATOR, Role.OBSERVER);
        if (!List.of("CURRENT", "DEFERRED", "CLOSED").contains(state)) {
            throw ApiException.badRequest("Неизвестная очередь");
        }
        return Map.of("items", problems.list(state, 200), "counts", problems.counts());
    }

    @GetMapping("/problems/{id}/log")
    public List<Map<String, Object>> problemLog(@AuthenticationPrincipal CurrentUser user, @PathVariable long id) {
        user.require(Role.OPERATOR, Role.OBSERVER);
        return problems.log(id);
    }

    @PostMapping("/problems/{id}/defer")
    public Map<String, Object> defer(@AuthenticationPrincipal CurrentUser user, @PathVariable long id,
                                     @RequestBody Note body) {
        user.require(Role.OPERATOR);
        problems.defer(id, user.login(), body.note());
        return ok();
    }

    @PostMapping("/problems/{id}/return")
    public Map<String, Object> back(@AuthenticationPrincipal CurrentUser user, @PathVariable long id) {
        user.require(Role.OPERATOR);
        problems.returnToQueue(id, user.login(), "Возвращена оператором");
        return ok();
    }

    @PostMapping("/problems/{id}/close")
    public Map<String, Object> close(@AuthenticationPrincipal CurrentUser user, @PathVariable long id,
                                     @RequestBody(required = false) Note body) {
        user.require(Role.OPERATOR);
        problems.closeByOperator(id, user.login(), body == null ? null : body.note());
        return ok();
    }

    @PostMapping("/tasks/{id}/resend")
    public Map<String, Object> resend(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        user.require(Role.OPERATOR);
        operator.resend(user, id);
        return ok();
    }

    @PostMapping("/tasks/{id}/send-now")
    public Map<String, Object> sendNow(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        user.require(Role.OPERATOR);
        operator.sendNow(user, id);
        return ok();
    }

    @PostMapping("/tasks/{id}/hand-over")
    public Map<String, Object> handOver(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
                                        @RequestBody Note body) {
        user.require(Role.OPERATOR);
        operator.handOver(user, id, body.note());
        return ok();
    }

    @PostMapping("/tasks/{id}/escalate")
    public Map<String, Object> escalate(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id,
                                        @RequestBody(required = false) Note body) {
        user.require(Role.OPERATOR);
        String error = operator.returnToQueueForChannel(user, id, body == null ? null : body.note());
        channel.open(ChannelService.IncidentKind.CONTRACT, null, error, id, user.login());
        return ok();
    }

    /** Сверка меняет состояние только применением фактов внешней системы, но запускает её оператор. */
    @PostMapping("/tasks/{id}/reconcile")
    public ReconcileService.Comparison reconcileOne(@AuthenticationPrincipal CurrentUser user,
                                                    @PathVariable UUID id) {
        user.require(Role.OPERATOR);
        return reconcile.reconcile(id, "MANUAL", user.login());
    }

    @PostMapping("/reconcile")
    public List<ReconcileService.Comparison> reconcileAll(@AuthenticationPrincipal CurrentUser user) {
        user.require(Role.OPERATOR);
        return reconcile.reconcileUnfinished(user.login(), 500);
    }

    @GetMapping("/channel")
    public Map<String, Object> channel(@AuthenticationPrincipal CurrentUser user) {
        user.require(Role.OPERATOR, Role.OBSERVER);
        return channel.status();
    }

    @GetMapping("/channel/incidents")
    public List<ru.exchange.app.exchange.ChannelRepository.Incident> incidents(@AuthenticationPrincipal CurrentUser user) {
        user.require(Role.OPERATOR, Role.OBSERVER);
        return channel.journal(100);
    }

    @PostMapping("/channel/resume")
    public Map<String, Object> resume(@AuthenticationPrincipal CurrentUser user) {
        user.require(Role.OPERATOR);
        channel.resume(external, user.login());
        return ok();
    }

    private static Map<String, Object> ok() {
        return Map.of("ok", true);
    }
}
