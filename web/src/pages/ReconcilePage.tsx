import { useState } from "react";
import { api } from "../api";
import { time } from "../format";
import type { Comparison, User } from "../types";
import { ErrorBox, Notice } from "../ui";

const VERDICT: Record<Comparison["verdict"], string> = {
  MATCH: "совпадает",
  FIXED: "расхождение устранено",
  MISMATCH: "расхождение",
  NOT_SENT: "не отправлялось",
  UNAVAILABLE: "не проверено",
};

/**
 * Сверка сведений двух систем (D07): по каждому отправленному, но не завершённому заданию состояние
 * запрашивается у внешней системы. Недостающие сведения применяются, остальные расхождения показываются.
 */
export function ReconcilePage({ user }: { user: User }) {
  const operator = user.role === "OPERATOR";
  const [result, setResult] = useState<{ items: Comparison[]; at: string } | null>(null);
  const [onlyIssues, setOnlyIssues] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const run = async () => {
    setBusy(true);
    setError(null);
    try {
      setResult({ items: await api.post<Comparison[]>("/api/ops/reconcile"), at: new Date().toISOString() });
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  const issues = result?.items.filter((c) => c.verdict !== "MATCH") ?? [];
  const shown = onlyIssues ? issues : (result?.items ?? []);

  return (
    <section>
      <h1>Сверка с внешней системой</h1>
      <p className="muted">
        Для каждого задания, которое отправлялось, но ещё не завершено, приложение запрашивает состояние операции у
        внешней системы и сравнивает его со своим. Если у внешней системы есть сведения, которых нет у нас (например,
        сообщение о результате потерялось), они применяются. Остальные расхождения показываются списком. Одно
        задание, в том числе завершённое, сверяется в его карточке.
      </p>
      {operator ? (
        <button className="btn btn-primary" onClick={run} disabled={busy}>
          {busy ? "Сверяется…" : "Сверить незавершённые"}
        </button>
      ) : (
        <Notice>Сверку запускает оператор. Результаты сверки по каждому заданию видны в его истории.</Notice>
      )}
      <ErrorBox message={error} />
      {result && (
        <>
          <h2>Результат сверки в {time(result.at)}</h2>
          <div className="tiles">
            <div className="tile">
              <span className="tile-value">{result.items.length}</span>
              <span>заданий проверено</span>
            </div>
            <div className="tile">
              <span className="tile-value">{issues.filter((c) => c.verdict === "FIXED").length}</span>
              <span>расхождений устранено</span>
            </div>
            <div className="tile">
              <span className="tile-value">{issues.filter((c) => c.verdict === "MISMATCH").length}</span>
              <span>расхождений требуют разбора</span>
            </div>
            <div className="tile">
              <span className="tile-value">{issues.filter((c) => c.verdict === "UNAVAILABLE").length}</span>
              <span>не удалось проверить</span>
            </div>
          </div>
          <label className="check">
            <input type="checkbox" checked={onlyIssues} onChange={(e) => setOnlyIssues(e.target.checked)} />
            Только расхождения и непроверенные
          </label>
          {shown.length === 0 ? (
            <p className="empty">
              {result.items.length === 0
                ? "Незавершённых заданий, которые уже отправлялись, сейчас нет."
                : "Расхождений нет: сведения двух систем совпадают."}
            </p>
          ) : (
            <table className="table">
              <thead>
                <tr>
                  <th>Задание</th>
                  <th>Итог</th>
                  <th>Статус у нас</th>
                  <th className="num">Исполнений во внешней системе</th>
                  <th>Подробности</th>
                </tr>
              </thead>
              <tbody>
                {shown.map((c) => (
                  <tr key={c.taskId}>
                    <td>
                      <a href={`#/tasks/${c.taskId}`}>№ {c.number}</a>
                    </td>
                    <td>{VERDICT[c.verdict]}</td>
                    <td>{c.statusLabel}</td>
                    <td className="num">{c.executionCount ?? "—"}</td>
                    <td className="small">{c.message}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </>
      )}
    </section>
  );
}
