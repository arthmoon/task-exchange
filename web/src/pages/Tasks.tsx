import { useEffect, useState } from "react";
import { api } from "../api";
import { dateTime, kindLabel, money, STATUS_FILTERS } from "../format";
import { navigate, usePolling } from "../hooks";
import type { Page, Task, User } from "../types";
import { Empty, ErrorBox, Loading, Pager, StatusBadge } from "../ui";

/** Реестр заданий: у инициатора — только свои, у оператора и наблюдателя — все. */
export function Tasks({ user }: { user: User }) {
  const own = user.role === "INITIATOR";
  const [status, setStatus] = useState("");
  const [query, setQuery] = useState("");
  const [applied, setApplied] = useState("");
  const [attention, setAttention] = useState(false);
  const [page, setPage] = useState(0);

  const params = new URLSearchParams({ page: String(page), size: "20" });
  if (status) params.set("status", status);
  if (applied) params.set("q", applied);
  if (attention) params.set("attention", "true");
  const path = `/api/tasks?${params}`;
  const { data, error, loading } = usePolling(() => api.get<Page<Task>>(path), [path]);

  // строки могли уйти из выборки, пока пользователь был на дальней странице: возвращаемся на последнюю
  useEffect(() => {
    if (data && data.items.length === 0 && data.page > 0) {
      setPage(Math.max(0, Math.ceil(data.total / data.size) - 1));
    }
  }, [data]);

  return (
    <section>
      <div className="page-head">
        <h1>{own ? "Мои задания" : "Все задания"}</h1>
        {own && (
          <button className="btn btn-primary" onClick={() => navigate("/new")}>
            Создать задание
          </button>
        )}
      </div>

      <form
        className="filters"
        onSubmit={(e) => {
          e.preventDefault();
          setApplied(query.trim());
          setPage(0);
        }}
      >
        <select
          value={status}
          aria-label="Статус"
          onChange={(e) => {
            setStatus(e.target.value);
            setPage(0);
          }}
        >
          {STATUS_FILTERS.map((s) => (
            <option key={s.value} value={s.value}>
              {s.label}
            </option>
          ))}
        </select>
        <input value={query} onChange={(e) => setQuery(e.target.value)} placeholder="Номер или получатель" aria-label="Поиск" />
        <button className="btn">Найти</button>
        {own && (
          <label className="check">
            <input
              type="checkbox"
              checked={attention}
              onChange={(e) => {
                setAttention(e.target.checked);
                setPage(0);
              }}
            />
            Только те, где нужно моё действие
          </label>
        )}
      </form>

      <ErrorBox message={error} />
      {loading && !data && <Loading />}
      {data && data.items.length === 0 && (
        <Empty>
          {status || applied || attention
            ? "По этим условиям заданий нет."
            : own
              ? "У вас пока нет заданий. Создайте первое."
              : "Заданий пока нет."}
        </Empty>
      )}
      {data && data.items.length > 0 && (
        <>
          <table className="table">
            <thead>
              <tr>
                <th>№</th>
                <th className="hide-narrow">Создано</th>
                {!own && <th>Инициатор</th>}
                <th>Поручение</th>
                <th className="num hide-narrow">Сумма</th>
                <th>Статус</th>
                <th>{own ? "Что происходит" : "Обмен"}</th>
              </tr>
            </thead>
            <tbody>
              {data.items.map((t) => (
                <tr key={t.id} className={t.actionRequired && own ? "row-attention" : ""}>
                  <td>
                    <a href={`#/tasks/${t.id}`}>{t.number}</a>
                  </td>
                  <td className="nowrap hide-narrow">{dateTime(t.createdAt)}</td>
                  {!own && <td>{t.ownerName}</td>}
                  <td>
                    {kindLabel(t.kind)}
                    <div className="muted small">{t.recipient}</div>
                  </td>
                  <td className="num nowrap hide-narrow">{money(t.amount)}</td>
                  <td>
                    <StatusBadge status={t.displayStatus} label={t.statusLabel} />
                  </td>
                  <td className="small">
                    {own ? (
                      <>
                        {t.actionRequired && <b>Нужно ваше действие. </b>}
                        {t.hint}
                      </>
                    ) : (
                      t.exchange && (
                        <>
                          попыток: {t.exchange.attempts}
                          {t.exchange.lastError && t.exchange.deliveryState !== "DONE" && (
                            <div className="muted">{t.exchange.lastError}</div>
                          )}
                        </>
                      )
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <Pager page={data.page} size={data.size} total={data.total} onPage={setPage} />
        </>
      )}
    </section>
  );
}
