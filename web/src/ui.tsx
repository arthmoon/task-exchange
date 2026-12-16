import { useEffect, useRef, useState, type ReactNode } from "react";

/** Цвет статуса. Зелёный — только у «Выполнено»: он означает полученный результат работы. */
const STATUS_TONE: Record<string, string> = {
  SENDING: "neutral",
  DELAYED: "wait",
  ACCEPTED: "progress",
  OPERATOR_REVIEW: "wait",
  CANCEL_REQUESTED: "wait",
  COMPLETED: "done",
  NOT_EXECUTED: "bad",
  REJECTED: "bad",
  CANCELLED: "muted",
};

export function StatusBadge({ status, label }: { status: string; label: string }) {
  return (
    <span className={`badge badge-${STATUS_TONE[status] ?? "neutral"}`}>
      {status === "COMPLETED" && <span aria-hidden="true">✓ </span>}
      {label}
    </span>
  );
}

export function ErrorBox({ message }: { message: string | null }) {
  return message ? (
    <div className="notice notice-error" role="alert">
      {message}
    </div>
  ) : null;
}

export function Notice({ children, tone = "info" }: { children: ReactNode; tone?: "info" | "ok" | "warn" }) {
  return <div className={`notice notice-${tone}`}>{children}</div>;
}

export function Loading() {
  return <p className="muted">Загрузка…</p>;
}

export function Empty({ children }: { children: ReactNode }) {
  return <p className="empty">{children}</p>;
}

interface DialogProps {
  title: string;
  /** Пояснение, что произойдёт. */
  children?: ReactNode;
  confirmLabel: string;
  /** Если задано — нужен текст; пустой текст не принимается. */
  noteLabel?: string;
  danger?: boolean;
  onConfirm: (note: string) => Promise<void>;
  onClose: () => void;
}

/** Подтверждение действия, при необходимости с обязательным пояснением. */
export function Dialog({ title, children, confirmLabel, noteLabel, danger, onConfirm, onClose }: DialogProps) {
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const field = useRef<HTMLTextAreaElement>(null);
  const confirm = useRef<HTMLButtonElement>(null);

  useEffect(() => {
    (field.current ?? confirm.current)?.focus();
    const onKey = (e: KeyboardEvent) => e.key === "Escape" && onClose();
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [onClose]);

  const submit = async () => {
    if (noteLabel && !note.trim()) {
      setError("Заполните пояснение.");
      return;
    }
    setBusy(true);
    setError(null);
    try {
      await onConfirm(note.trim());
      onClose();
    } catch (e) {
      setError((e as Error).message);
      setBusy(false);
    }
  };

  return (
    <div className="overlay" onMouseDown={(e) => e.target === e.currentTarget && onClose()}>
      <div className="dialog" role="dialog" aria-modal="true" aria-label={title}>
        <h2>{title}</h2>
        {children && <div className="dialog-text">{children}</div>}
        {noteLabel && (
          <label className="field">
            <span>{noteLabel}</span>
            <textarea ref={field} value={note} onChange={(e) => setNote(e.target.value)} rows={3} maxLength={500} />
          </label>
        )}
        <ErrorBox message={error} />
        <div className="actions end">
          <button className="btn" onClick={onClose} disabled={busy}>
            Не сейчас
          </button>
          <button ref={confirm} className={`btn ${danger ? "btn-danger" : "btn-primary"}`} onClick={submit} disabled={busy}>
            {busy ? "Выполняется…" : confirmLabel}
          </button>
        </div>
      </div>
    </div>
  );
}

export function Pager({ page, size, total, onPage }: { page: number; size: number; total: number; onPage: (p: number) => void }) {
  const pages = Math.max(1, Math.ceil(total / size));
  if (total <= size) {
    return <p className="muted small">Всего: {total}</p>;
  }
  return (
    <div className="pager">
      <button className="btn btn-small" disabled={page === 0} onClick={() => onPage(page - 1)}>
        ← Назад
      </button>
      <span className="muted small">
        Страница {page + 1} из {pages} · всего {total}
      </span>
      <button className="btn btn-small" disabled={page + 1 >= pages} onClick={() => onPage(page + 1)}>
        Вперёд →
      </button>
    </div>
  );
}
