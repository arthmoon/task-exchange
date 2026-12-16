import { useEffect, useState } from "react";
import { api } from "../api";
import { attemptKind, dateTime, dispositionLabel, kindLabel, money, outcomeLabel, stateLabel, time, triggerLabel } from "../format";
import { navigate, usePolling } from "../hooks";
import type { Comparison, ExchangeLog, Task, TaskEvent, User } from "../types";
import { Dialog, ErrorBox, Loading, Notice, StatusBadge } from "../ui";

type Action = "cancel" | "resend" | "sendNow" | "handOver" | "escalate" | null;

const VERDICTS: Record<Comparison["verdict"], { tone: "ok" | "warn" | "info"; title: string }> = {
  MATCH: { tone: "ok", title: "Расхождения нет" },
  FIXED: { tone: "ok", title: "Расхождение устранено" },
  MISMATCH: { tone: "warn", title: "Расхождение" },
  NOT_SENT: { tone: "info", title: "Сверять нечего" },
  UNAVAILABLE: { tone: "warn", title: "Состояние получить не удалось" },
};

export function TaskDetail({ id, user }: { id: string; user: User }) {
  const operator = user.role === "OPERATOR";
  const staff = user.role !== "INITIATOR";
  const task = usePolling(() => api.get<Task>(`/api/tasks/${id}`), [id]);
  const events = usePolling(() => api.get<TaskEvent[]>(`/api/tasks/${id}/events`), [id]);
  const log = usePolling(
    () => (staff ? api.get<ExchangeLog>(`/api/tasks/${id}/exchange`) : Promise.resolve(null)),
    [id, staff],
  );
  const [action, setAction] = useState<Action>(null);
  const [comparison, setComparison] = useState<{ result: Comparison; at: string } | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  // результат сверки относится к состоянию на момент сверки: после изменения задания он убирается
  const stateKey = `${task.data?.status}/${task.data?.exchange?.externalSeq}`;
  const comparedFor = comparison ? `${comparison.result.statusLabel}` : null;
  useEffect(() => {
    if (comparison && task.data && task.data.statusLabel !== comparedFor) {
      setComparison(null);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [stateKey]);

  // после действия все выборки на странице обновляются сами
  const run = async (path: string, body?: unknown) => {
    await api.post(path, body);
  };
  const reconcile = async () => {
    setBusy(true);
    setError(null);
    try {
      const result = await api.post<Comparison>(`/api/ops/tasks/${id}/reconcile`);
      setComparison({ result, at: new Date().toISOString() });
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  if (task.loading && !task.data) return <Loading />;
  if (!task.data) {
    return (
      <section>
        <p>
          <a href={staff ? "#/all" : "#/tasks"}>← К списку заданий</a>
        </p>
        <ErrorBox message={task.error ?? "Задание не найдено"} />
      </section>
    );
  }
  const t = task.data;
  const underReview = t.status === "OPERATOR_REVIEW";
  // немедленная попытка имеет смысл только для ожидающей отправки самого задания
  const waitingToSend = t.exchange?.deliveryState === "PENDING" && t.exchange.deliveryKind === "SUBMIT";

  return (
    <section>
      <p>
        <a href={staff ? "#/all" : "#/tasks"}>← К списку заданий</a>
      </p>
      <div className="page-head">
        <h1>
          Задание № {t.number} <StatusBadge status={t.displayStatus} label={t.statusLabel} />
        </h1>
        <div className="actions">
          {t.canCancel && (
            <button className="btn" onClick={() => setAction("cancel")}>
              Отменить задание
            </button>
          )}
          {t.canRetry && (
            <button className="btn btn-primary" onClick={() => navigate(`/new?retry=${t.id}`)}>
              Повторить
            </button>
          )}
        </div>
      </div>

      <ErrorBox message={task.error ?? error} />

      {!staff && (
        <div className={`hint ${t.actionRequired ? "hint-action" : ""}`}>
          <b>{t.actionRequired ? "Требуется ваше действие." : "Что происходит."}</b> {t.hint}
        </div>
      )}
      {t.cancelNote && staff && <Notice tone="warn">{t.cancelNote}</Notice>}

      <div className="grid">
        <div className="card">
          <h2>Содержание</h2>
          <dl>
            <dt>Вид поручения</dt>
            <dd>{kindLabel(t.kind)}</dd>
            <dt>Получатель</dt>
            <dd>{t.recipient}</dd>
            <dt>Сумма</dt>
            <dd>{money(t.amount)}</dd>
            {t.comment && (
              <>
                <dt>Комментарий</dt>
                <dd>{t.comment}</dd>
              </>
            )}
            {staff && (
              <>
                <dt>Инициатор</dt>
                <dd>{t.ownerName}</dd>
              </>
            )}
            <dt>Создано</dt>
            <dd>{dateTime(t.createdAt)}</dd>
            {t.finishedAt && (
              <>
                <dt>Завершено</dt>
                <dd>{dateTime(t.finishedAt)}</dd>
              </>
            )}
            {t.reasonMessage && (
              <>
                <dt>Причина</dt>
                <dd>{t.reasonMessage}</dd>
              </>
            )}
            {t.retryOf && (
              <>
                <dt>Повтор задания</dt>
                <dd>
                  <a href={`#/tasks/${t.retryOf.id}`}>№ {t.retryOf.number}</a> ({t.retryOf.statusLabel.toLowerCase()})
                </dd>
              </>
            )}
            {t.retriedBy.length > 0 && (
              <>
                <dt>Повторено заданием</dt>
                <dd>
                  {t.retriedBy.map((r, i) => (
                    <span key={r.id}>
                      {i > 0 && ", "}
                      <a href={`#/tasks/${r.id}`}>№ {r.number}</a> ({r.statusLabel.toLowerCase()})
                    </span>
                  ))}
                </dd>
              </>
            )}
          </dl>
          {staff && <p className="muted small">Содержание задания принадлежит инициатору и здесь не редактируется.</p>}
        </div>

        {staff && t.exchange && (
          <div className="card">
            <h2>Обмен</h2>
            <dl>
              <dt>Идентификатор операции</dt>
              <dd className="mono">{t.exchange.operationId}</dd>
              <dt>Применено состояние</dt>
              <dd>{t.exchange.externalSeq > 0 ? `№ ${t.exchange.externalSeq}` : "сведений внешней системы нет"}</dd>
              <dt>Очередь отправки</dt>
              <dd>
                {t.exchange.deliveryState === "DONE"
                  ? "отправлять нечего"
                  : t.exchange.deliveryState === "HELD"
                    ? "остановлено до решения оператора"
                    : `ожидает: ${t.exchange.deliveryKind === "CANCEL" ? "запрос отмены" : "отправка"}, следующая попытка ${time(t.exchange.nextAttemptAt)}`}
              </dd>
              <dt>Неудачных попыток</dt>
              <dd>{t.exchange.attempts}</dd>
              {t.exchange.lastError && t.exchange.deliveryState !== "DONE" && (
                <>
                  <dt>Последняя ошибка</dt>
                  <dd>{t.exchange.lastError}</dd>
                </>
              )}
            </dl>
            {operator && (
              <div className="actions wrap">
                <button className="btn" onClick={reconcile} disabled={busy}>
                  {busy ? "Сверяется…" : "Сверить с внешней системой"}
                </button>
                {waitingToSend && !t.exchange.channelBlocked && (
                  <button className="btn" onClick={() => setAction("sendNow")}>
                    Отправить сейчас
                  </button>
                )}
                {underReview && (
                  <>
                    <button className="btn btn-primary" onClick={() => setAction("resend")}>
                      Отправить повторно
                    </button>
                    <button className="btn" onClick={() => setAction("handOver")}>
                      Передать инициатору
                    </button>
                    <button className="btn" onClick={() => setAction("escalate")}>
                      Это сбой канала
                    </button>
                  </>
                )}
              </div>
            )}
            {waitingToSend && t.exchange.channelBlocked && (
              <p className="muted small">Действует сбой канала: задание уйдёт само после его устранения.</p>
            )}
            {comparison && (
              <Notice tone={VERDICTS[comparison.result.verdict].tone}>
                <b>{VERDICTS[comparison.result.verdict].title}.</b> {comparison.result.message}.{" "}
                <span className="muted small">Сверено в {time(comparison.at)}.</span>
              </Notice>
            )}
          </div>
        )}
      </div>

      <div className="card">
        <h2>История</h2>
        <ErrorBox message={events.error ? `Историю обновить не удалось: ${events.error}` : null} />
        {events.data ? (
          <ol className="timeline">
            {events.data.map((e, i) => (
              <li key={i} className={e.technical ? "technical" : ""}>
                <span className="when">{dateTime(e.at)}</span>
                <span className="who">{e.actor}</span>
                <span>{e.message}</span>
              </li>
            ))}
          </ol>
        ) : (
          !events.error && <Loading />
        )}
        {staff && <p className="muted small">Серым отмечены технические записи: инициатор их не видит.</p>}
      </div>

      {staff && log.error && <ErrorBox message={`Журнал обмена загрузить не удалось: ${log.error}`} />}
      {staff && log.data && (
        <div className="grid">
          <div className="card">
            <h2>Попытки доставки</h2>
            {log.data.attempts.length === 0 ? (
              <p className="muted">Обращений к внешней системе ещё не было.</p>
            ) : (
              <table className="table compact">
                <thead>
                  <tr>
                    <th>Время</th>
                    <th>Действие</th>
                    <th>Итог</th>
                    <th>Идентификатор попытки</th>
                  </tr>
                </thead>
                <tbody>
                  {log.data.attempts.map((a) => (
                    <tr key={a.attempt_id}>
                      <td className="nowrap">{time(a.started_at)}</td>
                      <td>
                        {attemptKind(a.kind)}
                        <div className="muted small">{triggerLabel(a.trigger)}</div>
                      </td>
                      <td>
                        {outcomeLabel(a.outcome)}
                        {a.detail && <div className="muted small">{a.detail}</div>}
                      </td>
                      <td className="mono small">{a.attempt_id}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </div>
          <div className="card">
            <h2>Сообщения внешней системы</h2>
            {log.data.messages.length === 0 ? (
              <p className="muted">Сообщений по этому заданию не приходило.</p>
            ) : (
              <table className="table compact">
                <thead>
                  <tr>
                    <th>Получено</th>
                    <th>Состояние</th>
                    <th>Что сделано</th>
                  </tr>
                </thead>
                <tbody>
                  {log.data.messages.map((m) => (
                    <tr key={m.id}>
                      <td className="nowrap">{time(m.received_at)}</td>
                      <td>
                        № {m.seq} · {stateLabel(m.state)}
                      </td>
                      <td>
                        {dispositionLabel(m.disposition)}
                        {m.note && <div className="muted small">{m.note}</div>}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </div>
        </div>
      )}

      {action === "cancel" && (
        <Dialog
          title={`Отменить задание № ${t.number}?`}
          confirmLabel="Отменить задание"
          danger
          onClose={() => setAction(null)}
          onConfirm={() => run(`/api/tasks/${id}/cancel`)}
        >
          Если задание уже отправлялось, отмену должна подтвердить внешняя система. Если она успела его исполнить,
          задание останется выполненным.
        </Dialog>
      )}
      {action === "resend" && (
        <Dialog
          title="Отправить задание повторно?"
          confirmLabel="Отправить повторно"
          onClose={() => setAction(null)}
          onConfirm={() => run(`/api/ops/tasks/${id}/resend`)}
        >
          Уйдёт то же задание с тем же идентификатором операции: исполнить его дважды внешняя система не сможет.
        </Dialog>
      )}
      {action === "sendNow" && (
        <Dialog
          title="Отправить сейчас?"
          confirmLabel="Отправить сейчас"
          onClose={() => setAction(null)}
          onConfirm={() => run(`/api/ops/tasks/${id}/send-now`)}
        >
          Следующая попытка будет сделана сразу, без ожидания паузы между повторами.
        </Dialog>
      )}
      {action === "handOver" && (
        <Dialog
          title="Передать задание инициатору?"
          confirmLabel="Передать инициатору"
          noteLabel="Пояснение для инициатора: что не так с данными"
          onClose={() => setAction(null)}
          onConfirm={(note) => run(`/api/ops/tasks/${id}/hand-over`, { note })}
        >
          Задание получит статус «Отклонено», инициатор увидит ваше пояснение и сможет создать исправленное. Перед этим
          состояние операции будет проверено во внешней системе.
        </Dialog>
      )}
      {action === "escalate" && (
        <Dialog
          title="Открыть сбой канала?"
          confirmLabel="Открыть сбой канала"
          noteLabel="Что произошло"
          onClose={() => setAction(null)}
          onConfirm={(note) => run(`/api/ops/tasks/${id}/escalate`, { note })}
        >
          Отправка всех заданий будет приостановлена до возобновления. Это задание вернётся в очередь.
        </Dialog>
      )}
    </section>
  );
}
