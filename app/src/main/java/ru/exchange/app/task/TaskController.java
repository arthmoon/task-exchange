package ru.exchange.app.task;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.exchange.app.auth.CurrentUser;
import ru.exchange.app.common.PageResult;

@RestController
@RequestMapping("/api/tasks")
public class TaskController {
    private final TaskService tasks;

    public TaskController(TaskService tasks) {
        this.tasks = tasks;
    }

    @GetMapping
    public PageResult<TaskView> list(@AuthenticationPrincipal CurrentUser user,
                                     @RequestParam(required = false) String status,
                                     @RequestParam(required = false) String q,
                                     @RequestParam(defaultValue = "false") boolean attention,
                                     @RequestParam(defaultValue = "0") int page,
                                     @RequestParam(defaultValue = "20") int size) {
        return tasks.list(user, new TaskService.Filter(status, q, attention), page, size);
    }

    /** 201 — задание создано; 200 — повторная отправка той же формы, возвращено уже созданное задание. */
    @PostMapping
    public ResponseEntity<TaskView> create(@AuthenticationPrincipal CurrentUser user,
                                           @RequestBody TaskService.CreateRequest request) {
        var created = tasks.create(user, request);
        return ResponseEntity.status(created.created() ? HttpStatus.CREATED : HttpStatus.OK).body(created.task());
    }

    @GetMapping("/{id}")
    public TaskView get(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return tasks.get(user, id);
    }

    @GetMapping("/{id}/events")
    public List<TaskEventRepository.Event> events(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return tasks.events(user, id);
    }

    @GetMapping("/{id}/exchange")
    public Map<String, Object> exchange(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return tasks.exchangeLog(user, id);
    }

    @PostMapping("/{id}/cancel")
    public TaskView cancel(@AuthenticationPrincipal CurrentUser user, @PathVariable UUID id) {
        return tasks.cancel(user, id);
    }
}
