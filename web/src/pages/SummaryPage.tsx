import { api } from "../api";
import { STATUS_LABELS } from "../format";
import { usePolling } from "../hooks";
import type { Summary } from "../types";
import { ErrorBox, Loading } from "../ui";

const ORDER = ["SENDING", "ACCEPTED", "OPERATOR_REVIEW", "CANCEL_REQUESTED", "COMPLETED", "NOT_EXECUTED", "REJECTED", "CANCELLED"];

/** Сводка состояния обмена для оператора и наблюдателя. */
export function SummaryPage() {
  const { data, error, loading } = usePolling(() => api.get<Summary>("/api/summary"), []);
  if (loading && !data) return <Loading />;
  return (
    <section>
      <h1>Сводка</h1>
      <ErrorBox message={error} />
      {data && (
        <>
          <div className="tiles">
            <a className="tile" href="#/problems">
              <span className="tile-value">{data.problems.current}</span>
              <span>текущих проблем</span>
            </a>
            <a className="tile" href="#/problems?queue=deferred">
              <span className="tile-value">{data.problems.deferred}</span>
              <span>отложенных проблем</span>
            </a>
            <a className="tile" href="#/channel">
              <span className="tile-value">{data.channel.waiting}</span>
              <span>ожидают отправки</span>
            </a>
            <div className="tile">
              <span className="tile-value">{data.retrying}</span>
              <span>из них с неудачными попытками</span>
            </div>
          </div>
          <h2>Задания по статусам</h2>
          <table className="table narrow-table">
            <tbody>
              {ORDER.map((s) => (
                <tr key={s}>
                  <td>{STATUS_LABELS[s]}</td>
                  {/* «Задерживается» — часть заданий в хранимом статусе «Отправляется» */}
                  <td className="num">{s === "SENDING" ? (data.byStatus[s] ?? 0) - data.delayed : (data.byStatus[s] ?? 0)}</td>
                </tr>
              ))}
              <tr>
                <td>Задерживается</td>
                <td className="num">{data.delayed}</td>
              </tr>
              <tr className="total">
                <td>Всего</td>
                <td className="num">{data.total}</td>
              </tr>
            </tbody>
          </table>
        </>
      )}
    </section>
  );
}
