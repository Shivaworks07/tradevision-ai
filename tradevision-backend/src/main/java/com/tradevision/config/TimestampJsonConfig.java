package com.tradevision.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Sends every LocalDateTime in API responses with its zone offset, e.g. "2026-12-18T10:47:30.164Z".
 *
 * The models keep LocalDateTime in the server's own zone (LocalDateTime.now(); the server runs on
 * UTC), and the rest of the backend converts them with ZoneId.systemDefault(). Sent without a zone,
 * "2026-12-18T10:47:30" was read by browsers as local time: a call saved at 4:17 PM IST showed as
 * 10:47 AM and "5h ago" the moment it was saved. With the offset, every screen shows the right time.
 *
 * Both Jackson lines are covered: Boot registers JacksonModule beans with its Jackson 3 mapper and
 * Module beans with its Jackson 2 mapper (spring.jackson.use-jackson2-defaults), so whichever one
 * writes the HTTP response uses this format.
 */
@Configuration
public class TimestampJsonConfig {

    static final DateTimeFormatter FORMAT = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    /** The server-zone time with its offset: "2026-12-18T10:47:30.164Z" on a UTC server. */
    public static String format(LocalDateTime t) {
        return t.atZone(ZoneId.systemDefault()).toOffsetDateTime().format(FORMAT);
    }

    @Bean
    public tools.jackson.databind.JacksonModule localDateTimeWithZoneJackson3() {
        var m = new tools.jackson.databind.module.SimpleModule("LocalDateTimeWithZone");
        m.addSerializer(LocalDateTime.class, new tools.jackson.databind.ValueSerializer<LocalDateTime>() {
            @Override
            public void serialize(LocalDateTime value, tools.jackson.core.JsonGenerator gen,
                                  tools.jackson.databind.SerializationContext ctxt) {
                gen.writeString(format(value));
            }
        });
        return m;
    }

    @Bean
    public com.fasterxml.jackson.databind.Module localDateTimeWithZoneJackson2() {
        var m = new com.fasterxml.jackson.databind.module.SimpleModule("LocalDateTimeWithZone");
        m.addSerializer(LocalDateTime.class, new com.fasterxml.jackson.databind.JsonSerializer<LocalDateTime>() {
            @Override
            public void serialize(LocalDateTime value, com.fasterxml.jackson.core.JsonGenerator gen,
                                  com.fasterxml.jackson.databind.SerializerProvider serializers) throws java.io.IOException {
                gen.writeString(format(value));
            }
        });
        return m;
    }
}
