import { useState } from "react";
import { api, download } from "../api";
import { dateTime, kindLabel, money } from "../format";
import { usePolling } from "../hooks";
import type { Report, User } from "../types";
import { Empty, ErrorBox, Loading } from "../ui";

/** Дата в местном времени пользователя: границы периода считаются в его часовом поясе. */
const iso = (d: Date) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
const ZONE = Intl.DateTimeFormat().resolvedOptions().timeZone;

/** Отчёт о выполнении: только задания, по которым получен результат работы (D02). */
export function ReportPage({ user }: { user: User }) {
  const [to, setTo] = useState(() => iso(new Date()));
  const [from, setFrom] = useState(() => iso(new Date(Date.now() - 30 * 86400000)));
  const [error, setError] = useState<string | null>(null);
  const query = `from=${from}&to=${to}&zone=${encodeURIComponent(ZONE)}`;
  const report = usePolling(() => api.get<Report>(`/api/report?${query}`), [query], 10000);
  const own = user.role === "INITIATOR";

  return (
    <section>
      <div className="page-head">
        <h1>Отчёт о выполнении</h1>
        <button
          className="btn"
          onClick={() => download(`/api/report.csv?${query}`, `report-${from}-${to}.csv`).catch((e: Error) => setError(e.message))}
        >
          Выгрузить CSV
        </button>
      </div>
      <p className="muted">
        В отчёт входят только задания со статусом «Выполнено» — те, по которым внешняя система сообщила результат.
        {own ? " Показаны ваши задания." : " Показаны задания всех инициаторов."}
      </p>
      <div className="filters">
        <label>
          с <input type="date" value={from} max={to} onChange={(e) => e.target.value && setFrom(e.target.value)} />
        </label>
        <label>
          по <input type="date" value={to} min={from} onChange={(e) => e.target.value && setTo(e.target.value)} />
        </label>
      </div>
      <ErrorBox message={report.error ?? error} />
      {report.loading && !report.data && <Loading />}
      {report.data && (
        <>
          <div className="tiles">
            <div className="tile">
              <span className="tile-value">{report.data.completed}</span>
              <span>выполнено заданий</span>
            </div>
            <div className="tile">
              <span className="tile-value">{money(report.data.amount)}</span>
              <span>на сумму</span>
            </div>
          </div>
          {report.data.items.length === 0 ? (
            <Empty>За этот период выполненных заданий нет.</Empty>
          ) : (
            <table className="table">
              <thead>
                <tr>
                  <th>№</th>
                  {!own && <th>Инициатор</th>}
                  <th>Поручение</th>
                  <th className="num">Сумма</th>
                  <th>Создано</th>
                  <th>Выполнено</th>
                </tr>
              </thead>
              <tbody>
                {report.data.items.map((r) => (
                  <tr key={r.number}>
                    <td>{r.number}</td>
                    {!own && <td>{r.ownerName}</td>}
                    <td>
                      {kindLabel(r.kind)}
                      <div className="muted small">{r.recipient}</div>
                    </td>
                    <td className="num nowrap">{money(r.amount)}</td>
                    <td className="nowrap">{dateTime(r.createdAt)}</td>
                    <td className="nowrap">{dateTime(r.finishedAt)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
          {report.data.completed > report.data.items.length && (
            <p className="muted small">Показаны последние {report.data.items.length}. Полный список — в выгрузке CSV.</p>
          )}
        </>
      )}
    </section>
  );
}
