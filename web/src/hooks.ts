import { useCallback, useEffect, useRef, useState } from "react";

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
  const generation = useRef(0);

  const run = useCallback(() => {
    const current = ++generation.current;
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
        if (current === generation.current) {
          setLoading(false);
        }
      });
  }, []);

  useEffect(() => {
    setLoading(true);
    setData(null);
    run();
    const timer = window.setInterval(() => {
      if (!document.hidden) {
        run();
      }
    }, intervalMs);
    return () => {
      generation.current++;
      window.clearInterval(timer);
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
