package com.tradevision.service;

import com.tradevision.service.NseDailyPrices.Bar;
import com.tradevision.service.NseDailyPrices.Day;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** The trained model's ranking of NSE's 300 most traded companies, from the prices the learning trial stores each evening. */
@Slf4j
@Component
@RequiredArgsConstructor
class StockModelPicks {

    /** Covers a long weekend. Older prices mean NSE's files have stopped coming, and picks from them would be out of date. */
    static final int OLDEST_DAYS = 5;

    /** @param best best first, with the names and closes of {@code day} */
    record Picks(LocalDate day, List<Bar> best) {}

    private final NsePriceStore store;
    private volatile Picks last;

    /** The ranking as of the last stored close; empty while there are too few or only old prices. Ranks once a day, on first ask. */
    synchronized Optional<Picks> latest(LocalDate today) {
        LocalDate newest = store.newest().orElse(null);
        if (newest == null || newest.isBefore(today.minusDays(OLDEST_DAYS))) return Optional.empty();
        if (last == null || !last.day().equals(newest)) {
            List<Day> days = store.upTo(newest, StockRuleRanking.DAYS);
            if (days.size() < StockRuleRanking.MIN_DAYS_LISTED) return Optional.empty();
            last = new Picks(newest, StockRuleRanking.rank(days).model());
            log.info("[StockModelPicks] ranked {} stocks as of {}", last.best().size(), newest);
        }
        return Optional.of(last);
    }

    /** Trading days since the close of {@code day}. */
    int tradingDaysSince(String day) { return store.daysAfter(day); }
}
