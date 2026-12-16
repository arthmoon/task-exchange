import { useCallback, useEffect, useRef, useState } from "react";
import { CHANGED_EVENT } from "./api";

export interface Loaded<T> {
  data: T | null;
  error: string | null;
  loading: boolean;
  reload: () => void;
}

/**
 * Загружает данные и обновляет их раз в интервал, пока вкладка видима.
 * Ошибка обновления не стирает уже показанные данные.
 */
export function usePolling<T>(load: () => Promise<T>, deps: unknown[], intervalMs = 3000): Loaded<T> {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const loadRef = useRef(load);
  loadRef.current = load;
  // номер запроса: ответ учитывается, только если после него не было более свежего запроса
  const generation = useRef(0);
  const inFlight = useRef(0);

  const run = useCallback(() => {
    const current = ++generation.current;
    inFlight.current++;
    loadRef
      .current()
      .then((result) => {
        if (current === generation.current) {
          setData(result);
          setError(null);
        }
      })
      .catch((e: Error) => {
        if (current === generation.current) {
          setError(e.message);
        }
      })
      .finally(() => {
        inFlight.current--;
        if (current === generation.current) {
          setLoading(false);
        }
      });
  }, []);

  useEffect(() => {
    setLoading(true);
    setData(null);
    setError(null);
    run();
    const timer = window.setInterval(() => {
      // очередной опрос пропускается, пока не пришёл ответ на предыдущий: медленный ответ не отбрасывается
      if (!document.hidden && inFlight.current === 0) {
        run();
      }
    }, intervalMs);
    // после действия пользователя данные обновляются сразу, не дожидаясь опроса
    window.addEventListener(CHANGED_EVENT, run);
    return () => {
      generation.current++;
      window.clearInterval(timer);
      window.removeEventListener(CHANGED_EVENT, run);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, deps);

  return { data, error, loading, reload: run };
}

/** Текущий адрес после «#», например «/tasks/123». */
export function useRoute(): string {
  const read = () => window.location.hash.replace(/^#/, "") || "/";
  const [route, setRoute] = useState(read);
  useEffect(() => {
    const onChange = () => setRoute(read());
    window.addEventListener("hashchange", onChange);
    return () => window.removeEventListener("hashchange", onChange);
  }, []);
  return route;
}

export function navigate(path: string) {
  window.location.hash = path;
}
