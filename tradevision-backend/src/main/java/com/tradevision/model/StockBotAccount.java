package com.tradevision.model;

import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * One user's stock bot: their Angel One sign-in (encrypted) and the bot's limits.
 * Paper mode needs no Angel One account; live mode places real NSE delivery orders.
 */
@Data @NoArgsConstructor
@Document(collection = "stock_bot_accounts")
public class StockBotAccount {
    @Id private String id;
    @Indexed(unique = true) private String userId;

    private String broker = "ANGEL_ONE";
    /** Angel One client code (login id). Not secret; shown to the user. */
    private String clientCode;
    private String encryptedApiKey;
    private String encryptedPin;
    private String encryptedTotpSecret;
    /** Last 4 characters of the API key, so the user can tell keys apart. */
    private String keyHint;
    /** Name on the Angel One account, from its profile after a successful sign-in. */
    private String accountName;

    /** False = paper trading (no real orders). */
    private boolean live = false;
    private boolean botEnabled = false;
    /** Set by the kill switch: no new buys until the user turns the bot on again. Open trades are still managed. */
    private Instant haltedAt;
    private String haltReason;

    /** Swing trades: daily candles, held for days until the stop-loss or target. On unless the user turns it off. */
    private boolean swingEnabled = true;
    private double maxPerTradeInr = 5000;
    private int maxOpenTrades = 3;
    private int minConfidence = 70;

    /**
     * Intraday trades: 5- or 15-minute candles, bought from 9:30 AM to 2:45 PM and always sold
     * from 3:15 PM, never held overnight. Paper mode only for now. Its own limits, so it never
     * uses up the swing trades' room; the daily loss limit covers both.
     */
    private boolean intradayEnabled = false;
    private String intradayInterval = INTERVAL_15M;
    private double intradayMaxPerTradeInr = 5000;
    private int intradayMaxOpenTrades = 3;
    private int intradayMinConfidence = 65;
    /**
     * How intraday buys are chosen: BREAKOUT (the default) buys today's first close above the
     * 9:15 to 9:30 AM range on strong volume, until 11:15 AM; SIGNAL buys the signal engine's
     * confident buy calls on the intraday candles, until 2:45 PM.
     */
    private String intradayEntry = ENTRY_BREAKOUT;
    /** Intraday buys only while 60% or more of the Nifty 100 trade above today's opening price. */
    private boolean intradayBreadthFilter = true;
    /** Intraday buys only of stocks trading above today's VWAP. */
    private boolean intradayVwapFilter = true;
    /** Intraday buys only of stocks whose 1-hour candles also make a buy call. */
    private boolean intradayHourTrendFilter = false;

    public static final String ENTRY_BREAKOUT = "BREAKOUT";
    public static final String ENTRY_SIGNAL = "SIGNAL";

    public boolean intradayBuysBreakouts() { return !ENTRY_SIGNAL.equals(intradayEntry); }
    /** When the last intraday Nifty 100 scan ran; at most every 15 minutes, like the swing scan. */
    private Instant lastIntradayScanAt;

    /**
     * Monthly trades: the trained model's 20 best stocks, picked again every 20 trading days. Paper
     * mode only. They have their own money and are not counted in the daily loss limit.
     */
    private boolean monthlyEnabled = false;
    private double monthlyPerStockInr = 12_500;
    /** The trading day whose close the last picks were made from; null picks on the next run. */
    private String monthlyPickedOn;
    /** Picks not bought yet, and the one day (IST) they are tried on. */
    private java.util.List<MonthlyPick> monthlyToBuy = new java.util.ArrayList<>();
    private String monthlyBuyOn;

    public static final String INTERVAL_5M = "5m";
    public static final String INTERVAL_15M = "15m";
    /** No new buys for the rest of the day once today's closed trades lose this much. */
    private double dailyLossLimitInr = 2000;

    /** What the bot may buy: STARRED (the user's starred NSE stocks) or STARRED_NIFTY100 (those plus a Nifty 100 scan). */
    private String watchList = WATCH_STARRED;
    /** When the last Nifty 100 scan ran; the scan runs at most every 15 minutes. */
    private Instant lastScanAt;

    public static final String WATCH_STARRED = "STARRED";
    public static final String WATCH_STARRED_NIFTY100 = "STARRED_NIFTY100";

    public boolean scansNifty100() { return WATCH_STARRED_NIFTY100.equals(watchList); }

    private Instant lastLoginAt;
    private String lastError;
    private Instant lastErrorAt;
    private Instant lastRunAt;
    /** Market filters, each off until the user turns it on. */
    private boolean niftyTrendFilter;    // no new buys while NIFTY is below its 50-day average
    private boolean strengthFilter;      // only stocks that beat NIFTY over 3 months
    private boolean liquidityFilter;     // only stocks trading ₹10 crore a day or more
    private boolean eventDayPause;       // no new buys on RBI policy days
    private boolean skipLosingSetups;    // no buys of a kind of call that has been losing lately
    private String lastRunNote;
    /** The last run's notes one by one, each marked BLOCK (stopped new buys), SKIP (passed over a stock) or INFO. */
    private java.util.List<RunCheck> lastRunChecks = new java.util.ArrayList<>();
    /** Every reason of one trading day's runs (IST date), each kind once with its times; see RunDayLog. */
    private String dayLogDate;
    private java.util.List<DayCheck> dayLog = new java.util.ArrayList<>();

    private Instant createdAt = Instant.now();
    private Instant updatedAt = Instant.now();

    public boolean hasCredentials() {
        return encryptedApiKey != null && encryptedPin != null && encryptedTotpSecret != null && clientCode != null;
    }

    /** A stock the model picked: its place in the ranking, 1 for the best. */
    @Data @NoArgsConstructor @lombok.AllArgsConstructor
    public static class MonthlyPick {
        private String symbol;
        private String isin;
        private int rank;
    }

    /** One line of a run: what the bot did not do, and why. */
    @Data @NoArgsConstructor @lombok.AllArgsConstructor
    public static class RunCheck {
        public static final String BLOCK = "BLOCK", SKIP = "SKIP", INFO = "INFO";
        private String level;
        private String text;
    }

    /** A reason given by one or more of a day's runs: when it was first and last said, and by how many runs. */
    @Data @NoArgsConstructor @lombok.AllArgsConstructor
    public static class DayCheck {
        private String level;
        private String text;
        private Instant firstAt;
        private Instant lastAt;
        private int runs;
    }
}
