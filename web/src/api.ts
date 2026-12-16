import type { User } from "./types";

const TOKEN_KEY = "exchange.token";

export class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
  ) {
    super(message);
  }
}

/** Событие «данные изменены»: после любого действия все открытые выборки обновляются сразу. */
export const CHANGED_EVENT = "exchange:changed";

let onUnauthorized: () => void = () => {};

export function setUnauthorizedHandler(handler: () => void) {
  onUnauthorized = handler;
}

export function getToken(): string | null {
  return sessionStorage.getItem(TOKEN_KEY);
}

export function setToken(token: string | null) {
  if (token) {
    sessionStorage.setItem(TOKEN_KEY, token);
  } else {
    sessionStorage.removeItem(TOKEN_KEY);
  }
}

async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = { "Content-Type": "application/json" };
  const token = getToken();
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }
  let response: Response;
  try {
    response = await fetch(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  } catch {
    throw new ApiError(0, "Нет связи с сервисом. Проверьте соединение и повторите.");
  }
  if (response.status === 401 && path !== "/api/auth/login") {
    onUnauthorized();
    throw new ApiError(401, "Сеанс завершён, войдите снова.");
  }
  const text = await response.text();
  let data: unknown = null;
  try {
    data = text ? JSON.parse(text) : null;
  } catch {
    data = null;
  }
  if (!response.ok) {
    const message = (data as { message?: string } | null)?.message;
    throw new ApiError(response.status, message || `Ошибка сервиса (${response.status})`);
  }
  if (method !== "GET") {
    window.dispatchEvent(new Event(CHANGED_EVENT));
  }
  return data as T;
}

export const api = {
  get: <T>(path: string) => request<T>("GET", path),
  post: <T>(path: string, body?: unknown) => request<T>("POST", path, body),
  login: (login: string, password: string) =>
    request<{ token: string; user: User }>("POST", "/api/auth/login", { login, password }),
};

/** Скачивание файла с передачей токена: обычная ссылка заголовок не отправит. */
export async function download(path: string, filename: string) {
  const response = await fetch(path, { headers: { Authorization: `Bearer ${getToken() ?? ""}` } });
  if (response.status === 401) {
    onUnauthorized();
    throw new ApiError(401, "Сеанс завершён, войдите снова.");
  }
  if (!response.ok) {
    throw new ApiError(response.status, "Не удалось выгрузить файл");
  }
  const url = URL.createObjectURL(await response.blob());
  const link = document.createElement("a");
  link.href = url;
  link.download = filename;
  link.click();
  URL.revokeObjectURL(url);
}
