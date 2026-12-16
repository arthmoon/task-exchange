-- Правило «подряд не прошли отправки нескольких разных заданий» считается от последней удачной отправки:
-- вместо момента начала неудач храним момент последнего успеха.
alter table channel_state rename column failing_since to last_success_at;
update channel_state set last_success_at = now();
alter table channel_state alter column last_success_at set default now();
alter table channel_state alter column last_success_at set not null;

-- Новый итог обработки входящего сообщения: состояние противоречит итогу задания.
alter table inbound_message drop constraint inbound_message_disposition_check;
alter table inbound_message add constraint inbound_message_disposition_check check (disposition in (
    'RECEIVED', 'APPLIED', 'DUPLICATE', 'STALE', 'CONFLICT', 'UNKNOWN_OPERATION', 'UNPARSEABLE'));
