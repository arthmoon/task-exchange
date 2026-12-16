package ru.exchange.app.task;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.exchange.app.auth.CurrentUser;
import ru.exchange.app.auth.Role;
import ru.exchange.app.common.ApiException;
import ru.exchange.app.common.PageResult;
import ru.exchange.app.exchange.ChannelService;
import ru.exchange.app.exchange.FactApplier;
import ru.exchange.app.ops.ProblemKind;
import ru.exchange.app.ops.ProblemService;

@Service
public class TaskService {
    public static final Set<String> KINDS = Set.of("PAYMENT", "REPORT", "RECONCILIATION", "TRANSFER");
    private static final Set<TaskStatus> RETRYABLE =
            Set.of(TaskStatus.NOT_EXECUTED, TaskStatus.REJECTED, TaskStatus.CANCELLED);

    private final JdbcClient jdbc;
    private final History history;
    private final ChannelService channel;
    private final FactApplier facts;
    private final ProblemService problems;

    public TaskService(JdbcClient jdbc, History history, ChannelService channel, FactApplier facts,
                       ProblemService problems) {
        this.jdbc = jdbc;
        this.history = history;
        this.channel = channel;
        this.facts = facts;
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
            origin = jdbc.sql("select " + Task.COLUMNS + " from task t where t.id = ? and t.owner_id = ?")
                    .params(r.retryOf(), user.id()).query(Task::map).optional()
                    .orElseThrow(() -> ApiException.notFound("Исходное задание не найдено"));
            if (!RETRYABLE.contains(origin.status())) {
                throw ApiException.conflict("Повторить можно только задание в статусе «Не исполнено», "
                        + "«Отклонено» или «Отменено»");
            }
        }
        UUID id = UUID.randomUUID();
        var inserted = jdbc.sql("""
                        insert into task (id, owner_id, request_key, operation_id, kind, recipient, amount, comment,
                                          status, retry_of)
                        values (?, ?, ?, ?, ?, ?, ?, ?, 'SENDING', ?)
                        on conflict (owner_id, request_key) do nothing
                        returning number
                        """)
                .params(id, user.id(), r.requestKey().trim(), UUID.randomUUID(), r.kind(), r.recipient().trim(),
                        r.amount(), r.comment() == null ? "" : r.comment().trim(), r.retryOf())
                .query(Long.class).optional();
        if (inserted.isEmpty()) {
            UUID existing = jdbc.sql("select id from task where owner_id = ? and request_key = ?")
                    .params(user.id(), r.requestKey().trim()).query(UUID.class).single();
            return new Created(get(user, existing), false);
        }
        jdbc.sql("insert into delivery (task_id, kind, state) values (?, 'SUBMIT', 'PENDING')").param(id).update();
        history.add(id, user.login(), "CREATED", "Задание создано.");
        if (origin != null) {
            history.add(id, user.login(), "RETRY_OF", "Это повтор задания № " + origin.number() + ".");
            history.add(origin.id(), user.login(), "RETRIED", "Задание повторено новым заданием № "
                    + inserted.get() + ".");
        }
        if (channel.isBlocked()) {
            history.add(id, History.SYSTEM, "CHANNEL_BLOCKED",
                    "Сейчас действует сбой канала: задание будет отправлено автоматически после восстановления.");
        }
        return new Created(get(user, id), true);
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
        if (r.amount() == null || r.amount().signum() <= 0 || r.amount().precision() - r.amount().scale() > 12
                || r.amount().scale() > 2) {
            throw ApiException.badRequest("Сумма должна быть больше нуля, не более двух знаков после запятой");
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
        Task task = facts.lock(id);
        if (task.ownerId() != user.id()) {
            throw ApiException.notFound("Задание не найдено");
        }
        if (task.status().isFinal()) {
            throw ApiException.conflict("Задание уже завершено: «" + task.status().label() + "»");
        }
        if (task.status() == TaskStatus.CANCEL_REQUESTED) {
            return get(user, id);
        }
        var d = jdbc.sql("""
                        select attempts, (locked_until is not null and locked_until > now()) as in_flight,
                               (select count(*) from delivery_attempt a where a.task_id = d.task_id) as tried
                        from delivery d where task_id = ? for update
                        """)
                .param(id)
                .query((rs, n) -> new Object[] {rs.getInt("attempts"), rs.getBoolean("in_flight"), rs.getLong("tried")})
                .single();
        boolean neverSent = (Integer) d[0] == 0 && !(Boolean) d[1] && (Long) d[2] == 0;
        if (neverSent) {
            jdbc.sql("""
                            update task set status = 'CANCELLED', updated_at = now(), finished_at = now(),
                                   next_reconcile_at = null where id = ?
                            """).param(id).update();
            jdbc.sql("update delivery set state = 'DONE', locked_until = null where task_id = ?").param(id).update();
            history.add(id, user.login(), "CANCELLED",
                    "Задание отменено инициатором до отправки во внешнюю систему.");
        } else {
            jdbc.sql("update task set status = 'CANCEL_REQUESTED', updated_at = now() where id = ?").param(id).update();
            jdbc.sql("""
                            update delivery set kind = 'CANCEL', state = 'PENDING', attempts = 0,
                                   next_attempt_at = now(), locked_until = null, last_error = null where task_id = ?
                            """).param(id).update();
            history.add(id, user.login(), "CANCEL_REQUESTED",
                    "Инициатор запросил отмену. Ждём подтверждения внешней системы.");
            problems.closeResolved(id, "Инициатор запросил отмену задания",
                    ProblemKind.DELIVERY_STALLED, ProblemKind.TECHNICAL_REJECTION, ProblemKind.RESULT_OVERDUE);
        }
        return get(user, id);
    }

