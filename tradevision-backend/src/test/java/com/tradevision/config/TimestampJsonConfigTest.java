package com.tradevision.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TimestampJsonConfigTest {

    private final TimestampJsonConfig config = new TimestampJsonConfig();
    private final LocalDateTime t = LocalDateTime.of(2026, 12, 18, 10, 47, 30, 164_000_000);
    private final String expected = t.atZone(ZoneId.systemDefault()).toOffsetDateTime().toString();

    @Test
    @DisplayName("Jackson 3: a LocalDateTime is written with the server's zone offset, so browsers read the right instant")
    void jackson3_writesOffset() {
        var mapper = tools.jackson.databind.json.JsonMapper.builder().addModule(config.localDateTimeWithZoneJackson3()).build();
        String json = mapper.writeValueAsString(Map.of("calledAt", t));
        assertThat(json).isEqualTo("{\"calledAt\":\"" + expected + "\"}");
        // An instant browsers parse unambiguously: ends in Z or an explicit +hh:mm offset.
        assertThat(expected).matches(".*(Z|[+-]\\d\\d:\\d\\d)$");
    }

    @Test
    @DisplayName("Jackson 2: same format")
    void jackson2_writesOffset() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
            .registerModule(config.localDateTimeWithZoneJackson2());
        assertThat(mapper.writeValueAsString(Map.of("calledAt", t))).isEqualTo("{\"calledAt\":\"" + expected + "\"}");
    }
}
