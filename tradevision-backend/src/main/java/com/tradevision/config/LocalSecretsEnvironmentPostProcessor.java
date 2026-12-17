package com.tradevision.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.Profiles;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Local profile only: creates random development secrets on first run and keeps them in an
 * untracked file, so none are committed to the repository.
 */
public class LocalSecretsEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final List<String> KEYS = List.of("local.secret.jwt", "local.secret.encryption",
        "local.secret.admin-bootstrap", "local.secret.otp-hmac");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!environment.acceptsProfiles(Profiles.of("local"))) return;
        Path file = Path.of(environment.getProperty("app.local-secrets.file", "local-secrets.properties"));
        environment.getPropertySources().addLast(new MapPropertySource("localSecrets", loadOrCreate(file)));
    }

    static Map<String, Object> loadOrCreate(Path file) {
        try {
            Properties properties = new Properties();
            if (Files.exists(file)) {
                try (InputStream in = Files.newInputStream(file)) {
                    properties.load(in);
                }
            }
            boolean changed = false;
            for (String key : KEYS) {
                if (properties.getProperty(key, "").isBlank()) {
                    byte[] bytes = new byte[32];
                    new SecureRandom().nextBytes(bytes);
                    properties.setProperty(key, Base64.getEncoder().encodeToString(bytes));
                    changed = true;
                }
            }
            if (changed) {
                if (!Files.exists(file)) {
                    Files.createFile(file);
                    if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
                    }
                }
                try (OutputStream out = Files.newOutputStream(file)) {
                    properties.store(out, "Generated local development secrets. Never commit this file.");
                }
            }
            Map<String, Object> result = new HashMap<>();
            properties.stringPropertyNames().forEach(k -> result.put(k, properties.getProperty(k)));
            return result;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read or create local secrets file " + file.toAbsolutePath(), e);
        }
    }

    /** After the config files are loaded, so the active profiles are known. */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
