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

/**
 * Подтверждение действия, при необходимости с обязательным пояснением.
 * Построено на встроенном элементе dialog: фокус не уходит на страницу под окном и возвращается
 * на открывшую кнопку после закрытия. Во время выполнения запроса окно не закрывается.
 */
export function Dialog({ title, children, confirmLabel, noteLabel, danger, onConfirm, onClose }: DialogProps) {
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const element = useRef<HTMLDialogElement>(null);
  const busyRef = useRef(false);
  const closeRef = useRef(onClose);
  closeRef.current = onClose;

  // окно открывается один раз; перерисовки родителя (опрос данных) фокус не трогают
  useEffect(() => {
    const dialog = element.current;
    // запоминаем, откуда открыли окно: к моменту закрытия оно уже убрано со страницы,
    // и браузер сам фокус не вернёт
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    dialog?.showModal();
    return () => {
      dialog?.close();
      if (opener?.isConnected) {
        opener.focus();
      }
    };
  }, []);

  const requestClose = () => {
    if (!busyRef.current) {
      closeRef.current();
    }
  };

  const submit = async () => {
    if (noteLabel && !note.trim()) {
      setError("Заполните пояснение.");
      return;
    }
    busyRef.current = true;
    setBusy(true);
    setError(null);
    try {
      await onConfirm(note.trim());
      busyRef.current = false;
      closeRef.current();
    } catch (e) {
      busyRef.current = false;
      setError((e as Error).message);
      setBusy(false);
    }
  };

  return (
    <dialog
      ref={element}
      className="dialog"
      aria-label={title}
      onCancel={(e) => {
        // Escape: окно закрывает родитель, а не браузер, и только если запрос не выполняется
        e.preventDefault();
        requestClose();
      }}
      onMouseDown={(e) => e.target === element.current && requestClose()}
    >
      <div className="dialog-body">
        <h2>{title}</h2>
        {children && <div className="dialog-text">{children}</div>}
        {noteLabel && (
          <label className="field">
            <span>{noteLabel}</span>
            <textarea autoFocus value={note} onChange={(e) => setNote(e.target.value)} rows={3} maxLength={500} />
          </label>
        )}
        <ErrorBox message={error} />
        <div className="actions end">
          {/* у опасного действия первой в фокусе оказывается безопасная кнопка */}
          <button className="btn" onClick={requestClose} disabled={busy} autoFocus={!noteLabel && danger}>
            Не сейчас
          </button>
          <button
            className={`btn ${danger ? "btn-danger" : "btn-primary"}`}
            onClick={submit}
            disabled={busy}
            autoFocus={!noteLabel && !danger}
          >
            {busy ? "Выполняется…" : confirmLabel}
          </button>
        </div>
      </div>
    </dialog>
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