    public TaskView get(CurrentUser user, UUID id) {
        List<TaskView> list = query(user, "t.id = ?", List.of(id), "", 1, 0);
        if (list.isEmpty()) {
            // чужое задание для инициатора неотличимо от несуществующего
            throw ApiException.notFound("Задание не найдено");
        }
        return list.get(0);
    }

    public record Filter(String status, String q, boolean attention) {
    }

    public PageResult<TaskView> list(CurrentUser user, Filter f, int page, int size) {
        size = Math.max(1, Math.min(size, 100));
        page = Math.max(0, page);
        StringBuilder where = new StringBuilder("true");
        List<Object> params = new ArrayList<>();
        boolean blocked = channel.isBlocked();
        if (f.status() != null && !f.status().isBlank()) {
            if ("DELAYED".equals(f.status())) {
                where.append(" and t.status = 'SENDING' and (d.attempts > 0 or ?)");
                params.add(blocked);
            } else if ("SENDING".equals(f.status())) {
                where.append(" and t.status = 'SENDING' and not (d.attempts > 0 or ?)");
                params.add(blocked);
            } else {
                try {
                    TaskStatus.valueOf(f.status());
                } catch (IllegalArgumentException e) {
                    throw ApiException.badRequest("Неизвестный статус");
                }
                where.append(" and t.status = ?");
                params.add(f.status());
            }
        }
        if (f.q() != null && !f.q().isBlank()) {
            String q = f.q().trim();
            if (q.matches("\\d{1,18}")) {
                where.append(" and (t.number = ? or t.recipient ilike ?)");
                params.add(Long.parseLong(q));
            } else {
                where.append(" and t.recipient ilike ?");
            }
            params.add("%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        if (f.attention()) {
            where.append(" and t.status in ('NOT_EXECUTED', 'REJECTED')"
                    + " and not exists (select 1 from task r where r.retry_of = t.id)");
        }
        List<Object> countParams = new ArrayList<>(params);
        String scope = scope(user, countParams);
        long total = jdbc.sql("select count(*) from task t join delivery d on d.task_id = t.id where "
                        + where + scope)
                .params(countParams).query(Long.class).single();
        return new PageResult<>(query(user, where.toString(), params, "order by t.created_at desc, t.number desc",
                size, page * size), total, page, size);
    }

    /** Инициатор видит только свои задания — ограничение накладывается на сервере в каждом запросе. */
    private static String scope(CurrentUser user, List<Object> params) {
        if (user.is(Role.INITIATOR)) {
            params.add(user.id());
            return " and t.owner_id = ?";
        }
        return "";
    }

    private List<TaskView> query(CurrentUser user, String where, List<Object> baseParams, String order,
                                 int limit, int offset) {
        List<Object> params = new ArrayList<>(baseParams);
        String scope = scope(user, params);
        params.add(limit);
        params.add(offset);
        boolean blocked = channel.isBlocked();
        boolean exchange = !user.is(Role.INITIATOR);
        return jdbc.sql("select " + Task.COLUMNS + """
                        , u.login as owner_login, u.display_name as owner_name,
                          d.kind as d_kind, d.state as d_state, d.attempts as d_attempts,
                          d.next_attempt_at as d_next, d.last_error as d_error,
                          o.number as o_number, o.status as o_status,
                          (select json_agg(json_build_object('id', r.id, 'number', r.number, 'status', r.status)
                                           order by r.number)
                           from task r where r.retry_of = t.id) as retried
                        from task t
                        join app_user u on u.id = t.owner_id
                        join delivery d on d.task_id = t.id
                        left join task o on o.id = t.retry_of
                        where\s""" + where + scope + " " + order + " limit ? offset ?")
                .params(params)
                .query((rs, n) -> {
                    Task t = Task.map(rs, n);
                    int attempts = rs.getInt("d_attempts");
                    List<TaskView.Link> retried = parseLinks(rs.getString("retried"));
                    TaskView.Link origin = t.retryOf() == null ? null : new TaskView.Link(t.retryOf(),
                            rs.getLong("o_number"), TaskStatus.valueOf(rs.getString("o_status")).label());
                    boolean delayed = t.status() == TaskStatus.SENDING && (attempts > 0 || blocked);
                    boolean owner = user.is(Role.INITIATOR) && t.ownerId() == user.id();
                    boolean needsAction = (t.status() == TaskStatus.NOT_EXECUTED || t.status() == TaskStatus.REJECTED)
                            && retried.isEmpty();
                    return new TaskView(t.id(), t.number(), t.kind(), t.recipient(), t.amount(), t.comment(),
                            t.status().name(), delayed ? "DELAYED" : t.status().name(),
                            delayed ? "Задерживается" : t.status().label(), needsAction,
                            hint(t, delayed, blocked, !retried.isEmpty()),
                            rs.getString("owner_login"), rs.getString("owner_name"), t.createdAt(), t.updatedAt(),
                            t.finishedAt(), t.reasonCategory(), t.reasonMessage(), t.cancelNote(), origin, retried,
                            owner && !t.status().isFinal() && t.status() != TaskStatus.CANCEL_REQUESTED,
                            owner && RETRYABLE.contains(t.status()),
                            exchange ? new TaskView.Exchange(t.operationId(), t.externalSeq(), rs.getString("d_kind"),
                                    rs.getString("d_state"), attempts, rs.getObject("d_next", OffsetDateTime.class),
                                    rs.getString("d_error")) : null);
                })
                .list();
    }

    private static List<TaskView.Link> parseLinks(String json) {
        List<TaskView.Link> links = new ArrayList<>();
        if (json == null) {
            return links;
        }
        // json_agg с тремя известными полями: разбираем без общего парсера, чтобы не тянуть его в запросы списка
        var m = java.util.regex.Pattern
                .compile("\"id\"\\s*:\\s*\"([0-9a-f-]+)\",\\s*\"number\"\\s*:\\s*(\\d+),\\s*\"status\"\\s*:\\s*\"([A-Z_]+)\"")
                .matcher(json);
        while (m.find()) {
            links.add(new TaskView.Link(UUID.fromString(m.group(1)), Long.parseLong(m.group(2)),
                    TaskStatus.valueOf(m.group(3)).label()));
        }
        return links;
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
            case CANCEL_REQUESTED -> "Ждём подтверждения отмены от внешней системы.";
            case COMPLETED -> t.cancelNote() != null ? "Результат получен. " + t.cancelNote() : "Результат получен.";
            case NOT_EXECUTED -> "Внешняя система не исполнила задание: " + reason + "."
                    + (retried ? " Задание уже повторено." : " Вы можете повторить задание.");
            case REJECTED -> "Задание отклонено: " + reason + "."
                    + (retried ? " Задание уже повторено." : " Исправьте данные и повторите.");
            case CANCELLED -> "Задание отменено и исполнено не будет.";
        };
    }

