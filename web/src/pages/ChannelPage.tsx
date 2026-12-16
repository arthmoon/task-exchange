import { useEffect, useState } from "react";
import { api } from "../api";
import { dateTime } from "../format";
import { usePolling } from "../hooks";
import type { Channel, Incident, User } from "../types";
import { Dialog, Empty, ErrorBox, Loading, Notice } from "../ui";

/** Постоянная строка состояния канала: видна оператору и наблюдателю на любой странице. */
export function ChannelBar({ user }: { user: User }) {
  const { data, error } = usePolling(() => api.get<Channel>("/api/ops/channel"), []);
  const [confirm, setConfirm] = useState(false);
  const blocked = data?.state === "BLOCKED";
  // канал мог восстановиться сам, пока окно было открыто: при следующем сбое оно не должно всплыть без нажатия
  useEffect(() => {
    if (!blocked) {
      setConfirm(false);
    }
  }, [blocked]);

  if (error) {
    return (
      <div className="channel channel-unknown" role="status">
        <span>● Состояние канала неизвестно: {error}</span>
      </div>
    );
  }
  if (!data) return null;
  if (data.state === "OPEN") {
    return (
      <div className="channel channel-open">
        <span>● Обмен работает</span>
        <span>ожидают отправки: {data.waiting}</span>
      </div>
    );
  }
  const i = data.incident;
  return (
    <div className="channel channel-blocked" role="status">
      <span>
        ● Сбой канала: {i?.kindLabel.toLowerCase()} с {dateTime(i?.openedAt)}
        {i?.lastError && <span className="channel-error"> — {i.lastError}</span>}
      </span>
      <span className="actions">
        ожидают отправки: {data.waiting}
        <a href="#/channel">Подробнее</a>
        {user.role === "OPERATOR" && (
          <button className="btn btn-small" onClick={() => setConfirm(true)}>
            Возобновить
          </button>
        )}
      </span>
      {confirm && <ResumeDialog onClose={() => setConfirm(false)} />}
    </div>
  );
}

function ResumeDialog({ onClose }: { onClose: () => void }) {
  return (
    <Dialog
      title="Возобновить обмен?"
      confirmLabel="Возобновить"
      onClose={onClose}
      onConfirm={async () => {
        // строка канала, эта страница и журнал обновятся сами: после действия обновляются все выборки
        await api.post("/api/ops/channel/resume");
      }}
    >
      Сначала будет сделано пробное обращение и отправлено одно задание. Если они пройдут, сбой закроется и очередь
      уйдёт сама; если нет — сбой останется открытым.
    </Dialog>
  );
}

export function ChannelPage({ user }: { user: User }) {
  const operator = user.role === "OPERATOR";
  const channel = usePolling(() => api.get<Channel>("/api/ops/channel"), []);
  const journal = usePolling(() => api.get<Incident[]>("/api/ops/channel/incidents"), []);
  const [confirm, setConfirm] = useState(false);
  const active = channel.data?.incident;

  return (
    <section>
      <h1>Сбои канала</h1>
      <ErrorBox message={channel.error ?? journal.error} />
      {channel.loading && !channel.data && <Loading />}
      {channel.data && !active && <Notice tone="ok">Обмен работает. Ожидают отправки: {channel.data.waiting}.</Notice>}
      {active && (
        <div className="card card-alert">
          <h2>
            Сбой № {active.id}: {active.kindLabel}
          </h2>
          <dl>
            <dt>Начался</dt>
            <dd>
              {dateTime(active.openedAt)} · открыл: {active.openedBy}
            </dd>
            <dt>Последняя ошибка</dt>
            <dd>{active.lastError ?? "—"}</dd>
            <dt>Ожидают отправки</dt>
            <dd>
              {channel.data?.waiting} (на момент начала — {active.waitingAtOpen})
            </dd>
            <dt>Что происходит</dt>
            <dd>
              Отправка приостановлена, новые задания принимаются и ждут.{" "}
              {active.kind === "UNAVAILABLE"
                ? "Канал проверяется автоматически и откроется сам, когда внешняя система ответит."
                : "После устранения причины нажмите «Возобновить»."}
            </dd>
          </dl>
          {operator && (
            <button className="btn btn-primary" onClick={() => setConfirm(true)}>
              Возобновить
            </button>
          )}
        </div>
      )}

      <p className="muted">
        Сопоставить сведения двух систем по незавершённым заданиям можно в разделе <a href="#/reconcile">«Сверка»</a>.
      </p>

      <h2>Журнал сбоев</h2>
      {journal.data && journal.data.length === 0 && <Empty>Сбоев канала не было.</Empty>}
      {journal.data && journal.data.length > 0 && (
        <table className="table">
          <thead>
            <tr>
              <th>№</th>
              <th>Вид</th>
              <th>Начался</th>
              <th>Закончился</th>
              <th className="num">Ждало заданий</th>
              <th>Как закрыт</th>
            </tr>
          </thead>
          <tbody>
            {journal.data.map((i) => (
              <tr key={i.id}>
                <td>{i.id}</td>
                <td>
                  {i.kindLabel}
                  <div className="muted small">{i.lastError}</div>
                </td>
                <td className="nowrap">
                  {dateTime(i.openedAt)}
                  <div className="muted small">{i.openedBy}</div>
                </td>
                <td className="nowrap">{i.closedAt ? dateTime(i.closedAt) : <b>идёт сейчас</b>}</td>
                <td className="num">{i.waitingAtClose ?? i.waitingAtOpen}</td>
                <td className="small">
                  {i.closedAt ? `${i.closedBy}: ${i.closeReason}` : "—"}
                  {i.deferredReturnedAt && (i.deferredReturned ?? 0) > 0 && (
                    <div className="muted">
                      Отложенных проблем возвращено в текущие: {i.deferredReturned} ({dateTime(i.deferredReturnedAt)})
                    </div>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {confirm && active && <ResumeDialog onClose={() => setConfirm(false)} />}
    </section>
  );
}
