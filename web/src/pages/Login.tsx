import { useState, type FormEvent } from "react";
import { api } from "../api";
import type { User } from "../types";
import { ErrorBox, Notice } from "../ui";

const DEMO = [
  { login: "initiator1", who: "Инициатор", what: "создаёт задания и видит только свои" },
  { login: "initiator2", who: "Инициатор", what: "второй, чтобы проверить разделение заданий" },
  { login: "operator1", who: "Оператор", what: "проблемы обмена, сбои канала, сверка" },
  { login: "manager1", who: "Руководитель", what: "только просмотр: сводка, отчёт, журнал" },
  { login: "ops1", who: "Эксплуатация", what: "только просмотр" },
];

export function Login({ onLogin, notice }: { onLogin: (token: string, user: User) => void; notice: string | null }) {
  const [login, setLogin] = useState("");
  const [password, setPassword] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const enter = async (l: string, p: string) => {
    setBusy(true);
    setError(null);
    try {
      const result = await api.login(l, p);
      onLogin(result.token, result.user);
    } catch (e) {
      setError((e as Error).message);
      setBusy(false);
    }
  };

  const submit = (e: FormEvent) => {
    e.preventDefault();
    void enter(login.trim(), password);
  };

  return (
    <main className="login">
      <h1>Обмен с внешней системой</h1>
      {notice && <Notice tone="warn">{notice}</Notice>}
      <form className="card" onSubmit={submit}>
        <label className="field">
          <span>Логин</span>
          <input value={login} onChange={(e) => setLogin(e.target.value)} autoFocus autoComplete="username" />
        </label>
        <label className="field">
          <span>Пароль</span>
          <input type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="current-password" />
        </label>
        <ErrorBox message={error} />
        <button className="btn btn-primary" disabled={busy || !login || !password}>
          Войти
        </button>
      </form>
      <section className="card">
        <h2>Демонстрационные пользователи</h2>
        <p className="muted small">Пароль у всех — demo. Нажмите, чтобы войти.</p>
        <ul className="demo-users">
          {DEMO.map((u) => (
            <li key={u.login}>
              <button className="btn btn-small" disabled={busy} onClick={() => void enter(u.login, "demo")}>
                {u.login}
              </button>
              <span>
                <b>{u.who}</b> — {u.what}
              </span>
            </li>
          ))}
        </ul>
      </section>
    </main>
  );
}
