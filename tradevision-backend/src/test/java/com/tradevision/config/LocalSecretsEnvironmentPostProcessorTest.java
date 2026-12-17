package com.tradevision.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

class LocalSecretsEnvironmentPostProcessorTest {

    @TempDir Path dir;

    @Test
    void generatesDistinct256BitSecrets_andReusesThemOnTheNextStart() {
        Path file = dir.resolve("local-secrets.properties");

        var first = LocalSecretsEnvironmentPostProcessor.loadOrCreate(file);

        assertThat(first).containsOnlyKeys(LocalSecretsEnvironmentPostProcessor.KEYS.toArray(String[]::new));
        assertThat(first.values()).doesNotHaveDuplicates()
            .allSatisfy(v -> assertThat(Base64.getDecoder().decode((String) v)).hasSize(32));
        assertThat(LocalSecretsEnvironmentPostProcessor.loadOrCreate(file)).isEqualTo(first);
    }
}
