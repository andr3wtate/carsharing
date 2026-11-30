package ru.carsharing.auth;

import java.util.Locale;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import ru.carsharing.api.ApiException;

@Service
class UserAccounts implements UserDetailsService {

    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;

    UserAccounts(JdbcClient jdbc, PasswordEncoder passwords) {
        this.jdbc = jdbc;
        this.passwords = passwords;
    }

    UserProfile register(String name, String email, String password) {
        return jdbc.sql("""
                INSERT INTO users (name, email, password_hash, created_at)
                VALUES (:name, :email, :passwordHash, CURRENT_TIMESTAMP)
                ON CONFLICT (email) DO NOTHING
                RETURNING id, name, email
                """)
                .param("name", name)
                .param("email", email)
                .param("passwordHash", passwords.encode(password))
                .query(UserProfile.class)
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "EMAIL_ALREADY_REGISTERED", "Email уже занят"));
    }

    UserProfile profile(String email) {
        return jdbc.sql("SELECT id, name, email FROM users WHERE email = :email")
                .param("email", email)
                .query(UserProfile.class)
                .optional()
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Войдите в систему"));
    }

    @Override
    public UserDetails loadUserByUsername(String email) {
        String hash = jdbc.sql("SELECT password_hash FROM users WHERE email = :email")
                .param("email", email)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new UsernameNotFoundException("User does not exist"));
        return User.withUsername(email).password(hash).roles("USER").build();
    }

    static String normalizeEmail(String email) {
        return email == null ? null : email.strip().toLowerCase(Locale.ROOT);
    }
}
