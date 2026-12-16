package ru.exchange.app.task;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.exchange.app.auth.CurrentUser;
import ru.exchange.app.auth.Role;
import ru.exchange.app.common.ApiException;
import ru.exchange.app.common.PageResult;
import ru.exchange.app.exchange.ChannelService;
import ru.exchange.app.exchange.DeliveryRepository;
import ru.exchange.app.exchange.InboundRepository;
import ru.exchange.app.ops.ProblemKind;
import ru.exchange.app.ops.ProblemService;

@Service
public class TaskService {
    /** Виды поручений и их названия. */
    public static final Map<String, String> KIND_LABELS = Map.of("PAYMENT", "Оплата", "TRANSFER", "Перевод",
            "REPORT", "Выгрузка отчёта", "RECONCILIATION", "Сверка остатков");
    public static final Set<String> KINDS = KIND_LABELS.keySet();
    private static final Set<TaskStatus> RETRYABLE =
            Set.of(TaskStatus.NOT_EXECUTED, TaskStatus.REJECTED, TaskStatus.CANCELLED);

    private final TaskRepository tasks;
    private final TaskEventRepository events;
    private final DeliveryRepository deliveries;
    private final InboundRepository inbound;
    private final History history;
    private final ChannelService channel;
    private final ProblemService problems;

    public TaskService(TaskRepository tasks, TaskEventRepository events, DeliveryRepository deliveries,
                       InboundRepository inbound, History history, ChannelService channel,
                       ProblemService problems) {
        this.tasks = tasks;
        this.events = events;
        this.deliveries = deliveries;
        this.inbound = inbound;
        this.history = history;
        this.channel = channel;
        this.problems = problems;
    }

    public record CreateRequest(String requestKey, String kind, String recipient, BigDecimal amount,
                                String comment, UUID retryOf) {
    }

    public record Created(TaskView task, boolean created) {
    }

    /**
     * Создание задания. Повторная отправка той же формы (тот же requestKey) возвращает уже созданное
     * задание; одинаковое содержимое с разными ключами — разные задания (D01).
     * Задание и запись очереди отправки создаются одной транзакцией (D07).
     */
    @Transactional
    public Created create(CurrentUser user, CreateRequest r) {
        user.require(Role.INITIATOR);
        validate(r);
        Task origin = null;
        if (r.retryOf() != null) {
            origin = tasks.findOwned(r.retryOf(), user.id())
                    .orElseThrow(() -> ApiException.notFound("Исходное задание не найдено"));
            if (!RETRYABLE.contains(origin.status())) {
                throw ApiException.conflict("Повторить можно только задание в статусе «Не исполнено», "
                        + "«Отклонено» или «Отменено»");
            }
        }
        UUID id = UUID.randomUUID();
        String key = r.requestKey().trim();
        var number = tasks.insert(id, user.id(), key, UUID.randomUUID(), r.kind(), r.recipient().trim(),
                r.amount(), r.comment() == null ? "" : r.comment().trim(), r.retryOf());
        if (number.isEmpty()) {
            // та же форма отправлена повторно: возвращаем уже созданное задание
            Task existing = tasks.get(tasks.idByRequestKey(user.id(), key));
            if (!sameContent(existing, r)) {
                throw ApiException.conflict("Ключ запроса уже использован для задания № " + existing.number()
                        + " с другим содержанием");
            }
            return new Created(get(user, existing.id()), false);
        }
        deliveries.create(id);
        history.add(id, user.actor(), "CREATED", "Задание создано.");
        if (origin != null) {
            history.add(id, user.actor(), "RETRY_OF", "Это повтор задания № " + origin.number() + ".");
            history.add(origin.id(), user.actor(), "RETRIED",
                    "Задание повторено новым заданием № " + number.get() + ".");
        }
        if (channel.isBlocked()) {
            history.add(id, History.SYSTEM, "CHANNEL_BLOCKED",
                    "Сейчас нет связи с внешней системой: задание будет отправлено автоматически после восстановления.");
        }
        return new Created(get(user, id), true);
    }

    private static boolean sameContent(Task t, CreateRequest r) {
        return t.kind().equals(r.kind()) && t.recipient().equals(r.recipient().trim())
                && t.amount().compareTo(r.amount()) == 0
                && t.comment().equals(r.comment() == null ? "" : r.comment().trim())
                && java.util.Objects.equals(t.retryOf(), r.retryOf());
    }

