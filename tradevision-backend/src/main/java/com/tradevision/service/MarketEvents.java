package com.tradevision.service;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Days with a scheduled announcement that tends to move prices sharply, for the event-day pause.
 * Only dates the publishers have announced are listed; add next year's when they come out.
 *
 * <ul>
 *   <li>US Federal Reserve rate decisions (the second day of each FOMC meeting; the October 2027
 *       meeting is a strategy meeting without one): the Fed's revised 2027 calendar of
 *       12 November 2026, federalreserve.gov/monetarypolicy/fomccalendars.htm.</li>
 *   <li>US consumer price index releases, 8:30 a.m. Eastern: bls.gov/schedule/news_release/cpi.htm.</li>
 *   <li>RBI monetary policy decisions (the third day of each MPC meeting): RBI press release of
 *       23 March 2026 with the 2026-27 schedule, rbi.org.in.</li>
 * </ul>
 *
 * Crypto events are US dates, and each falls inside the same UTC day; the RBI decision is
 * announced at 10:00 IST on an NSE trading day.
 */
public final class MarketEvents {

    public static final String STOCK = "STOCK", CRYPTO = "CRYPTO";

    public record Event(LocalDate date, String market, String name) {}

    public static final List<Event> ALL = List.of(
        new Event(LocalDate.of(2027, 1, 13), CRYPTO, "US inflation (CPI) report"),
        new Event(LocalDate.of(2027, 1, 27), CRYPTO, "US Federal Reserve rate decision"),
        new Event(LocalDate.of(2027, 2, 5), STOCK, "RBI policy decision"),
        new Event(LocalDate.of(2027, 2, 11), CRYPTO, "US inflation (CPI) report"),
        new Event(LocalDate.of(2027, 3, 10), CRYPTO, "US inflation (CPI) report"),
        new Event(LocalDate.of(2027, 3, 17), CRYPTO, "US Federal Reserve rate decision"),
        new Event(LocalDate.of(2027, 4, 13), CRYPTO, "US inflation (CPI) report"),
        new Event(LocalDate.of(2027, 4, 28), CRYPTO, "US Federal Reserve rate decision"),
        new Event(LocalDate.of(2027, 5, 12), CRYPTO, "US inflation (CPI) report"),
        new Event(LocalDate.of(2027, 6, 9), CRYPTO, "US Federal Reserve rate decision"),
        new Event(LocalDate.of(2027, 6, 10), CRYPTO, "US inflation (CPI) report"),
        new Event(LocalDate.of(2027, 7, 14), CRYPTO, "US inflation (CPI) report"),
        new Event(LocalDate.of(2027, 7, 28), CRYPTO, "US Federal Reserve rate decision"),
        new Event(LocalDate.of(2027, 8, 11), CRYPTO, "US inflation (CPI) report"),
        new Event(LocalDate.of(2027, 9, 14), CRYPTO, "US inflation (CPI) report"),
        new Event(LocalDate.of(2027, 9, 15), CRYPTO, "US Federal Reserve rate decision"),
        new Event(LocalDate.of(2027, 10, 14), CRYPTO, "US inflation (CPI) report"),
        new Event(LocalDate.of(2027, 11, 10), CRYPTO, "US inflation (CPI) report"),
        new Event(LocalDate.of(2027, 11, 17), CRYPTO, "US Federal Reserve rate decision"),
        new Event(LocalDate.of(2027, 12, 10), CRYPTO, "US inflation (CPI) report"));

    private MarketEvents() {}

    /** The event on {@code day} for {@code market}, if there is one. */
    public static Optional<Event> on(LocalDate day, String market) {
        return ALL.stream().filter(e -> e.date().equals(day) && e.market().equals(market)).findFirst();
    }

    /** The events from {@code from} on, soonest first, at most {@code limit}. */
    public static List<Event> upcoming(LocalDate from, int limit) {
        return ALL.stream().filter(e -> !e.date().isBefore(from)).limit(limit).toList();
    }
}
