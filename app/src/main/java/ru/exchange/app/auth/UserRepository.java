package ru.exchange.app.auth;

import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Пользователи и токены входа. */
@Repository
public class UserRepository {
    public record Credentials(CurrentUser user, String passwordHash) {
    }

    private final JdbcClient jdbc;

    public UserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Credentials> findByLogin(String login) {
        return jdbc.sql("select id, login, display_name, role, password_hash from app_user where login = ?")
                .param(login)
                .query((rs, n) -> new Credentials(new CurrentUser(rs.getLong("id"), rs.getString("login"),
                        rs.getString("display_name"), Role.valueOf(rs.getString("role"))),
                        rs.getString("password_hash")))
                .optional();
    }

    public void insertIfAbsent(String login, String displayName, Role role, String passwordHash) {
        jdbc.sql("""
                        insert into app_user (login, password_hash, display_name, role) values (?, ?, ?, ?)
                        on conflict (login) do update set display_name = excluded.display_name
                        """)
                .params(login, passwordHash, displayName, role.name()).update();
    }

    /** В базе хранится только хеш токена. */
    public void insertToken(String tokenHash, long userId, double ttlSeconds) {
        jdbc.sql("insert into auth_token (token_hash, user_id, expires_at) values (?, ?, now() + make_interval(secs => ?))")
                .params(tokenHash, userId, ttlSeconds).update();
    }

    public Optional<CurrentUser> findByTokenHash(String tokenHash) {
        return jdbc.sql("""
                        select u.id, u.login, u.display_name, u.role
                        from auth_token t join app_user u on u.id = t.user_id
                        where t.token_hash = ? and t.expires_at > now()
                        """)
                .param(tokenHash)
                .query((rs, n) -> new CurrentUser(rs.getLong("id"), rs.getString("login"),
                        rs.getString("display_name"), Role.valueOf(rs.getString("role"))))
                .optional();
    }

    public void deleteToken(String tokenHash) {
        jdbc.sql("delete from auth_token where token_hash = ?").param(tokenHash).update();
    }
}
