package com.tradevision.service;

import com.tradevision.dto.ApiResponse;
import com.tradevision.model.User;
import com.tradevision.repository.UserRepository;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;

/**
 * The admin who signs in with an email and password set in the environment (ADMIN_EMAIL,
 * ADMIN_PASSWORD). The password is compared in memory and never stored or logged.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminAccountService {

    static final int MIN_PASSWORD_LENGTH = 12;

    private final UserRepository userRepo;
    private final AuthService authService;

    @Value("${app.admin.email:${ADMIN_EMAIL:}}")
    private String adminEmail;
    @Value("${app.admin.password:${ADMIN_PASSWORD:}}")
    private String adminPassword;

    @PostConstruct
    void warnIfHalfConfigured() {
        boolean any = !adminEmail.isBlank() || !adminPassword.isBlank();
        if (any && !enabled()) {
            log.warn("Admin password sign-in is OFF: set both ADMIN_EMAIL and ADMIN_PASSWORD (at least {} characters).",
                MIN_PASSWORD_LENGTH);
        }
    }

    public boolean enabled() {
        return !adminEmail.isBlank() && adminPassword.length() >= MIN_PASSWORD_LENGTH;
    }

    public ApiResponse<?> login(String email, String password) {
        String configured = adminEmail.trim().toLowerCase();
        String given = email == null ? "" : email.trim().toLowerCase();
        // Both are always compared, so the reply time does not say which one was wrong.
        boolean emailOk = same(configured, given);
        boolean passwordOk = same(adminPassword, password == null ? "" : password);
        if (!enabled() || !emailOk || !passwordOk) return ApiResponse.error("Wrong email or password.");

        User user = userRepo.findByEmail(configured).orElseGet(() -> {
            User created = new User();
            created.setEmail(configured);
            created.setFirstName("Admin");
            created.setLastName("");
            return created;
        });
        user.setRole("ADMIN");
        user.setVerified(true);
        user.setBlocked(false);
        user.setLastLogin(LocalDateTime.now());
        return authService.issueSession(userRepo.save(user));
    }

    private static boolean same(String a, String b) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return MessageDigest.isEqual(sha.digest(a.getBytes(StandardCharsets.UTF_8)), sha.digest(b.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