    public record EventView(OffsetDateTime at, String actor, String type, String message, boolean technical) {
    }

    /** История задания. Инициатор видит только записи, не содержащие технических подробностей обмена. */
    public List<EventView> events(CurrentUser user, UUID id) {
        get(user, id);
        return jdbc.sql("select at, actor, type, message, public from task_event where task_id = ? "
                        + (user.is(Role.INITIATOR) ? "and public " : "") + "order by id")
                .param(id)
                .query((rs, n) -> new EventView(rs.getObject("at", OffsetDateTime.class), rs.getString("actor"),
                        rs.getString("type"), rs.getString("message"), !rs.getBoolean("public")))
                .list();
    }

    /** Попытки доставки и входящие сообщения по заданию — для оператора и наблюдателя. */
    public Map<String, Object> exchangeLog(CurrentUser user, UUID id) {
        user.require(Role.OPERATOR, Role.OBSERVER);
        get(user, id);
        return Map.of(
                "attempts", jdbc.sql("""
                                select attempt_id, kind, trigger, started_at, finished_at, outcome, http_status, detail
                                from delivery_attempt where task_id = ? order by id
                                """).param(id).query().listOfRows(),
                "messages", jdbc.sql("""
                                select id, received_at, disposition, event_id, seq, state, source_time, note,
                                       left(raw, 2000) as raw
                                from inbound_message where task_id = ? order by id
                                """).param(id).query().listOfRows());
    }
}
