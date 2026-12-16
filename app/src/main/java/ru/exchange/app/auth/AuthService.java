package ru.exchange.app.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import ru.exchange.app.config.AppProperties;

@Service
public class AuthService {
    private final JdbcClient jdbc;
    private final PasswordEncoder encoder;
    private final AppProperties props;
    private final SecureRandom random = new SecureRandom();

    public AuthService(JdbcClient jdbc, PasswordEncoder encoder, AppProperties props) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.props = props;
    }

    public record Login(String token, CurrentUser user) {
    }

    public Optional<Login> login(String login, String password) {
        var row = jdbc.sql("select id, login, display_name, role, password_hash from app_user where login = ?")
                .param(login)
                .query((rs, n) -> new Object[] {
                        new CurrentUser(rs.getLong("id"), rs.getString("login"), rs.getString("display_name"),
                                Role.valueOf(rs.getString("role"))),
                        rs.getString("password_hash")})
                .optional();
        if (row.isEmpty() || !encoder.matches(password, (String) row.get()[1])) {
            return Optional.empty();
        }
        CurrentUser user = (CurrentUser) row.get()[0];
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        jdbc.sql("insert into auth_token (token_hash, user_id, expires_at) values (?, ?, now() + make_interval(secs => ?))")
                .params(hash(token), user.id(), (double) props.auth().tokenTtl().toSeconds())
                .update();
        return Optional.of(new Login(token, user));
    }

    public Optional<CurrentUser> byToken(String token) {
        return jdbc.sql("""
                        select u.id, u.login, u.display_name, u.role
                        from auth_token t join app_user u on u.id = t.user_id
                        where t.token_hash = ? and t.expires_at > now()
                        """)
                .param(hash(token))
                .query((rs, n) -> new CurrentUser(rs.getLong("id"), rs.getString("login"),
                        rs.getString("display_name"), Role.valueOf(rs.getString("role"))))
                .optional();
    }

    public void logout(String token) {
        jdbc.sql("delete from auth_token where token_hash = ?").param(hash(token)).update();
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
