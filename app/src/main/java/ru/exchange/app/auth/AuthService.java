package ru.exchange.app.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import ru.exchange.app.config.AppProperties;

@Service
public class AuthService {
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final AppProperties props;
    private final SecureRandom random = new SecureRandom();

    public AuthService(UserRepository users, PasswordEncoder encoder, AppProperties props) {
        this.users = users;
        this.encoder = encoder;
        this.props = props;
    }

    public record Login(String token, CurrentUser user) {
    }

    public Optional<Login> login(String login, String password) {
        var found = users.findByLogin(login);
        if (found.isEmpty() || !encoder.matches(password, found.get().passwordHash())) {
            return Optional.empty();
        }
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        users.insertToken(hash(token), found.get().user().id(), props.auth().tokenTtl().toSeconds());
        return Optional.of(new Login(token, found.get().user()));
    }

    public Optional<CurrentUser> byToken(String token) {
        return users.findByTokenHash(hash(token));
    }

    public void logout(String token) {
        users.deleteToken(hash(token));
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
