const KINDS: Record<string, string> = {
  PAYMENT: "Оплата",
  TRANSFER: "Перевод",
  REPORT: "Выгрузка отчёта",
  RECONCILIATION: "Сверка остатков",
};

export const KIND_OPTIONS = Object.entries(KINDS).map(([value, label]) => ({ value, label }));

export function kindLabel(kind: string): string {
  return KINDS[kind] ?? kind;
}

export function money(value: number): string {
  // демонстрационные поручения ведутся в рублях
  return new Intl.NumberFormat("ru-RU", { style: "currency", currency: "RUB" }).format(value);
}

export function dateTime(value: string | null | undefined): string {
  if (!value) {
    return "—";
  }
  return new Date(value).toLocaleString("ru-RU", {
    day: "2-digit",
    month: "2-digit",
    year: "numeric",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  });
}

export function time(value: string | null | undefined): string {
  return value ? new Date(value).toLocaleTimeString("ru-RU") : "—";
}

/** Статусы для фильтра. «Задерживается» — не хранимый статус, но пользователю он виден как отдельный. */
export const STATUS_FILTERS = [
  { value: "", label: "Все статусы" },
  { value: "SENDING", label: "Отправляется" },
  { value: "DELAYED", label: "Задерживается" },
  { value: "ACCEPTED", label: "Принято в работу" },
  { value: "OPERATOR_REVIEW", label: "Разбирается оператором" },
  { value: "CANCEL_REQUESTED", label: "Отмена запрошена" },
  { value: "COMPLETED", label: "Выполнено" },
  { value: "NOT_EXECUTED", label: "Не исполнено" },
  { value: "REJECTED", label: "Отклонено" },
  { value: "CANCELLED", label: "Отменено" },
];

export const STATUS_LABELS: Record<string, string> = Object.fromEntries(
  STATUS_FILTERS.filter((s) => s.value).map((s) => [s.value, s.label]),
);

const OUTCOMES: Record<string, string> = {
  OK: "принято",
  OK_ALREADY_KNOWN: "уже известно внешней системе",
  TOO_LATE: "отменить поздно",
  UNKNOWN_OPERATION: "операции нет",
  REJECTED_CONTENT: "отказ по содержанию",
  REJECTED_TECHNICAL: "технический отказ",
  TEMPORARY: "временная ошибка",
  CHANNEL_ACCESS: "нет доступа",
  CHANNEL_CONTRACT: "не сходится контракт",
  UNPARSEABLE: "ответ не разобран",
};

export function outcomeLabel(outcome: string | null): string {
  return outcome ? (OUTCOMES[outcome] ?? outcome) : "нет ответа";
}

const STATES: Record<string, string> = {
  RECEIVED: "получена",
  COMPLETED: "исполнена",
  FAILED: "не исполнена",
  CANCELLED: "отменена",
};

/** Состояние операции во внешней системе — словами, как в контракте. */
export const stateLabel = (v: string | null) => (v ? (STATES[v] ?? v) : "—");

const PROBLEM_ACTIONS: Record<string, string> = {
  OPENED: "возникла",
  DEFERRED: "отложена",
  RETURNED: "возвращена в текущие",
  CLOSED: "закрыта",
};

export const problemAction = (v: string) => PROBLEM_ACTIONS[v] ?? v;

const ATTEMPT_KINDS: Record<string, string> = { SUBMIT: "Отправка", CANCEL: "Отмена", STATUS: "Запрос состояния" };
const TRIGGERS: Record<string, string> = { AUTO: "автоматически", MANUAL: "оператор", RECONCILE: "сверка", PROBE: "проба канала" };
const DISPOSITIONS: Record<string, string> = {
  RECEIVED: "ожидает обработки",
  APPLIED: "применено",
  DUPLICATE: "повтор, не применено",
  STALE: "устарело, не применено",
  CONFLICT: "противоречит итогу, не применено",
  UNKNOWN_OPERATION: "операция не найдена",
  UNPARSEABLE: "не разобрано",
};

export const attemptKind = (v: string) => ATTEMPT_KINDS[v] ?? v;
export const triggerLabel = (v: string) => TRIGGERS[v] ?? v;
export const dispositionLabel = (v: string) => DISPOSITIONS[v] ?? v;
