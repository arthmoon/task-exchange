export type Role = "INITIATOR" | "OPERATOR" | "OBSERVER";

export interface User {
  id: number;
  login: string;
  displayName: string;
  role: Role;
}

export interface TaskLink {
  id: string;
  number: number;
  statusLabel: string;
}

/** Сведения об обмене; инициатору не передаются. */
export interface TaskExchange {
  operationId: string;
  externalSeq: number;
  deliveryKind: string;
  deliveryState: string;
  attempts: number;
  nextAttemptAt: string | null;
  lastError: string | null;
  /** Действует сбой канала: отправка приостановлена для всех заданий. */
  channelBlocked: boolean;
}

export interface Task {
  id: string;
  number: number;
  kind: string;
  recipient: string;
  amount: number;
  comment: string;
  status: string;
  /** Отличается от status только значением DELAYED («Задерживается»). */
  displayStatus: string;
  statusLabel: string;
  actionRequired: boolean;
  hint: string;
  ownerLogin: string;
  ownerName: string;
  createdAt: string;
  updatedAt: string;
  finishedAt: string | null;
  reasonCategory: string | null;
  reasonMessage: string | null;
  cancelNote: string | null;
  retryOf: TaskLink | null;
  retriedBy: TaskLink[];
  canCancel: boolean;
  canRetry: boolean;
  exchange: TaskExchange | null;
}

export interface Page<T> {
  items: T[];
  total: number;
  page: number;
  size: number;
}

export interface TaskEvent {
  at: string;
  actor: string;
  type: string;
  message: string;
  technical: boolean;
}

export interface Attempt {
  attempt_id: string;
  kind: string;
  trigger: string;
  started_at: string;
  finished_at: string | null;
  outcome: string | null;
  http_status: number | null;
  detail: string | null;
}

export interface InboundMessage {
  id: number;
  received_at: string;
  disposition: string;
  event_id: string | null;
  seq: number | null;
  state: string | null;
  note: string | null;
  raw: string;
}

export interface ExchangeLog {
  attempts: Attempt[];
  messages: InboundMessage[];
}

export interface Problem {
  id: number;
  kind: string;
  kindLabel: string;
  closesItself: boolean;
  state: "CURRENT" | "DEFERRED" | "CLOSED";
  taskId: string | null;
  taskNumber: number | null;
  taskStatusLabel: string | null;
  inboundId: number | null;
  inboundRaw: string | null;
  details: string;
  openedAt: string;
  deferredAt: string | null;
  deferredBy: string | null;
  deferReason: string | null;
  deferredIncidentId: number | null;
  closedAt: string | null;
  closedBy: string | null;
  closeNote: string | null;
}

export interface ProblemLogEntry {
  at: string;
  actor: string;
  action: string;
  note: string;
}

export interface ProblemList {
  items: Problem[];
  counts: { current: number; deferred: number; closed: number };
  /** Сколько строк сервер отдаёт самое большее. */
  limit: number;
}

export interface Incident {
  id: number;
  kind: string;
  kindLabel: string;
  openedAt: string;
  openedBy: string;
  httpStatus: number | null;
  lastError: string | null;
  waitingAtOpen: number;
  closedAt: string | null;
  closedBy: string | null;
  closeReason: string | null;
  waitingAtClose: number | null;
  deferredReturnedAt: string | null;
  /** Сколько отложенных проблем вернулось в текущие после сбоя. */
  deferredReturned: number | null;
}

export interface Channel {
  state: "OPEN" | "BLOCKED";
  waiting: number;
  incident?: Incident;
}

export interface Summary {
  byStatus: Record<string, number>;
  total: number;
  problems: { current: number; deferred: number };
  channel: Channel;
  retrying: number;
  /** Часть заданий в статусе «Отправляется», которая показывается как «Задерживается». */
  delayed: number;
}

export interface ReportRow {
  number: number;
  ownerName: string;
  kind: string;
  recipient: string;
  amount: number;
  createdAt: string;
  finishedAt: string;
}

export interface Report {
  from: string;
  to: string;
  completed: number;
  amount: number;
  items: ReportRow[];
}

export interface Comparison {
  taskId: string;
  number: number;
  statusLabel: string;
  externalState: string | null;
  executionCount: number | null;
  verdict: "MATCH" | "FIXED" | "MISMATCH" | "NOT_SENT" | "UNAVAILABLE";
  message: string;
}
