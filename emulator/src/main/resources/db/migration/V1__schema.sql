-- Собственное состояние эмулятора внешней системы (D08)
create table operation (
    operation_id    uuid        primary key,
    payload         text        not null,
    payload_hash    text        not null,
    recipient       text        not null default '',
    state           text        not null check (state in ('RECEIVED', 'COMPLETED', 'FAILED', 'CANCELLED')),
    seq             bigint      not null,
    received_at     timestamptz not null default now(),
    execute_at      timestamptz,
    updated_at      timestamptz not null default now(),
    result_category text,
    result_code     text,
    result_message  text,
    execution_count int         not null default 0
);

create index operation_due_idx on operation (execute_at) where state = 'RECEIVED';
create index operation_received_idx on operation (received_at desc);

-- Фактические исполнения: одна строка на каждое исполнение. Независимый учёт числа исполнений (D08)
create table execution (
    id           bigserial   primary key,
    operation_id uuid        not null references operation (operation_id),
    executed_at  timestamptz not null default now(),
    outcome      text        not null
);

create index execution_operation_idx on execution (operation_id);

-- Журнал обращений: каждая попытка доставки со своим идентификатором
create table receipt (
    id           bigserial   primary key,
    at           timestamptz not null default now(),
    operation_id text,
    attempt_id   text,
    action       text        not null,
    http_status  int         not null,
    outcome      text        not null
);

create index receipt_operation_idx on receipt (operation_id, id);

-- Исходящие сообщения о состоянии операций: доставляются, пока получатель не подтвердит
create table outbound_event (
    id           bigserial   primary key,
    event_id     uuid        not null,
    operation_id uuid        not null,
    seq          bigint      not null,
    body         text        not null,
    created_at   timestamptz not null default now(),
    deliver_at   timestamptz not null default now(),
    delivered_at timestamptz,
    attempts     int         not null default 0,
    last_error   text
);

create index outbound_due_idx on outbound_event (deliver_at) where delivered_at is null;

create table settings (
    id     int  primary key check (id = 1),
    faults text not null
);

insert into settings (id, faults) values (1, '{}');
