import { useEffect, useState, type FormEvent } from "react";
import { api, ApiError } from "../api";
import { KIND_OPTIONS } from "../format";
import { navigate } from "../hooks";
import type { Task } from "../types";
import { ErrorBox, Notice } from "../ui";

/**
 * Форма создания задания. Ключ запроса создаётся один раз при открытии формы: повторная отправка
 * (зависший экран, двойное нажатие) вернёт уже созданное задание, а не создаст второе.
 */
export function NewTask({ retryOf }: { retryOf: string | null }) {
  const [requestKey] = useState(() => crypto.randomUUID());
  const [origin, setOrigin] = useState<Task | null>(null);
  // при повторе форма недоступна, пока не загружено исходное задание: иначе ответ затёр бы ввод
  const [ready, setReady] = useState(retryOf === null);
  const [kind, setKind] = useState("PAYMENT");
  const [recipient, setRecipient] = useState("");
  const [amount, setAmount] = useState("");
  const [comment, setComment] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!retryOf) return;
    api
      .get<Task>(`/api/tasks/${retryOf}`)
      .then((t) => {
        setOrigin(t);
        setKind(t.kind);
        setRecipient(t.recipient);
        setAmount(String(t.amount));
        setComment(t.comment);
        setReady(true);
      })
      .catch((e: Error) => setError(`Не удалось загрузить исходное задание: ${e.message}`));
  }, [retryOf]);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    const value = Number(amount.replace(",", "."));
    if (!recipient.trim()) {
      setError("Укажите получателя.");
      return;
    }
    if (!Number.isFinite(value) || value <= 0) {
      setError("Сумма должна быть числом больше нуля.");
      return;
    }
    setBusy(true);
    setError(null);
    try {
      const task = await api.post<Task>("/api/tasks", {
        requestKey,
        kind,
        recipient: recipient.trim(),
        amount: value,
        comment: comment.trim(),
        retryOf: retryOf ?? undefined,
      });
      navigate(`/tasks/${task.id}`);
    } catch (err) {
      const status = err instanceof ApiError ? err.status : 0;
      // при сбое связи или сервиса задание могло быть создано; ключ запроса прежний, поэтому
      // повторное нажатие безопасно. При ошибке в данных подсказка была бы неверной.
      const retryable = status === 0 || status >= 500;
      setError((err as Error).message + (retryable ? " Можно нажать «Отправить» ещё раз — второе задание не создастся." : ""));
      setBusy(false);
    }
  };

  return (
    <section className="narrow">
      <h1>{retryOf ? "Повтор задания" : "Новое задание"}</h1>
      {origin && (
        <Notice>
          Повтор задания № {origin.number} ({origin.statusLabel.toLowerCase()}). Будет создано новое задание; исходное
          останется в истории. При необходимости исправьте данные.
        </Notice>
      )}
      <form className="card" onSubmit={submit} aria-busy={!ready}>
        <fieldset disabled={!ready} className="plain">
        <label className="field">
          <span>Вид поручения</span>
          <select value={kind} onChange={(e) => setKind(e.target.value)}>
            {KIND_OPTIONS.map((k) => (
              <option key={k.value} value={k.value}>
                {k.label}
              </option>
            ))}
          </select>
        </label>
        <label className="field">
          <span>Получатель</span>
          <input value={recipient} onChange={(e) => setRecipient(e.target.value)} maxLength={200} autoFocus />
        </label>
        <label className="field">
          <span>Сумма, ₽</span>
          <input value={amount} onChange={(e) => setAmount(e.target.value)} inputMode="decimal" placeholder="0,00" />
        </label>
        <label className="field">
          <span>Комментарий (необязательно)</span>
          <textarea value={comment} onChange={(e) => setComment(e.target.value)} rows={3} maxLength={1000} />
        </label>
        </fieldset>
        <ErrorBox message={error} />
        <div className="actions">
          <button className="btn btn-primary" disabled={busy || !ready}>
            {busy ? "Отправляется…" : "Отправить"}
          </button>
          <button type="button" className="btn" onClick={() => history.back()} disabled={busy}>
            Отмена
          </button>
        </div>
      </form>
    </section>
  );
}
