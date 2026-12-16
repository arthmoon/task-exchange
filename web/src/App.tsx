import { useCallback, useEffect, useState } from "react";
import { api, getToken, setToken, setUnauthorizedHandler } from "./api";
import { navigate, useRoute } from "./hooks";
import { ChannelBar, ChannelPage } from "./pages/ChannelPage";
import { Login } from "./pages/Login";
import { NewTask } from "./pages/NewTask";
import { Problems } from "./pages/Problems";
import { ReportPage } from "./pages/ReportPage";
import { SummaryPage } from "./pages/SummaryPage";
import { TaskDetail } from "./pages/TaskDetail";
import { Tasks } from "./pages/Tasks";
import type { Role, User } from "./types";
import { Loading } from "./ui";

const ROLE_LABELS: Record<Role, string> = {
  INITIATOR: "инициатор",
  OPERATOR: "оператор",
  OBSERVER: "наблюдатель, только просмотр",
};

/** Разделы по ролям: возможности инициатора и оператора не смешиваются (D07). Сервер проверяет то же самое. */
const NAV: Record<Role, { path: string; label: string }[]> = {
  INITIATOR: [
    { path: "/tasks", label: "Мои задания" },
    { path: "/report", label: "Отчёт" },
  ],
  OPERATOR: [
    { path: "/problems", label: "Проблемы заданий" },
    { path: "/channel", label: "Сбои канала" },
    { path: "/all", label: "Все задания" },
    { path: "/summary", label: "Сводка" },
  ],
  OBSERVER: [
    { path: "/summary", label: "Сводка" },
    { path: "/problems", label: "Проблемы заданий" },
    { path: "/channel", label: "Сбои канала" },
    { path: "/all", label: "Все задания" },
    { path: "/report", label: "Отчёт" },
  ],
};

export function App() {
  const [user, setUser] = useState<User | null>(null);
  const [checking, setChecking] = useState(() => getToken() !== null);
  const route = useRoute();

  const logout = useCallback(() => {
    setToken(null);
    setUser(null);
  }, []);

  useEffect(() => {
    setUnauthorizedHandler(logout);
    if (getToken()) {
      api
        .get<User>("/api/auth/me")
        .then(setUser)
        .catch(() => setToken(null))
        .finally(() => setChecking(false));
    }
  }, [logout]);

  if (checking) return <Loading />;
  if (!user) {
    return (
      <Login
        onLogin={(token, u) => {
          setToken(token);
          setUser(u);
          navigate(NAV[u.role][0].path);
        }}
      />
    );
  }

  const nav = NAV[user.role];
  const [path, search] = route.split("?");
  const staff = user.role !== "INITIATOR";
  const taskId = path.match(/^\/tasks\/([0-9a-f-]{36})$/)?.[1];

  let page;
  if (taskId) {
    page = <TaskDetail key={taskId} id={taskId} user={user} />;
  } else if (path === "/new" && user.role === "INITIATOR") {
    // ключ по адресу: переход от повтора к новому заданию открывает чистую форму с новым ключом запроса
    page = <NewTask key={search ?? "new"} retryOf={new URLSearchParams(search).get("retry")} />;
  } else if (path === "/tasks" && user.role === "INITIATOR") {
    page = <Tasks user={user} />;
  } else if (path === "/all" && staff) {
    page = <Tasks user={user} />;
  } else if (path === "/report" && user.role !== "OPERATOR") {
    page = <ReportPage user={user} />;
  } else if (path === "/problems" && staff) {
    page = <Problems user={user} />;
  } else if (path === "/channel" && staff) {
    page = <ChannelPage user={user} />;
  } else if (path === "/summary" && staff) {
    page = <SummaryPage />;
  } else {
    // неизвестный адрес или раздел другой роли — на первый раздел своей роли
    page = null;
    queueMicrotask(() => navigate(nav[0].path));
  }

  return (
    <>
      <header className="top">
        <span className="brand">Обмен с внешней системой</span>
        <nav>
          {nav.map((n) => (
            <a key={n.path} href={`#${n.path}`} className={path.startsWith(n.path) ? "active" : ""}>
              {n.label}
            </a>
          ))}
        </nav>
        <span className="user">
          {user.displayName} · <span className="muted">{ROLE_LABELS[user.role]}</span>
          <button
            className="btn btn-small"
            onClick={() => {
              void api.post("/api/auth/logout").catch(() => undefined);
              logout();
            }}
          >
            Выйти
          </button>
        </span>
      </header>
      {staff && <ChannelBar user={user} />}
      <main className="content">{page}</main>
    </>
  );
}