    private static void validate(CreateRequest r) {
        if (r.requestKey() == null || r.requestKey().isBlank() || r.requestKey().length() > 100) {
            throw ApiException.badRequest("Не передан ключ запроса");
        }
        if (r.kind() == null || !KINDS.contains(r.kind())) {
            throw ApiException.badRequest("Выберите вид поручения");
        }
        if (r.recipient() == null || r.recipient().isBlank() || r.recipient().length() > 200) {
            throw ApiException.badRequest("Укажите получателя (до 200 символов)");
        }
        if (r.amount() == null || r.amount().signum() <= 0 || r.amount().stripTrailingZeros().scale() > 2) {
            throw ApiException.badRequest("Сумма должна быть больше нуля, не более двух знаков после запятой");
        }
        if (r.amount().precision() - r.amount().scale() > 12) {
            throw ApiException.badRequest("Сумма слишком большая: допускается не более 12 знаков до запятой");
        }
        if (r.comment() != null && r.comment().length() > 1000) {
            throw ApiException.badRequest("Комментарий слишком длинный (до 1000 символов)");
        }
    }

    /**
     * Отмена инициатором до финального статуса. Если отправок не было — сразу; иначе запрос отмены
     * уходит во внешнюю систему, а «Отменено» ставится только после её подтверждения.
     */
    @Transactional
    public TaskView cancel(CurrentUser user, UUID id) {
        user.require(Role.INITIATOR);
        if (tasks.findOwned(id, user.id()).isEmpty()) {
            throw ApiException.notFound("Задание не найдено");
        }
        Task task = tasks.lock(id);
        if (task.status().isFinal()) {
            throw ApiException.conflict("Задание уже завершено: «" + task.status().label() + "»");
        }
        if (task.status() == TaskStatus.CANCEL_REQUESTED) {
            return get(user, id);
        }
        if (deliveries.lockSendState(id).neverSent()) {
            tasks.finish(id, TaskStatus.CANCELLED, null, null, null);
            deliveries.done(id);
            problems.closeAllSelfClosing(id, "Задание отменено до отправки");
            history.add(id, user.actor(), "CANCELLED",
                    "Задание отменено инициатором до отправки во внешнюю систему.");
        } else {
            tasks.setStatus(id, TaskStatus.CANCEL_REQUESTED);
            deliveries.switchToCancel(id);
            history.add(id, user.actor(), "CANCEL_REQUESTED",
                    "Инициатор запросил отмену. Ждём подтверждения внешней системы.");
            problems.closeResolved(id, "Инициатор запросил отмену задания",
                    ProblemKind.DELIVERY_STALLED, ProblemKind.TECHNICAL_REJECTION, ProblemKind.RESULT_OVERDUE);
        }
        return get(user, id);
    }

    /** Инициатор видит только свои задания: ограничение накладывается на сервере в каждой выборке (D07). */
    private static Long ownerScope(CurrentUser user) {
        return user.is(Role.INITIATOR) ? user.id() : null;
    }

    public TaskView get(CurrentUser user, UUID id) {
        boolean blocked = channel.isBlocked();
        var rows = tasks.search(new TaskRepository.Query(id, ownerScope(user), null, null, false, blocked), 1, 0);
        if (rows.isEmpty()) {
            // чужое задание для инициатора неотличимо от несуществующего
            throw ApiException.notFound("Задание не найдено");
        }
        return view(user, rows.get(0), blocked);
    }

    public record Filter(String status, String q, boolean attention) {
    }

    public PageResult<TaskView> list(CurrentUser user, Filter f, int page, int size) {
        int limit = Math.max(1, Math.min(size, 100));
        int pageNo = Math.max(0, page);
        if (f.status() != null && !f.status().isBlank() && !"DELAYED".equals(f.status())) {
            try {
                TaskStatus.valueOf(f.status());
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("Неизвестный статус");
            }
        }
        boolean blocked = channel.isBlocked();
        var query = new TaskRepository.Query(null, ownerScope(user), f.status(), f.q(), f.attention(), blocked);
        List<TaskView> items = tasks.search(query, limit, pageNo * limit).stream()
                .map(row -> view(user, row, blocked)).toList();
        return new PageResult<>(items, tasks.count(query), pageNo, limit);
    }

