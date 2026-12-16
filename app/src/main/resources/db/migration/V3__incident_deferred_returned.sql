-- Сколько отложенных проблем возвращено в текущие после закрытия сбоя: в журнале это показывается,
-- только когда такие проблемы были.
alter table channel_incident add column deferred_returned int;
