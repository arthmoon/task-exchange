-- Пользователи и вход
create table app_user (
    id            bigserial primary key,
    login         text        not null unique,
    password_hash text        not null,
    display_name  text        not null,
    role          text        not null check (role in ('INITIATOR', 'OPERATOR', 'OBSERVER'))
);

create table auth_token (
    token_hash text        primary key,
    user_id    bigint      not null references app_user (id),
    created_at timestamptz not null default now(),
    expires_at timestamptz not null
);

-- Задания
create sequence task_number_seq start 1001;

create table task (
    id                uuid           primary key,
    number            bigint         not null unique default nextval('task_number_seq'),
    owner_id          bigint         not null references app_user (id),
    -- ключ одной отправки формы: повторная отправка возвращает то же задание (D01)
    request_key       text           not null,
    -- постоянный идентификатор операции во внешней системе (D03)
    operation_id      uuid           not null unique,
    kind              text           not null,
    recipient         text           not null,
    amount            numeric(14, 2) not null,
    comment           text           not null default '',
    status            text           not null check (status in (
        'SENDING', 'ACCEPTED', 'OPERATOR_REVIEW', 'CANCEL_REQUESTED',
        'COMPLETED', 'NOT_EXECUTED', 'REJECTED', 'CANCELLED')),
    retry_of          uuid           references task (id),
    -- номер последнего применённого сообщения источника (D04)
    external_seq      bigint         not null default 0,
    reason_category   text,
    reason_code       text,
    reason_message    text,
    cancel_note       text,
    accepted_at       timestamptz,
    finished_at       timestamptz,
    next_reconcile_at timestamptz,
    created_at        timestamptz    not null default now(),
    updated_at        timestamptz    not null default now(),
    constraint task_request_key_uq unique (owner_id, request_key)
);

create index task_owner_created_idx on task (owner_id, created_at desc);
create index task_created_idx on task (created_at desc);
create index task_status_idx on task (status);
create index task_retry_of_idx on task (retry_of) where retry_of is not null;
create index task_reconcile_idx on task (next_reconcile_at) where next_reconcile_at is not null;

-- Очередь исходящих действий: одна строка на задание, создаётся в одной транзакции с заданием (D07)
create table delivery (
    task_id         uuid        primary key references task (id),
    kind            text        not null check (kind in ('SUBMIT', 'CANCEL')),
    state           text        not null check (state in ('PENDING', 'HELD', 'DONE')),
    attempts        int         not null default 0,
    next_attempt_at timestamptz not null default now(),
    locked_until    timestamptz,
    last_error      text,
    last_error_at   timestamptz
);

create index delivery_due_idx on delivery (next_attempt_at) where state = 'PENDING';

-- Попытки доставки: у каждой свой идентификатор для трассировки (D04)
create table delivery_attempt (
    id          bigserial   primary key,
    task_id     uuid        not null references task (id),
    attempt_id  uuid        not null unique,
    kind        text        not null check (kind in ('SUBMIT', 'CANCEL', 'STATUS')),
    trigger     text        not null check (trigger in ('AUTO', 'MANUAL', 'RECONCILE', 'PROBE')),
    started_at  timestamptz not null default now(),
    finished_at timestamptz,
    outcome     text,
    http_status int,
    detail      text
);

create index delivery_attempt_task_idx on delivery_attempt (task_id, id);

-- Входящие сообщения внешней системы: сохраняются до обработки, включая повторные и неразобранные
create table inbound_message (
    id           bigserial   primary key,
    received_at  timestamptz not null default now(),
    raw          text        not null,
    disposition  text        not null check (disposition in (
        'RECEIVED', 'APPLIED', 'DUPLICATE', 'STALE', 'UNKNOWN_OPERATION', 'UNPARSEABLE')),
    event_id     text,
    operation_id uuid,
    seq          bigint,
    state        text,
    source_time  timestamptz,
    task_id      uuid        references task (id),
    note         text
);

create index inbound_task_idx on inbound_message (task_id, id);
create index inbound_event_idx on inbound_message (event_id);
create index inbound_pending_idx on inbound_message (id) where disposition = 'RECEIVED';

-- История задания: значимые изменения и действия людей
create table task_event (
    id      bigserial   primary key,
    task_id uuid        not null references task (id),
    at      timestamptz not null default now(),
    actor   text        not null,
    type    text        not null,
    message text        not null,
    -- виден ли инициатору (технические подробности ему не показываются)
    public  boolean     not null default true
);

create index task_event_task_idx on task_event (task_id, id);

-- Состояние канала обмена: единственная строка
create table channel_state (
    id                   int         primary key check (id = 1),
    state                text        not null check (state in ('OPEN', 'BLOCKED')),
    incident_id          bigint,
    consecutive_failures int         not null default 0,
    -- с какого момента идут подряд неудачные отправки (пусто — последняя отправка была удачной)
    failing_since        timestamptz,
    next_probe_at        timestamptz,
    updated_at           timestamptz not null default now()
);

insert into channel_state (id, state) values (1, 'OPEN');

-- Сбои канала: общие проблемы обмена
create table channel_incident (
    id                  bigserial   primary key,
    kind                text        not null check (kind in ('ACCESS', 'CONTRACT', 'UNAVAILABLE')),
    opened_at           timestamptz not null default now(),
    opened_by           text        not null,
    http_status         int,
    last_error          text,
    trigger_task_id     uuid        references task (id),
    waiting_at_open     int         not null default 0,
    closed_at           timestamptz,
    closed_by           text,
    close_reason        text,
    waiting_at_close    int,
    -- когда отложенные во время сбоя проблемы возвращены в текущие (D06)
    deferred_returned_at timestamptz
);

create unique index channel_incident_active_uq on channel_incident ((1)) where closed_at is null;

-- Проблемы заданий: очереди оператора «Текущие» и «Отложенные» (D06)
create table problem (
    id                  bigserial   primary key,
    kind                text        not null check (kind in (
        'DELIVERY_STALLED', 'UNKNOWN_OUTCOME', 'RESULT_OVERDUE', 'CANCEL_STALLED',
        'TECHNICAL_REJECTION', 'TECHNICAL_FAILURE_INFO', 'UNPROCESSED_MESSAGE', 'FACT_CONFLICT')),
    state               text        not null check (state in ('CURRENT', 'DEFERRED', 'CLOSED')),
    task_id             uuid        references task (id),
    inbound_id          bigint      references inbound_message (id),
    details             text        not null default '',
    opened_at           timestamptz not null default now(),
    deferred_at         timestamptz,
    deferred_by         text,
    defer_reason        text,
    deferred_incident_id bigint     references channel_incident (id),
    closed_at           timestamptz,
    closed_by           text,
    close_note          text
);

create unique index problem_open_uq on problem (task_id, kind) where state <> 'CLOSED' and task_id is not null;
create index problem_state_idx on problem (state, opened_at);

create table problem_log (
    id         bigserial   primary key,
    problem_id bigint      not null references problem (id),
    at         timestamptz not null default now(),
    actor      text        not null,
    action     text        not null,
    note       text        not null default ''
);

create index problem_log_problem_idx on problem_log (problem_id, id);