    private static TaskView view(CurrentUser user, TaskRepository.Row row, boolean blocked) {
        Task t = row.task();
        boolean delayed = t.status() == TaskStatus.SENDING && (row.attempts() > 0 || blocked);
        boolean owner = user.is(Role.INITIATOR) && t.ownerId() == user.id();
        boolean retried = !row.retriedBy().isEmpty();
        boolean needsAction = (t.status() == TaskStatus.NOT_EXECUTED || t.status() == TaskStatus.REJECTED) && !retried;
        // сведения об обмене — только оператору и наблюдателю
        TaskView.Exchange exchange = user.is(Role.INITIATOR) ? null : new TaskView.Exchange(t.operationId(),
                t.externalSeq(), row.deliveryKind(), row.deliveryState(), row.attempts(), row.nextAttemptAt(),
                row.lastError(), blocked);
        return new TaskView(t.id(), t.number(), t.kind(), t.recipient(), t.amount(), t.comment(),
                t.status().name(), delayed ? "DELAYED" : t.status().name(),
                delayed ? "Задерживается" : t.status().label(), needsAction, hint(t, delayed, blocked, retried),
                row.ownerLogin(), row.ownerName(), t.createdAt(), t.updatedAt(), t.finishedAt(),
                t.reasonCategory(), t.reasonMessage(), t.cancelNote(), link(row.origin()),
                row.retriedBy().stream().map(TaskService::link).toList(),
                owner && !t.status().isFinal() && t.status() != TaskStatus.CANCEL_REQUESTED,
                owner && RETRYABLE.contains(t.status()), exchange);
    }

    private static TaskView.Link link(TaskRepository.Link l) {
        return l == null ? null : new TaskView.Link(l.id(), l.number(), l.status().label());
    }

    /** Строка «что происходит и требуется ли ваше действие» (D01, D02). */
    private static String hint(Task t, boolean delayed, boolean blocked, boolean retried) {
        String reason = t.reasonMessage() == null || t.reasonMessage().isBlank() ? "причина не указана"
                : t.reasonMessage();
        return switch (t.status()) {
            case SENDING -> !delayed ? "Передаём во внешнюю систему. Ваших действий не требуется."
                    : blocked ? "Нет связи с внешней системой. Отправим автоматически после восстановления. "
                    + "Ваших действий не требуется."
                    : "Не удалось доставить с первой попытки, повторяем автоматически. Ваших действий не требуется.";
            case ACCEPTED -> "Внешняя система получила задание и выполняет его. Ваших действий не требуется.";
            case OPERATOR_REVIEW -> "Техническая проблема при передаче. Разбирается оператор, "
                    + "ваших действий не требуется.";
            case CANCEL_REQUESTED -> "Ждём подтверждения отмены от внешней системы. Ваших действий не требуется.";
            case COMPLETED -> (t.cancelNote() != null ? "Результат получен. " + t.cancelNote() : "Результат получен.")
                    + " Ваших действий не требуется.";
            // при технической причине оператор получает запись для сведения и разбирается, что случилось;
            // на решение инициатора это не влияет: итог окончательный, задание можно повторить
            case NOT_EXECUTED -> "Внешняя система не исполнила задание: " + reason + "."
                    + ("CONTENT".equals(t.reasonCategory()) ? ""
                    : " Причина техническая, оператор уведомлён и выясняет, что произошло.")
                    + (retried ? " Задание уже повторено." : " Итог окончательный: если поручение ещё нужно, "
                    + "повторите задание.");
            case REJECTED -> "Задание отклонено: " + reason + "."
                    + (retried ? " Задание уже повторено." : " Исправьте данные и повторите.");
            case CANCELLED -> "Задание отменено и исполнено не будет. Ваших действий не требуется.";
        };
    }

    /** История задания. Инициатор видит только записи, не содержащие технических подробностей обмена. */
    public List<TaskEventRepository.Event> events(CurrentUser user, UUID id) {
        get(user, id);
        return events.list(id, user.is(Role.INITIATOR));
    }

    /** Попытки доставки и входящие сообщения по заданию — для оператора и наблюдателя. */
    public Map<String, Object> exchangeLog(CurrentUser user, UUID id) {
        user.require(Role.OPERATOR, Role.OBSERVER);
        get(user, id);
        return Map.of("attempts", deliveries.attempts(id), "messages", inbound.forTask(id));
    }
}
