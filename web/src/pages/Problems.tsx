import { Fragment, useState } from "react";
import { api } from "../api";
import { dateTime, problemAction } from "../format";
import { usePolling } from "../hooks";
import type { Problem, ProblemList, ProblemLogEntry, User } from "../types";
import { Dialog, Empty, ErrorBox, Loading } from "../ui";

type Queue = "CURRENT" | "DEFERRED" | "CLOSED";
type Pending = { kind: "defer" | "return" | "close"; problem: Problem } | null;

/** Очереди проблем заданий. Откладывание не меняет статус задания (D06). */
export function Problems({ user, initialQueue }: { user: User; initialQueue: Queue }) {
  const operator = user.role === "OPERATOR";
  const [queue, setQueue] = useState<Queue>(initialQueue);
  const [pending, setPending] = useState<Pending>(null);
  // журнал действий по проблеме: кто и когда её отложил, вернул, закрыл и с каким пояснением
  const [opened, setOpened] = useState<{ id: number; entries: ProblemLogEntry[] | null; error: string | null } | null>(null);
  const toggleLog = (id: number) => {
    if (opened?.id === id) {
      setOpened(null);
      return;
    }
    setOpened({ id, entries: null, error: null });
    api
      .get<ProblemLogEntry[]>(`/api/ops/problems/${id}/log`)
      .then((entries) => setOpened((o) => (o?.id === id ? { id, entries, error: null } : o)))
      .catch((e: Error) => setOpened((o) => (o?.id === id ? { id, entries: null, error: e.message } : o)));
  };
  const { data, error, loading, reload } = usePolling(
    () => api.get<ProblemList>(`/api/ops/problems?state=${queue}`),
    [queue],
  );

  const act = async (path: string, body?: unknown) => {
    await api.post(path, body);
    reload();
  };
  // в окне подтверждения названа сама проблема: оператор видит, к чему относится действие
  const subject = (p: Problem) => `«${p.kindLabel}»${p.taskNumber ? ` по заданию № ${p.taskNumber}` : ""}`;
  // вручную закрываются только проблемы, причина которых не исчезает сама
  const closable = (p: Problem) => !p.closesItself && p.kind !== "TECHNICAL_REJECTION";

  return (
    <section>
      <h1>Проблемы заданий</h1>
      <div className="tabs" role="tablist">
        <button role="tab" aria-selected={queue === "CURRENT"} onClick={() => setQueue("CURRENT")}>
          Текущие <span className="count">{data?.counts.current ?? "…"}</span>
        </button>
        <button role="tab" aria-selected={queue === "DEFERRED"} onClick={() => setQueue("DEFERRED")}>
          Отложенные <span className="count">{data?.counts.deferred ?? "…"}</span>
        </button>
        <button role="tab" aria-selected={queue === "CLOSED"} onClick={() => setQueue("CLOSED")}>
          Закрытые <span className="count">{data?.counts.closed ?? "…"}</span>
        </button>
      </div>
      <ErrorBox message={error} />
      {loading && !data && <Loading />}
      {data && data.items.length === 0 && (
        <Empty>
          {queue === "CURRENT" ? "Текущих проблем нет." : queue === "DEFERRED" ? "Отложенных проблем нет." : "Закрытых проблем пока нет."}
        </Empty>
      )}
      {data && data.items.length > 0 && (
        <table className="table">
          <thead>
            <tr>
              <th>Возникла</th>
              <th>Проблема</th>
              <th>Задание</th>
              <th>Подробности</th>
              {queue === "DEFERRED" && <th>Отложена</th>}
              {queue === "CLOSED" && <th>Закрыта</th>}
              <th />
            </tr>
          </thead>
          <tbody>
            {data.items.map((p) => (
              <Fragment key={p.id}>
              <tr>
                <td className="nowrap">{dateTime(p.openedAt)}</td>
                <td>
                  {p.kindLabel}
                  <div className="muted small">
                    {p.closesItself ? "закроется сама, когда исчезнет причина" : "закрывается действием оператора"}
                  </div>
                </td>
                <td>
                  {p.taskId ? (
                    <>
                      <a href={`#/tasks/${p.taskId}`}>№ {p.taskNumber}</a>
                      <div className="muted small">{p.taskStatusLabel}</div>
                    </>
                  ) : (
                    <span className="muted">не сопоставлено</span>
                  )}
                </td>
                <td className="small">
                  {p.details}
                  {p.inboundRaw && <pre className="raw">{p.inboundRaw}</pre>}
                </td>
                {queue === "DEFERRED" && (
                  <td className="small">
                    {dateTime(p.deferredAt)} · {p.deferredBy}
                    <div>Причина: {p.deferReason}</div>
                    {p.deferredIncidentId && (
                      <div className="muted">Вернётся сама после сбоя канала № {p.deferredIncidentId}</div>
                    )}
                  </td>
                )}
                {queue === "CLOSED" && (
                  <td className="small">
                    {dateTime(p.closedAt)} · {p.closedBy}
                    <div>{p.closeNote}</div>
                  </td>
                )}
                <td className="nowrap">
                  <div className="actions column">
                    {operator && queue === "CURRENT" && (
                      <button className="btn btn-small" onClick={() => setPending({ kind: "defer", problem: p })}>
                        Отложить
                      </button>
                    )}
                    {operator && queue === "DEFERRED" && (
                      <button className="btn btn-small" onClick={() => setPending({ kind: "return", problem: p })}>
                        Вернуть в очередь
                      </button>
                    )}
                    {operator && queue !== "CLOSED" && (
                      <>
                      {p.kind === "TECHNICAL_REJECTION" && p.taskId && (
                        <a className="small" href={`#/tasks/${p.taskId}`}>
                          Решить в задании
                        </a>
                      )}
                      {closable(p) && (
                        <button className="btn btn-small" onClick={() => setPending({ kind: "close", problem: p })}>
                          Разобрано
                        </button>
                      )}
                      </>
                    )}
                    <button className="btn btn-small" aria-expanded={opened?.id === p.id} onClick={() => toggleLog(p.id)}>
                      {opened?.id === p.id ? "Скрыть журнал" : "Журнал"}
                    </button>
                  </div>
                </td>
              </tr>
              {opened?.id === p.id && (
                <tr className="details">
                  <td colSpan={6}>
                    {opened.error && <ErrorBox message={opened.error} />}
                    {!opened.entries && !opened.error && <Loading />}
                    {opened.entries && (
                      <ol className="timeline">
                        {opened.entries.map((e, i) => (
                          <li key={i}>
                            <span className="when">{dateTime(e.at)}</span>
                            <span className="who">{e.actor}</span>
                            <span>
                              {problemAction(e.action)}
                              {e.note && `: ${e.note}`}
                            </span>
                          </li>
                        ))}
                      </ol>
                    )}
                  </td>
                </tr>
              )}
              </Fragment>
            ))}
          </tbody>
        </table>
      )}

      {data && data.items.length >= data.limit && (
        <p className="muted small">
          Показаны первые {data.limit}{queue === "CLOSED" ? " — закрытые последними" : " — возникшие раньше остальных"}. Всего в
          этом списке: {queue === "CURRENT" ? data.counts.current : queue === "DEFERRED" ? data.counts.deferred : data.counts.closed}.
        </p>
      )}

      {pending?.kind === "defer" && (
        <Dialog
          title={`Отложить проблему ${subject(pending.problem)}?`}
          confirmLabel="Отложить"
          noteLabel="Причина"
          onClose={() => setPending(null)}
          onConfirm={(note) => act(`/api/ops/problems/${pending.problem.id}/defer`, { note })}
        >
          Проблема уйдёт в «Отложенные». Статус задания не изменится, обмен по нему продолжится. Если сейчас идёт сбой
          канала, после его окончания проблема вернётся в «Текущие» сама.
        </Dialog>
      )}
      {pending?.kind === "return" && (
        <Dialog
          title={`Вернуть в текущие проблему ${subject(pending.problem)}?`}
          confirmLabel="Вернуть в очередь"
          onClose={() => setPending(null)}
          onConfirm={() => act(`/api/ops/problems/${pending.problem.id}/return`)}
        />
      )}
      {pending?.kind === "close" && (
        <Dialog
          title={`Отметить разобранной проблему ${subject(pending.problem)}?`}
          confirmLabel="Разобрано"
          noteLabel="Что выяснилось"
          onClose={() => setPending(null)}
          onConfirm={(note) => act(`/api/ops/problems/${pending.problem.id}/close`, { note })}
        >
          Проблема будет закрыта. Статус задания при этом не меняется.
        </Dialog>
      )}
    </section>
  );
}
