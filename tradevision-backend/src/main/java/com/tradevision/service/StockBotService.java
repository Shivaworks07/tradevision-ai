package com.tradevision.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.tradevision.config.ShutdownState;
import com.tradevision.model.StockBotAccount;
import com.tradevision.model.StockBotAccount.RunCheck;
import com.tradevision.model.StockBotTrade;
import com.tradevision.model.User;
import com.tradevision.repository.StockBotAccountRepository;
import com.tradevision.repository.StockBotTradeRepository;
import com.tradevision.repository.UserRepository;
import com.tradevision.service.angelone.AngelOneClient;
import com.tradevision.service.angelone.AngelOneClient.Session;
import com.tradevision.service.angelone.AngelOneException;
import com.tradevision.service.StockBotOrders.Lease;
import com.tradevision.util.Totp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Comparator;
import java.util.TreeMap;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * The stock bot: every 5 minutes while NSE is open it checks each enabled user's starred stocks
 * (and, if they choose, the Nifty 100 at most every 15 minutes) with the server's signal engine on
 * daily candles, buys the strongest confident LONG calls first, and sells at the stop-loss, at the
 * first target, or when the call turns to a confident SHORT.
 *
 * Two trading styles, each with its own switch and limits: swing (the above, on daily candles,
 * held for days) and intraday (on 5- or 15-minute candles, bought until 2:45 PM and always sold
 * from 3:15 PM; paper mode only for now). One stock is held by one trade at a time, whatever its
 * style, and the daily loss limit covers both. Monthly trades (paper only) are a third, separate
 * pot with its own rules: see {@link StockBotMonthly}.
 *
 * Long-only NSE delivery (CNC). Paper mode records the trades at the quoted price and needs no
 * broker. Live mode places market orders through Angel One, then a GTT stop-loss there, so the
 * stop holds even when this server is down. The bot never sells shares the user held before it
 * bought, and pauses itself when Angel One refuses its sign-in, so repeated failures cannot get
 * the account locked.
 */
@Service
public class StockBotService {

    private static final Logger log = LoggerFactory.getLogger(StockBotService.class);
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    /** A quote older than this during market hours means no trading (holiday, halt or bad data). */
    static final long FRESH_QUOTE_SEC = 20 * 60;
    static final int MIN_CANDLES = 60;
    /** Intraday: no new buys from this time, and every open intraday trade is sold from SQUARE_OFF_AT. */
    static final LocalTime INTRADAY_LAST_BUY = LocalTime.of(14, 45);
    static final LocalTime SQUARE_OFF_AT = LocalTime.of(15, 15);
    /** The Nifty 100 scan costs 100 quote requests, so it runs at most this often (the starred list every run). */
    static final long SCAN_EVERY_SEC = 15 * 60 - 30;
    /** Quotes fetched at once for a scan, and the most a run waits for them (SB-12). */
    static final int QUOTE_THREADS = 8;
    static final Duration SCAN_BUDGET = Duration.ofSeconds(60);
    Duration scanBudget = SCAN_BUDGET;   // shortened in tests
    private volatile Instant lastRunCompletedAt;
    private final java.util.concurrent.atomic.AtomicLong runErrors = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.ExecutorService quotePool = java.util.concurrent.Executors.newFixedThreadPool(QUOTE_THREADS, r -> {
        Thread th = new Thread(r, "stockbot-quote");
        th.setDaemon(true);
        return th;
    });

    private final StockBotAccountRepository accounts;
    private final StockBotTradeRepository trades;
    private final UserRepository users;
    private final CredentialEncryptionService encryption;
    private final AngelOneClient angel;
    private final StockQuoteService quotes;
    private final ServerSignalEngine engine;
    private final ShutdownState shutdownState;
    private final StockBotSafety safety;
    private final StockBotOrders orders;
    private final DistributedLockService locks;
    /** This process's identity in the distributed lock. */
    final String instanceId = java.util.UUID.randomUUID().toString();
    private Clock clock = Clock.systemUTC();

    /** Angel One sessions last the trading day; one sign-in per user per IST date. */
    private final Map<String, CachedSession> sessions = new ConcurrentHashMap<>();
    private record CachedSession(Session session, LocalDate day) {}

    public StockBotService(StockBotAccountRepository accounts, StockBotTradeRepository trades, UserRepository users,
                           CredentialEncryptionService encryption, AngelOneClient angel, StockQuoteService quotes,
                           ServerSignalEngine engine, ShutdownState shutdownState, StockBotOrders orders,
                           DistributedLockService locks, StockBotSafety safety) {
        this.accounts = accounts;
        this.trades = trades;
        this.users = users;
        this.encryption = encryption;
        this.angel = angel;
        this.quotes = quotes;
        this.engine = engine;
        this.shutdownState = shutdownState;
        this.orders = orders;
        this.locks = locks;
        this.safety = safety;
    }

    /** The market filters' data; without it (some tests) a filter that is on stops new buys. */
    private MarketContextService market;

    @org.springframework.beans.factory.annotation.Autowired
    void setMarketContext(MarketContextService market) { this.market = market; }

    /** The measured record of past calls, for the "skip setups losing lately" switch. May be null in tests. */
    private CallCalibrationService calibration;

    @org.springframework.beans.factory.annotation.Autowired
    void setCalibration(CallCalibrationService calibration) { this.calibration = calibration; }

    /** Null in tests that don't cover monthly trades. */
    private StockBotMonthly monthly;

    @org.springframework.beans.factory.annotation.Autowired
    void setMonthly(StockBotMonthly monthly) { this.monthly = monthly; }

    void setClock(Clock clock) { this.clock = clock; orders.setClock(clock); }

    ZonedDateTime now() { return ZonedDateTime.now(clock).withZoneSameInstant(IST); }

    // ── Account ─────────────────────────────────────────────

    public record ConnectRequest(String clientCode, String apiKey, String pin, String totpSecret) {}

    public record SettingsRequest(Boolean botEnabled, Boolean live, Double maxPerTradeInr, Integer maxOpenTrades,
                                  Integer minConfidence, Double dailyLossLimitInr, String pin, String watchList, String otp,
                                  Boolean niftyTrendFilter, Boolean strengthFilter, Boolean liquidityFilter, Boolean eventDayPause,
                                  Boolean skipLosingSetups, Boolean swingEnabled, Boolean intradayEnabled,
                                  String intradayInterval, Double intradayMaxPerTradeInr, Integer intradayMaxOpenTrades,
                                  Integer intradayMinConfidence, String intradayEntry, Boolean intradayBreadthFilter,
                                  Boolean intradayVwapFilter, Boolean intradayHourTrendFilter,
                                  Boolean monthlyEnabled, Double monthlyPerStockInr) {
        public SettingsRequest(Boolean botEnabled, Boolean live, Double maxPerTradeInr, Integer maxOpenTrades,
                               Integer minConfidence, Double dailyLossLimitInr, String pin, String watchList, String otp,
                               Boolean niftyTrendFilter, Boolean strengthFilter, Boolean liquidityFilter, Boolean eventDayPause,
                               Boolean skipLosingSetups, Boolean swingEnabled, Boolean intradayEnabled,
                               String intradayInterval, Double intradayMaxPerTradeInr, Integer intradayMaxOpenTrades,
                               Integer intradayMinConfidence, String intradayEntry, Boolean intradayBreadthFilter,
                               Boolean intradayVwapFilter, Boolean intradayHourTrendFilter) {
            this(botEnabled, live, maxPerTradeInr, maxOpenTrades, minConfidence, dailyLossLimitInr, pin, watchList, otp,
                niftyTrendFilter, strengthFilter, liquidityFilter, eventDayPause, skipLosingSetups, swingEnabled, intradayEnabled,
                intradayInterval, intradayMaxPerTradeInr, intradayMaxOpenTrades, intradayMinConfidence, intradayEntry,
                intradayBreadthFilter, intradayVwapFilter, intradayHourTrendFilter, null, null);
        }
        public SettingsRequest(Boolean botEnabled, Boolean live, Double maxPerTradeInr, Integer maxOpenTrades,
                               Integer minConfidence, Double dailyLossLimitInr, String pin, String watchList, String otp,
                               Boolean niftyTrendFilter, Boolean strengthFilter, Boolean liquidityFilter, Boolean eventDayPause,
                               Boolean skipLosingSetups, Boolean swingEnabled, Boolean intradayEnabled,
                               String intradayInterval, Double intradayMaxPerTradeInr, Integer intradayMaxOpenTrades,
                               Integer intradayMinConfidence) {
            this(botEnabled, live, maxPerTradeInr, maxOpenTrades, minConfidence, dailyLossLimitInr, pin, watchList, otp,
                niftyTrendFilter, strengthFilter, liquidityFilter, eventDayPause, skipLosingSetups, swingEnabled, intradayEnabled,
                intradayInterval, intradayMaxPerTradeInr, intradayMaxOpenTrades, intradayMinConfidence, null, null, null, null);
        }
        public SettingsRequest(Boolean botEnabled, Boolean live, Double maxPerTradeInr, Integer maxOpenTrades,
                               Integer minConfidence, Double dailyLossLimitInr, String pin, String watchList, String otp) {
            this(botEnabled, live, maxPerTradeInr, maxOpenTrades, minConfidence, dailyLossLimitInr, pin, watchList, otp,
                null, null, null, null, null);
        }
        public SettingsRequest(Boolean botEnabled, Boolean live, Double maxPerTradeInr, Integer maxOpenTrades,
                               Integer minConfidence, Double dailyLossLimitInr, String pin, String watchList, String otp,
                               Boolean niftyTrendFilter, Boolean strengthFilter, Boolean liquidityFilter, Boolean eventDayPause,
                               Boolean skipLosingSetups) {
            this(botEnabled, live, maxPerTradeInr, maxOpenTrades, minConfidence, dailyLossLimitInr, pin, watchList, otp,
                niftyTrendFilter, strengthFilter, liquidityFilter, eventDayPause, skipLosingSetups, null, null, null, null, null, null);
        }
    }

    /** The most open trades a style may hold at once. */
    static final int MAX_OPEN_TRADES = 15;

    public StockBotAccount account(String userId) {
        return accounts.findByUserId(userId).orElseGet(() -> {
            StockBotAccount a = new StockBotAccount();
            a.setUserId(userId);
            return a;
        });
    }

    /** Trades the totals are worked out from, and how many ended ones the screen lists. */
    static final int TRADES_COUNTED = 2000, ENDED_SHOWN = 100;

    /** What the screen shows: everything except the secrets. */
    public Map<String, Object> view(String userId) {
        StockBotAccount a = account(userId);
        List<StockBotTrade> all = trades.findByUserIdOrderByOpenedAtDesc(userId, PageRequest.of(0, TRADES_COUNTED));
        // Every open trade, however old: a monthly one can be held long after 100 newer ones came and went.
        java.util.concurrent.atomic.AtomicInteger ended = new java.util.concurrent.atomic.AtomicInteger();
        List<StockBotTrade> recent = all.stream()
            .filter(t -> StockBotTrade.ACTIVE.contains(t.getStatus()) || ended.incrementAndGet() <= ENDED_SHOWN).toList();
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("broker", a.getBroker());
        v.put("connected", a.hasCredentials());
        v.put("clientCode", a.getClientCode());
        v.put("keyHint", a.getKeyHint());
        v.put("accountName", a.getAccountName());
        v.put("live", a.isLive());
        v.put("botEnabled", a.isBotEnabled());
        v.put("maxPerTradeInr", a.getMaxPerTradeInr());
        v.put("maxOpenTrades", a.getMaxOpenTrades());
        v.put("minConfidence", a.getMinConfidence());
        v.put("dailyLossLimitInr", a.getDailyLossLimitInr());
        v.put("swingEnabled", a.isSwingEnabled());
        v.put("intradayEnabled", a.isIntradayEnabled());
        v.put("intradayInterval", intervalOf(a));
        v.put("intradayMaxPerTradeInr", a.getIntradayMaxPerTradeInr());
        v.put("intradayMaxOpenTrades", a.getIntradayMaxOpenTrades());
        v.put("intradayMinConfidence", a.getIntradayMinConfidence());
        v.put("intradayEntry", a.intradayBuysBreakouts() ? StockBotAccount.ENTRY_BREAKOUT : StockBotAccount.ENTRY_SIGNAL);
        v.put("intradayBreadthFilter", a.isIntradayBreadthFilter());
        v.put("intradayVwapFilter", a.isIntradayVwapFilter());
        v.put("intradayHourTrendFilter", a.isIntradayHourTrendFilter());
        v.put("breakoutLastBuy", IntradaySetups.BREAKOUT_LAST_BUY.toString());
        v.put("intradayLastBuy", INTRADAY_LAST_BUY.toString());
        v.put("squareOffAt", SQUARE_OFF_AT.toString());
        v.put("maxOpenTradesLimit", MAX_OPEN_TRADES);
        v.put("monthlyEnabled", a.isMonthlyEnabled());
        v.put("monthlyPerStockInr", a.getMonthlyPerStockInr());
        v.put("monthlyStocks", StockBotMonthly.STOCKS);
        v.put("monthlyPickedOn", a.getMonthlyPickedOn());
        v.put("monthlyNextPickIn", monthly == null ? 0 : monthly.nextPickIn(a));
        v.put("monthlyToBuy", a.getMonthlyToBuy().stream().map(StockBotAccount.MonthlyPick::getSymbol).toList());
        v.put("niftyTrendFilter", a.isNiftyTrendFilter());
        v.put("strengthFilter", a.isStrengthFilter());
        v.put("liquidityFilter", a.isLiquidityFilter());
        v.put("eventDayPause", a.isEventDayPause());
        v.put("skipLosingSetups", a.isSkipLosingSetups());
        v.put("watchList", a.scansNifty100() ? StockBotAccount.WATCH_STARRED_NIFTY100 : StockBotAccount.WATCH_STARRED);
        v.put("scanSize", NseUniverse.NIFTY_100.size());
        v.put("lastScanAt", a.getLastScanAt());
        v.put("lastLoginAt", a.getLastLoginAt());
        v.put("lastError", a.getLastError());
        v.put("lastErrorAt", a.getLastErrorAt());
        v.put("lastRunAt", a.getLastRunAt());
        v.put("lastRunNote", a.getLastRunNote());
        v.put("lastRunChecks", a.getLastRunChecks());
        v.put("dayLogDate", a.getDayLogDate());
        v.put("dayLog", a.getDayLog());
        v.put("haltedAt", a.getHaltedAt());
        v.put("haltReason", a.getHaltReason());
        v.put("marketOpen", inSession(now()));
        v.put("trades", recent);
        Map<String, Double> tradeCharges = new LinkedHashMap<>();
        for (StockBotTrade t : recent) if (StockBotTrade.CLOSED.equals(t.getStatus()) && t.getId() != null) tradeCharges.put(t.getId(), round2(charges(t)));
        v.put("tradeCharges", tradeCharges);
        v.put("summary", summary(all));
        Map<String, Object> byStyle = new LinkedHashMap<>();
        byStyle.put(StockBotTrade.SWING, summary(all.stream().filter(StockBotTrade::isSwing).toList()));
        byStyle.put(StockBotTrade.INTRADAY, summary(all.stream().filter(StockBotTrade::isIntraday).toList()));
        byStyle.put(StockBotTrade.MONTHLY, summary(all.stream().filter(StockBotTrade::isMonthly).toList()));
        v.put("summaryByStyle", byStyle);
        return v;
    }

    static Map<String, Object> summary(List<StockBotTrade> recent) {
        int open = 0, closed = 0, wins = 0, netWins = 0;
        double pnl = 0, charges = 0;
        for (StockBotTrade t : recent) {
            if (StockBotTrade.ACTIVE.contains(t.getStatus())) open++;
            if (StockBotTrade.CLOSED.equals(t.getStatus())) {
                closed++;
                pnl += t.getPnl();
                double c = charges(t);
                charges += c;
                if (t.getPnl() > 0) wins++;
                if (t.getPnl() - c > 0) netWins++;
            }
        }
        Map<String, Object> s = new HashMap<>();
        s.put("open", open);
        s.put("closed", closed);
        s.put("wins", wins);
        s.put("pnl", round2(pnl));
        // Estimated Angel One charges on the closed trades, and the result after them.
        s.put("charges", round2(charges));
        s.put("netPnl", round2(pnl - charges));
        s.put("netWins", netWins);
        s.put("winRate", closed == 0 ? null : Math.round(wins * 100.0 / closed));
        return s;
    }

    /** Saves the Angel One sign-in after Angel One accepts it. Nothing is saved on a refusal. */
    public StockBotAccount connect(String userId, ConnectRequest req) {
        String clientCode = trim(req.clientCode()).toUpperCase();
        String apiKey = trim(req.apiKey());
        String pin = trim(req.pin());
        String secret = trim(req.totpSecret()).replace(" ", "").toUpperCase();
        if (!clientCode.matches("^[A-Z0-9]{3,20}$")) throw new IllegalArgumentException("Enter your Angel One client code.");
        if (!apiKey.matches("^[A-Za-z0-9_-]{4,64}$")) throw new IllegalArgumentException("Enter the SmartAPI key from your Angel One app.");
        if (!pin.matches("^\\d{4,6}$")) throw new IllegalArgumentException("Enter your Angel One PIN (4 to 6 digits).");
        if (!Totp.isValidSecret(secret)) {
            throw new IllegalArgumentException("Enter the authenticator secret (the text under the QR code when you enable TOTP).");
        }
        safety.checkConnectRate(userId);

        Session session;
        String name;
        try {
            session = angel.login(apiKey, clientCode, pin, Totp.at(secret, clock.instant().getEpochSecond()));
            JsonNode profile = angel.profile(session);
            name = profile.path("name").asText("");
        } catch (AngelOneException e) {
            if (AngelOneClient.UNREACHABLE.equals(e.getMessage())) {
                // A network failure is not a refusal: say so, so the user doesn't re-type correct details.
                throw new IllegalStateException(AngelOneClient.UNREACHABLE + ". Try again in a minute.");
            }
            throw new IllegalArgumentException("Angel One refused the sign-in: " + e.getMessage());
        }

        StockBotAccount a = account(userId);
        a.setClientCode(clientCode);
        a.setEncryptedApiKey(encryption.encrypt(apiKey, ctx("apikey", userId)));
        a.setEncryptedPin(encryption.encrypt(pin, ctx("pin", userId)));
        a.setEncryptedTotpSecret(encryption.encrypt(secret, ctx("totp", userId)));
        a.setKeyHint(apiKey.length() > 4 ? apiKey.substring(apiKey.length() - 4) : apiKey);
        a.setAccountName(name.isBlank() ? null : name);
        a.setLastLoginAt(clock.instant());
        a.setLastError(null);
        a.setLastErrorAt(null);
        a.setUpdatedAt(clock.instant());
        sessions.put(userId, new CachedSession(session, now().toLocalDate()));
        return accounts.save(a);
    }

    /** Signs in (or reuses today's session) and reads funds and holdings. */
    public Map<String, Object> test(String userId) {
        StockBotAccount a = account(userId);
        if (!a.hasCredentials()) throw new IllegalArgumentException("Connect your Angel One account first.");
        safety.checkSignInCheckRate(userId);
        Map<String, Object> r = new LinkedHashMap<>();
        withSession(a, s -> {
            JsonNode funds = angel.funds(s);
            r.put("accountName", a.getAccountName());
            r.put("availableCash", funds.path("availablecash").asDouble(0));
            r.put("holdings", angel.holdingList(s).size());
            return null;
        });
        accounts.save(a);
        return r;
    }

    public StockBotAccount updateSettings(String userId, SettingsRequest req) {
        StockBotAccount a = account(userId);
        if (req.maxPerTradeInr() != null) a.setMaxPerTradeInr(range(req.maxPerTradeInr(), 500, 200_000, "Amount per trade"));
        if (req.maxOpenTrades() != null) a.setMaxOpenTrades((int) range(req.maxOpenTrades(), 1, MAX_OPEN_TRADES, "Open trades"));
        if (req.minConfidence() != null) a.setMinConfidence((int) range(req.minConfidence(), 55, 95, "Minimum confidence"));
        if (req.dailyLossLimitInr() != null) a.setDailyLossLimitInr(range(req.dailyLossLimitInr(), 100, 100_000, "Daily loss limit"));
        if (req.niftyTrendFilter() != null) a.setNiftyTrendFilter(req.niftyTrendFilter());
        if (req.strengthFilter() != null) a.setStrengthFilter(req.strengthFilter());
        if (req.liquidityFilter() != null) a.setLiquidityFilter(req.liquidityFilter());
        if (req.eventDayPause() != null) a.setEventDayPause(req.eventDayPause());
        if (req.skipLosingSetups() != null) a.setSkipLosingSetups(req.skipLosingSetups());
        if (req.swingEnabled() != null) a.setSwingEnabled(req.swingEnabled());
        if (req.intradayEnabled() != null) a.setIntradayEnabled(req.intradayEnabled());
        if (req.intradayInterval() != null) {
            if (!StockBotAccount.INTERVAL_5M.equals(req.intradayInterval()) && !StockBotAccount.INTERVAL_15M.equals(req.intradayInterval())) {
                throw new IllegalArgumentException("Intraday candles are 5 or 15 minutes.");
            }
            a.setIntradayInterval(req.intradayInterval());
        }
        if (req.intradayMaxPerTradeInr() != null) a.setIntradayMaxPerTradeInr(range(req.intradayMaxPerTradeInr(), 500, 200_000, "Intraday amount per trade"));
        if (req.intradayMaxOpenTrades() != null) a.setIntradayMaxOpenTrades((int) range(req.intradayMaxOpenTrades(), 1, MAX_OPEN_TRADES, "Intraday open trades"));
        if (req.intradayMinConfidence() != null) a.setIntradayMinConfidence((int) range(req.intradayMinConfidence(), 55, 95, "Intraday minimum confidence"));
        if (req.intradayEntry() != null) {
            String e = req.intradayEntry().trim().toUpperCase(java.util.Locale.ROOT);
            if (!StockBotAccount.ENTRY_BREAKOUT.equals(e) && !StockBotAccount.ENTRY_SIGNAL.equals(e)) {
                throw new IllegalArgumentException("Intraday buys are BREAKOUT or SIGNAL.");
            }
            a.setIntradayEntry(e);
        }
        if (req.intradayBreadthFilter() != null) a.setIntradayBreadthFilter(req.intradayBreadthFilter());
        if (req.intradayVwapFilter() != null) a.setIntradayVwapFilter(req.intradayVwapFilter());
        if (req.intradayHourTrendFilter() != null) a.setIntradayHourTrendFilter(req.intradayHourTrendFilter());
        if (req.monthlyPerStockInr() != null) a.setMonthlyPerStockInr(range(req.monthlyPerStockInr(), 1_000, 200_000, "Monthly amount per stock"));
        if (req.monthlyEnabled() != null) {
            if (req.monthlyEnabled() && !a.isMonthlyEnabled()) a.setMonthlyPickedOn(null);   // pick on the next run
            a.setMonthlyEnabled(req.monthlyEnabled());
        }
        if (req.watchList() != null) {
            if (!StockBotAccount.WATCH_STARRED.equals(req.watchList())
                    && !StockBotAccount.WATCH_STARRED_NIFTY100.equals(req.watchList())) {
                throw new IllegalArgumentException("Choose starred stocks, or starred stocks plus the Nifty 100.");
            }
            if (!req.watchList().equals(a.getWatchList())) a.setLastScanAt(null);   // scan on the next run
            a.setWatchList(req.watchList());
        }

        if (Boolean.TRUE.equals(req.live()) && !a.isLive()) {
            if (!a.hasCredentials()) throw new IllegalArgumentException("Connect your Angel One account before turning on live trading.");
            safety.checkSignInCheckRate(userId);
            String stored = encryption.decrypt(a.getEncryptedPin(), ctx("pin", userId));
            if (req.pin() == null || !MessageDigest.isEqual(stored.getBytes(StandardCharsets.UTF_8),
                    req.pin().trim().getBytes(StandardCharsets.UTF_8))) {
                throw new IllegalArgumentException("Enter your Angel One PIN to turn on live trading.");
            }
            // A signed-in browser session alone is not enough to start spending real money:
            // the emailed code proves the account owner is here now.
            safety.verifyLiveOtp(userId, req.otp());
            sessions.remove(userId);
            withSession(a, s -> angel.funds(s)); // proves the sign-in works right now
            a.setLive(true);
        } else if (Boolean.FALSE.equals(req.live())) {
            a.setLive(false);
        }
        if (req.botEnabled() != null) {
            a.setBotEnabled(req.botEnabled());
            if (req.botEnabled()) { a.setHaltedAt(null); a.setHaltReason(null); }   // turning it on again lifts a kill-switch halt
        }
        a.setUpdatedAt(clock.instant());
        return accounts.save(a);
    }

    /** Removes the saved sign-in. Refused while live trades are open: their stop-losses need it. */
    public void disconnect(String userId) {
        if (trades.existsByUserIdAndLiveTrueAndStatusIn(userId, StockBotTrade.ACTIVE)) {
            throw new IllegalStateException("Close the bot's open live trades first. Their stop-losses stay at Angel One either way.");
        }
        StockBotAccount a = account(userId);
        a.setClientCode(null);
        a.setEncryptedApiKey(null);
        a.setEncryptedPin(null);
        a.setEncryptedTotpSecret(null);
        a.setKeyHint(null);
        a.setAccountName(null);
        a.setLive(false);
        a.setBotEnabled(false);
        a.setUpdatedAt(clock.instant());
        sessions.remove(userId);
        if (a.getId() != null) accounts.save(a);
    }

    /**
     * Sells one open trade now: at market through Angel One (live) or at the latest price (paper).
     * Takes the same lock as the scheduled run and the same atomic OPEN→CLOSING claim, so a
     * "Sell now" and a scheduled exit can never both sell. A live trade comes back CLOSING until
     * Angel One confirms the sell.
     */
    public StockBotTrade closeManually(String userId, String tradeId) {
        StockBotTrade found = trades.findById(tradeId)
            .filter(x -> userId.equals(x.getUserId()))
            .orElseThrow(() -> new IllegalArgumentException("No such open trade."));
        if (StockBotTrade.CLOSING.equals(found.getStatus()) || StockBotTrade.PENDING.equals(found.getStatus())) {
            throw new IllegalStateException("Angel One is still working on an order for this trade. Check again in a minute.");
        }
        if (!StockBotTrade.OPEN.equals(found.getStatus())) throw new IllegalArgumentException("No such open trade.");
        if (found.isLive() && !inSession(now())) throw new IllegalStateException("NSE is closed. A live trade can be sold while the market is open.");

        String key = lockKey(userId);
        DistributedLockService.LockLease lease = locks.tryAcquireWithDiagnosis(key, instanceId, LOCK_LEASE);
        if (!lease.acquired()) {
            throw new IllegalStateException(lease.result() == DistributedLockService.AcquireResult.INFRASTRUCTURE_FAILURE
                ? "Could not sell right now (database unavailable). Try again shortly."
                : "The bot is checking your trades right now. Try again in a minute.");
        }
        Lease hold = hold(key, lease);
        try {
            if (!trades.transition(tradeId, StockBotTrade.OPEN, StockBotTrade.CLOSING)) {
                throw new IllegalStateException("This trade is already being sold.");
            }
            StockBotTrade t = trades.findById(tradeId).orElseThrow();
            if (t.isLive()) {
                StockBotAccount a = account(userId);
                if (!a.hasCredentials()) { reopenClaim(t, "Connect Angel One again to sell this trade.", hold); throw new IllegalStateException(t.getNote()); }
                try {
                    withSession(a, sess -> {
                        // A retry after a session refresh claims again if the first try put the trade back to OPEN.
                        if (StockBotTrade.OPEN.equals(t.getStatus())
                                && !trades.transition(t.getId(), StockBotTrade.OPEN, StockBotTrade.CLOSING)) {
                            throw new IllegalStateException("This trade is already being sold.");
                        }
                        if (StockBotTrade.OPEN.equals(t.getStatus())) t.setRev(t.getRev() + 1);
                        if (StockBotTrade.OPEN.equals(t.getStatus()) || StockBotTrade.CLOSING.equals(t.getStatus())) {
                            orders.exit(sess, t, "MANUAL", hold);
                        }
                        return null;
                    });
                } catch (AngelOneException e) {
                    if (StockBotTrade.CLOSING.equals(t.getStatus()) && t.getSellRequestedAt() == null) {
                        reopenClaim(t, "The sell was not sent: " + e.getMessage(), hold);
                    }
                    throw new IllegalStateException("Angel One: " + e.getMessage());
                } catch (StockBotOrders.LostLeaseException e) {
                    throw new IllegalStateException("The sale was interrupted; the bot follows it up on its next run. Check again in a few minutes.");
                }
                return t;
            }
            double price = quotes.quote(t.getSymbol()).map(StockQuoteService.Quote::price).orElse(0.0);
            if (price <= 0) {
                reopenClaim(t, null, hold);
                throw new IllegalStateException("No price for " + t.getSymbol() + " right now. Try again shortly.");
            }
            closePaper(t, "MANUAL", price, null, now());
            return t;
        } finally {
            try { locks.release(key, instanceId, lease.generation()); } catch (Exception e) { log.info("[StockBot] lock release failed (it expires): {}", e.getMessage()); }
        }
    }

    /** Gives a claimed trade back (CLOSING → OPEN) when the exit never sent a sell. */
    private void reopenClaim(StockBotTrade t, String note, Lease hold) {
        t.setStatus(StockBotTrade.OPEN);
        orders.note(t, note != null ? note : t.getNote(), hold);
    }

    /**
     * The kill switch: no new buys until the user turns the bot on again. Trades already open
     * stay managed, so their stop-losses, targets and in-flight orders are still followed up.
     */
    public void halt(String userId, String reason) {
        accounts.findByUserId(userId).ifPresent(a -> {
            a.setBotEnabled(false);
            a.setHaltedAt(clock.instant());
            a.setHaltReason(reason == null || reason.isBlank() ? "Kill switch" : reason);
            a.setUpdatedAt(clock.instant());
            accounts.save(a);
        });
    }

    /** The user has checked a trade flagged for review in the Angel One app; the bot may act on it again. */
    /** Sends the one-time code needed to switch to live trading. */
    public void requestLiveOtp(String userId) {
        StockBotAccount a = account(userId);
        if (!a.hasCredentials()) throw new IllegalArgumentException("Connect your Angel One account before turning on live trading.");
        if (a.isLive()) throw new IllegalArgumentException("Live trading is already on.");
        safety.sendLiveOtp(userId);
    }

    public StockBotTrade markChecked(String userId, String tradeId) {
        // Under the run lock: a run saving the same trade at the same moment must not undo this, or be undone by it.
        String key = lockKey(userId);
        DistributedLockService.LockLease lease = locks.tryAcquireWithDiagnosis(key, instanceId, LOCK_LEASE);
        if (!lease.acquired()) throw new IllegalStateException("The bot is checking your trades right now. Try again in a minute.");
        try {
            StockBotTrade t = trades.findById(tradeId).filter(x -> userId.equals(x.getUserId()))
                .orElseThrow(() -> new IllegalArgumentException("No such trade."));
            t.setNeedsReview(false);
            t.setExitAttempts(0);
            t.setMismatchSince(null);
            t.setStopAlertOn(null);
            orders.note(t, "Checked by you; the bot follows it up again.", hold(key, lease));
            return t;
        } finally {
            locks.release(key, instanceId, lease.generation());
        }
    }

    // ── The bot ─────────────────────────────────────────────

    /** The distributed lock for one user's stock bot: one runner at a time, across instances. */
    static String lockKey(String userId) { return "stockbot:" + userId; }
    static final Duration LOCK_LEASE = Duration.ofMinutes(5);

    /**
     * This caller's hold on the lock, renewed by its generation: two callers in one process share
     * an instanceId, so only the generation tells an expired hold from the one that replaced it.
     */
    private Lease hold(String key, DistributedLockService.LockLease lease) {
        return new Lease(() -> locks.renew(key, instanceId, lease.generation(), LOCK_LEASE), lease.generation());
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 120_000, scheduler = "maintenanceScheduler")
    public void runScheduled() {
        if (shutdownState.isShuttingDown()) return;
        ZonedDateTime now = now();
        if (!inSession(now)) return;
        // Bots that are on, and any user with a trade still in flight: turning the bot off (or the
        // kill switch) stops new buys, never the follow-up of orders already sent.
        Map<String, StockBotAccount> due = new LinkedHashMap<>();
        accounts.findByBotEnabledTrue().forEach(a -> due.put(a.getUserId(), a));
        trades.findByStatusIn(StockBotTrade.ACTIVE).stream().map(StockBotTrade::getUserId).distinct()
            .filter(uid -> !due.containsKey(uid))
            .forEach(uid -> accounts.findByUserId(uid).ifPresent(a -> due.put(uid, a)));
        // One quote per stock per run, however many users' bots look at it.
        Map<String, Optional<StockQuoteService.Quote>> shared = new HashMap<>();
        for (StockBotAccount a : due.values()) {
            if (shutdownState.isShuttingDown()) return;
            runLocked(a, now, shared);
        }
        lastRunCompletedAt = clock.instant();
    }

    /** When the scheduled run last finished (null before the first one); for StockBotMetrics. */
    public Instant lastRunCompletedAt() { return lastRunCompletedAt; }

    /** User runs that ended in an error since start; for StockBotMetrics. */
    public long runErrors() { return runErrors.get(); }

    /** Whether NSE's regular session is open now. */
    public boolean marketOpen() { return inSession(now()); }

    /** Runs one user's bot under the distributed lock; skips it when another runner holds the lock. */
    void runLocked(StockBotAccount due, ZonedDateTime now, Map<String, Optional<StockQuoteService.Quote>> shared) {
        String key = lockKey(due.getUserId());
        DistributedLockService.LockLease lease = locks.tryAcquireWithDiagnosis(key, instanceId, LOCK_LEASE);
        if (!lease.acquired()) {
            if (lease.result() == DistributedLockService.AcquireResult.INFRASTRUCTURE_FAILURE) {
                log.warn("[StockBot] skipped user {}: could not take the run lock (database unavailable?)", due.getUserId());
            }
            return;
        }
        StockBotAccount a = due;
        try {
            // Read again: other users' bots ran since the list was made, and settings may have changed.
            a = accounts.findByUserId(due.getUserId()).orElse(due);
            runFor(a, now, shared, hold(key, lease));
        } catch (Exception e) {
            runErrors.incrementAndGet();
            log.warn("[StockBot] run failed for user {}: {}", a.getUserId(), e.getMessage());
            try {
                a.setLastError(e.getMessage());
                a.setLastErrorAt(clock.instant());
                accounts.saveRun(a);
            } catch (Exception ignored) { /* the database may be the problem */ }
        } finally {
            try { locks.release(key, instanceId, lease.generation()); } catch (Exception e) { log.info("[StockBot] lock release failed (it expires): {}", e.getMessage()); }
        }
    }

    void runFor(StockBotAccount a, ZonedDateTime now) {
        runFor(a, now, new HashMap<>(), new Lease(() -> true, 0));
    }

    /**
     * A run's notes. The joined line is what lastRunNote has always held; {@code checks} keeps each
     * note with its level for the screen. A detail goes to the checks only, to keep the line short.
     */
    static final class RunNotes extends ArrayList<String> {
        final List<RunCheck> checks = new ArrayList<>();
        @Override public boolean add(String text) { checks.add(new RunCheck(RunCheck.INFO, text)); return super.add(text); }
        void block(String text) { checks.add(new RunCheck(RunCheck.BLOCK, text)); super.add(text); }
        void skip(String text)  { checks.add(new RunCheck(RunCheck.SKIP, text)); super.add(text); }
        void detail(String level, String text) { checks.add(new RunCheck(level, text)); }
    }

    /** Why the stocks the bot looked at were passed over, summed up for the screen. */
    static final class SkipTally {
        int noPrice, noBuyCall, badLevels, noBreakout, lowVolume, wideRange, tradedToday;
        final Map<String, Double> belowVwap = new TreeMap<>();
        final Map<String, Double> hourNotUp = new TreeMap<>();
        final Map<String, Double> underConfidence = new HashMap<>();
        final Map<String, Double> tooPricey = new TreeMap<>();
        final Map<String, Double> thin = new TreeMap<>();
        final Map<String, Double> weakerThanNifty = new TreeMap<>();
        final Map<String, Double> losingLately = new TreeMap<>();
        String losingGroup;

        void report(RunNotes notes, StockBotAccount a) {
            report(notes, "", a.getMinConfidence(), a.getMaxPerTradeInr());
        }

        void report(RunNotes notes, String pre, int minConfidence, double maxPerTradeInr) {
            if (!underConfidence.isEmpty()) {
                List<Map.Entry<String, Double>> near = underConfidence.entrySet().stream()
                    .sorted(Map.Entry.<String, Double>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                    .toList();
                String names = near.stream().limit(5).map(e -> e.getKey() + " " + Math.round(e.getValue()) + "%")
                    .collect(java.util.stream.Collectors.joining(", "));
                notes.detail(RunCheck.SKIP, pre + plural(near.size(), "buy call") + " under your " + minConfidence
                    + "% confidence: " + names + (near.size() > 5 ? " and " + (near.size() - 5) + " more" : "") + ".");
            }
            if (!tooPricey.isEmpty()) {
                String names = tooPricey.entrySet().stream().limit(5).map(e -> e.getKey() + " " + inr(e.getValue()))
                    .collect(java.util.stream.Collectors.joining(", "));
                notes.detail(RunCheck.SKIP, pre + "One share costs more than your " + inr(maxPerTradeInr) + " per trade: "
                    + names + (tooPricey.size() > 5 ? " and " + (tooPricey.size() - 5) + " more" : "") + ".");
            }
            if (!weakerThanNifty.isEmpty()) {
                notes.detail(RunCheck.SKIP, pre + "Buy calls weaker than NIFTY over 3 months (strength filter): "
                    + list(weakerThanNifty, v -> String.format(java.util.Locale.ROOT, "%+.1f%%", v * 100)) + ".");
            }
            if (!thin.isEmpty()) {
                notes.detail(RunCheck.SKIP, pre + "Buy calls trading under ₹10 crore a day (liquidity filter): "
                    + list(thin, v -> "₹" + String.format(java.util.Locale.ROOT, "%.1f", v / 1e7) + " crore") + ".");
            }
            if (!losingLately.isEmpty()) {
                notes.detail(RunCheck.SKIP, pre + "Buy calls of a kind that has been losing lately (" + losingGroup
                    + "; past-record filter): " + list(losingLately, v -> Math.round(v) + "%") + ".");
            }
            if (!belowVwap.isEmpty()) {
                notes.detail(RunCheck.SKIP, pre + "Trading under today's VWAP (VWAP filter): " + list(belowVwap, v -> v > 0 ? inr(v) : "no volume yet") + ".");
            }
            if (!hourNotUp.isEmpty()) {
                notes.detail(RunCheck.SKIP, pre + "No buy call on 1-hour candles (1-hour trend filter): " + String.join(", ", hourNotUp.keySet().stream().limit(5).toList())
                    + (hourNotUp.size() > 5 ? " and " + (hourNotUp.size() - 5) + " more" : "") + ".");
            }
            if (lowVolume > 0) notes.detail(RunCheck.SKIP, pre + plural(lowVolume, "breakout") + " on under 1.5x the usual volume.");
            if (wideRange > 0) notes.detail(RunCheck.SKIP, pre + plural(wideRange, "breakout") + " with the stop more than 2% away (opening range too wide).");
            if (tradedToday > 0) notes.detail(RunCheck.SKIP, pre + plural(tradedToday, "stock") + " already traded intraday today (one breakout a day each).");
            if (noBreakout > 0) notes.detail(RunCheck.SKIP, pre + plural(noBreakout, "stock") + " not breaking out of the 9:15 to 9:30 range on the newest candle.");
            if (badLevels > 0) notes.detail(RunCheck.SKIP, pre + plural(badLevels, "buy call") + " with the price already past the stop or target.");
            if (noBuyCall > 0) notes.detail(RunCheck.SKIP, pre + plural(noBuyCall, "stock") + " with no buy call right now.");
            if (noPrice > 0) notes.detail(RunCheck.SKIP, pre + plural(noPrice, "stock") + " without a fresh price or enough history.");
        }

        private static String list(Map<String, Double> m, java.util.function.DoubleFunction<String> fmt) {
            String names = m.entrySet().stream().limit(5).map(e -> e.getKey() + " " + fmt.apply(e.getValue()))
                .collect(java.util.stream.Collectors.joining(", "));
            return names + (m.size() > 5 ? " and " + (m.size() - 5) + " more" : "");
        }

        private static String plural(int n, String what) { return n + " " + what + (n == 1 ? "" : "s"); }
    }

    void runFor(StockBotAccount a, ZonedDateTime now, Map<String, Optional<StockQuoteService.Quote>> cache) {
        runFor(a, now, cache, new Lease(() -> true, 0));
    }

    /**
     * One run for one user. {@code lease} renews the run lock before each trade is looked at and
     * before every request that changes something at Angel One. When that fails (another instance
     * took over, or the database is unreachable) the run stops there and saves no trade again.
     */
    void runFor(StockBotAccount a, ZonedDateTime now, Map<String, Optional<StockQuoteService.Quote>> cache,
                Lease lease) {
        Function<String, Optional<StockQuoteService.Quote>> quote =
            sym -> cache.computeIfAbsent(sym, quotes::quote).filter(q -> fresh(q, now));
        RunNotes notes = new RunNotes();

        List<StockBotTrade> active = trades.findByUserIdAndStatusIn(a.getUserId(), StockBotTrade.ACTIVE);
        boolean needSession = a.isLive() || active.stream().anyMatch(StockBotTrade::isLive);
        if (needSession && !a.hasCredentials()) {
            notes.block("Live trading needs your Angel One account connected.");
            needSession = false;
        }

        try {
            if (needSession) {
                withSession(a, s -> { manageAndEnter(a, s, quote, cache, now, notes, lease); return null; });
            } else {
                manageAndEnter(a, null, quote, cache, now, notes, lease);
            }
        } catch (AngelOneException e) {
            notes.block("Angel One: " + e.getMessage());
        } catch (StockBotOrders.LostLeaseException e) {
            notes.add("Stopped: another run took over.");
        }
        a.setLastRunAt(clock.instant());
        a.setLastRunNote(String.join(" ", notes));
        a.setLastRunChecks(notes.checks);
        RunDayLog.add(a, notes.checks, now.toLocalDate(), a.getLastRunAt());
        accounts.saveRun(a);
    }

    /**
     * One trading style's settings for a run: what it buys on, how much, how many at once, and
     * where its prices come from. Swing reads daily candles; intraday reads 5- or 15-minute ones.
     */
    record Style(String name, String interval, double maxPerTradeInr, int maxOpenTrades, int minConfidence,
                 Function<String, Optional<StockQuoteService.Quote>> quote, String prefix) {
        boolean intraday() { return StockBotTrade.INTRADAY.equals(name); }
    }

    static String intervalOf(StockBotAccount a) {
        return StockBotAccount.INTERVAL_5M.equals(a.getIntradayInterval()) ? StockBotAccount.INTERVAL_5M : StockBotAccount.INTERVAL_15M;
    }

    /** Intraday quotes share the run's cache with daily ones under their own key. */
    private Function<String, Optional<StockQuoteService.Quote>> intradayQuotes(String interval,
            Map<String, Optional<StockQuoteService.Quote>> cache, ZonedDateTime now) {
        return sym -> cache.computeIfAbsent(interval + ":" + sym, k -> quotes.intraday(sym, interval)).filter(q -> fresh(q, now));
    }

    /** The styles this account trades, swing first; swing's notes are prefixed only when another style is on too. */
    List<Style> styles(StockBotAccount a, Function<String, Optional<StockQuoteService.Quote>> daily,
                       Map<String, Optional<StockQuoteService.Quote>> cache, ZonedDateTime now) {
        boolean several = a.isSwingEnabled() && (a.isIntradayEnabled() || a.isMonthlyEnabled());
        List<Style> list = new ArrayList<>();
        if (a.isSwingEnabled()) {
            list.add(new Style(StockBotTrade.SWING, "1d", a.getMaxPerTradeInr(), a.getMaxOpenTrades(), a.getMinConfidence(),
                daily, several ? "Swing: " : ""));
        }
        if (a.isIntradayEnabled()) {
            String iv = intervalOf(a);
            list.add(new Style(StockBotTrade.INTRADAY, iv, a.getIntradayMaxPerTradeInr(), a.getIntradayMaxOpenTrades(),
                a.getIntradayMinConfidence(), intradayQuotes(iv, cache, now), "Intraday: "));
        }
        return list;
    }

    private void manageAndEnter(StockBotAccount a, Session s,
                                Function<String, Optional<StockQuoteService.Quote>> quote,
                                Map<String, Optional<StockQuoteService.Quote>> cache,
                                ZonedDateTime now, RunNotes notes, Lease lease) {
        Map<String, Double> marks = new HashMap<>();   // trade id → the price the bot judged it on this run
        for (StockBotTrade t : trades.findByUserIdAndStatusIn(a.getUserId(), StockBotTrade.ACTIVE)) {
            if (t.isMonthly() || t.isLive() && s == null) continue;
            lease.require();
            try {
                if (t.isNeedsReview()) {
                    notes.block(t.getSymbol() + " needs your check before the bot acts on it.");
                    if (t.isLive()) orders.watchFlagged(s, t, lease);
                    continue;
                }
                manage(a, s, t, quote, cache, now, marks, lease);
            } catch (AngelOneException e) {
                if (e.isSessionExpired()) throw e;
                if (t.isNeedsReview()) continue;   // its note says what to check: keep it
                orders.note(t, "Could not check with Angel One (" + e.getMessage() + "); trying again on the next run.", lease);
            }
        }
        StockBotMonthly.Run monthlyRun = new StockBotMonthly.Run(quote, syms -> prefetch(syms, cache),
            () -> stoppedMeanwhile(a, notes), now, notes, lease);
        if (monthly != null) monthly.follow(a, monthlyRun);
        if (!a.isBotEnabled()) {
            notes.block(a.getHaltedAt() != null ? "Halted by the kill switch: no new buys." : "The bot is off: no new buys.");
            return;
        }
        Optional<LocalDate> lastTrading = closedSince(cache, now);
        if (lastTrading.isPresent()) {
            notes.add("NSE is closed today (its last trading day was " + DAY_MONTH.format(lastTrading.get())
                + "). The bot waits for the next trading day.");
            return;
        }
        if (a.isMonthlyEnabled() && monthly != null && entryWindow(now)) monthly.run(a, monthlyRun);
        List<Style> styles = styles(a, quote, cache, now);
        if (styles.isEmpty()) {
            if (!a.isMonthlyEnabled()) notes.block("Swing and intraday trading are both off: no new buys.");
            return;
        }
        if (!entryWindow(now)) {
            if (inSession(now)) notes.detail(RunCheck.INFO, "Outside buying hours (9:30 AM to 3:10 PM): open trades are still followed up.");
            return;
        }
        if (a.isLive() && s == null) return;
        if (a.isLive() && !safety.liveBuysAllowed()) {
            notes.block("Live buys paused: the database could not confirm one bot account per user. Ask the admin to check the logs.");
            return;
        }
        lease.require();

        // Monthly trades are a pot of their own: they take no room, no stock and no loss limit from the other styles.
        List<StockBotTrade> stillActive = trades.findByUserIdAndStatusIn(a.getUserId(), StockBotTrade.ACTIVE).stream()
            .filter(t -> !t.isMonthly()).toList();
        double today = todayResult(a, now, stillActive, marks);
        if (today <= -a.getDailyLossLimitInr()) {
            notes.block("Daily loss limit reached (" + inr(today) + " today, counting open losses and estimated charges); no new buys today.");
            return;
        }

        if (a.isEventDayPause()) {
            Optional<MarketEvents.Event> event = MarketEvents.on(now.toLocalDate(), MarketEvents.STOCK);
            if (event.isPresent()) { notes.block(event.get().name() + " today: no new buys (event-day pause)."); return; }
        }
        Optional<MarketContextService.Trend> nifty = market != null ? market.nifty() : Optional.empty();
        if ((a.isNiftyTrendFilter() || a.isStrengthFilter()) && nifty.isEmpty()) {
            notes.block("NIFTY's prices couldn't be read, so the market filter allows no new buys this run.");
            return;
        }
        if (nifty.isPresent() && nifty.get().belowEma50()) {
            String where = "NIFTY is below its 50-day average (" + inr(nifty.get().close()).substring(1) + " against "
                + inr(nifty.get().ema50()).substring(1) + ")";
            if (a.isNiftyTrendFilter()) { notes.block(where + ": no new buys while the market filter is on."); return; }
            notes.detail(RunCheck.INFO, where + ". The NIFTY trend filter is off, so the bot still buys.");
        }

        TreeSet<String> starred = new TreeSet<>();
        users.findById(a.getUserId()).map(User::getFavoriteStocks).ifPresent(f ->
            f.forEach(sym -> starred.add(sym.trim().toUpperCase().replaceAll("\\.NS$", ""))));
        List<StockBotTrade> held = new ArrayList<>(stillActive);
        for (Style st : styles) {
            lease.require();
            if (stoppedMeanwhile(a, notes)) return;
            enter(a, s, st, starred, held, nifty, quote, cache, now, notes, lease);
        }
    }

    /**
     * Whether the user has stopped the bot, or switched between live and paper, since this run read
     * the account. Checked before every buy: a run takes minutes, and a kill switch must not wait for it.
     */
    private boolean stoppedMeanwhile(StockBotAccount a, RunNotes notes) {
        StockBotAccount latest = accounts.findByUserId(a.getUserId()).orElse(a);
        String why = !latest.isBotEnabled()
            ? (latest.getHaltedAt() != null ? "Halted by the kill switch: no new buys." : "The bot is off: no new buys.")
            : latest.isLive() != a.isLive() ? "Live trading was switched during this run: no new buys until the next one." : null;
        if (why == null) return false;
        if (!notes.contains(why)) notes.block(why);
        return true;
    }

    /** New buys for one style, up to its own limits. {@code held} gains each trade bought, so no stock is bought twice. */
    private void enter(StockBotAccount a, Session s, Style st, TreeSet<String> starred, List<StockBotTrade> held,
                       Optional<MarketContextService.Trend> nifty,
                       Function<String, Optional<StockQuoteService.Quote>> daily,
                       Map<String, Optional<StockQuoteService.Quote>> cache,
                       ZonedDateTime now, RunNotes notes, Lease lease) {
        String pre = st.prefix();
        if (st.intraday()) {
            if (a.isLive()) { notes.block(pre + "runs in paper mode only for now; turn live trading off to use it."); return; }
            if (!now.toLocalTime().isBefore(INTRADAY_LAST_BUY)) {
                notes.detail(RunCheck.INFO, pre + "no new buys after 2:45 PM; open intraday trades are sold from 3:15 PM.");
                return;
            }
        }
        boolean breakouts = st.intraday() && a.intradayBuysBreakouts();
        if (breakouts && !now.toLocalTime().isBefore(IntradaySetups.BREAKOUT_LAST_BUY)) {
            notes.detail(RunCheck.INFO, pre + "no new breakout buys after 11:15 AM; open intraday trades are still followed up.");
            return;
        }
        long openInStyle = held.stream()
            .filter(t -> t.isLive() == a.isLive() && t.isIntraday() == st.intraday()).count();
        if (openInStyle >= st.maxOpenTrades()) { notes.block(pre + "At the limit of " + st.maxOpenTrades() + " open trades."); return; }

        Instant lastScan = st.intraday() ? a.getLastIntradayScanAt() : a.getLastScanAt();
        boolean scan = a.scansNifty100() && (breakouts ? candleScanDue(lastScan, now.toInstant(), st.interval())
            : lastScan == null || lastScan.isBefore(now.toInstant().minusSeconds(SCAN_EVERY_SEC)));
        if (starred.isEmpty() && !scan) {
            notes.add(pre + (a.scansNifty100() ? "Waiting for the next Nifty 100 scan." : "Star stocks in the app for the bot to watch."));
            return;
        }
        if (st.intraday() && a.isIntradayBreadthFilter()) {
            java.util.OptionalDouble breadth = breadth(st.interval(), cache, now);
            if (breadth.isEmpty()) {
                notes.block(pre + "Not enough Nifty 100 prices to judge the market (breadth filter): no new buys this run.");
                return;
            }
            long pct = Math.round(breadth.getAsDouble() * 100);
            if (breadth.getAsDouble() < IntradaySetups.MIN_BREADTH) {
                notes.block(pre + "Only " + pct + "% of Nifty 100 stocks trade above today's opening price; the breadth filter needs "
                    + Math.round(IntradaySetups.MIN_BREADTH * 100) + "%: no new buys this run.");
                return;
            }
            notes.detail(RunCheck.INFO, pre + pct + "% of Nifty 100 stocks trade above today's opening price (breadth filter passed).");
        }
        Map<String, String> watch = new LinkedHashMap<>();   // symbol → why the bot looks at it
        starred.forEach(sym -> watch.put(sym, "STARRED"));
        if (scan) {
            NseUniverse.NIFTY_100.forEach(sym -> watch.putIfAbsent(sym, "NIFTY100"));
            if (st.intraday()) a.setLastIntradayScanAt(now.toInstant());
            else a.setLastScanAt(now.toInstant());
        }

        List<String> toFetch = watch.keySet().stream().filter(sym -> held.stream().noneMatch(t -> sym.equals(t.getSymbol()))).toList();
        if (st.intraday()) {
            String iv = st.interval();
            prefetch(toFetch, cache, sym -> iv + ":" + sym, sym -> quotes.intraday(sym, iv));
            if (a.isLiquidityFilter() || a.isStrengthFilter()) prefetch(toFetch, cache);
        } else {
            prefetch(toFetch, cache);
        }

        // Score every stock first, then buy the strongest calls (starred first on a tie) up to the limits.
        record Pick(String sym, String source, double price, double stop, double target, int confidence,
                    String label, String setup, double rank) {}
        List<Pick> picks = new ArrayList<>();
        SkipTally skips = new SkipTally();
        java.time.LocalDate today = now.toLocalDate();
        Set<String> tradedToday = breakouts ? intradayTradedToday(a, now) : Set.of();
        for (Map.Entry<String, String> w : watch.entrySet()) {
            String sym = w.getKey();
            if (held.stream().anyMatch(t -> sym.equals(t.getSymbol()))) continue;
            Optional<StockQuoteService.Quote> q = st.quote().apply(sym);
            double price;
            Pick pick;
            if (breakouts) {
                if (q.isEmpty() || q.get().daily().size() < IntradaySetups.VOLUME_LOOKBACK + 2) { skips.noPrice++; continue; }
                if (tradedToday.contains(sym)) { skips.tradedToday++; continue; }
                price = q.get().price();
                IntradaySetups.Result r = IntradaySetups.breakout(q.get().daily(), price, today);
                if (r.breakout() == null) {
                    switch (r.miss()) {
                        case LOW_VOLUME -> skips.lowVolume++;
                        case RANGE_TOO_WIDE -> skips.wideRange++;
                        default -> skips.noBreakout++;
                    }
                    continue;
                }
                IntradaySetups.Breakout b = r.breakout();
                pick = new Pick(sym, w.getValue(), price, b.stop(), b.target(), 0,
                    String.format(java.util.Locale.ROOT, "Opening-range breakout above %.2f on %.1fx volume", b.rangeHigh(), b.volumeRatio()),
                    StockBotAccount.ENTRY_BREAKOUT, b.volumeRatio());
            } else {
                if (q.isEmpty() || q.get().daily().size() < MIN_CANDLES) { skips.noPrice++; continue; }
                ServerSignalEngine.Signal sig = engine.analyze(q.get().daily());
                price = q.get().price();
                if (!"LONG".equals(sig.direction())) { skips.noBuyCall++; continue; }
                if (sig.confidence() < st.minConfidence()) { skips.underConfidence.put(sym, sig.confidence()); continue; }
                if (!(sig.stopLoss() > 0 && sig.stopLoss() < price && sig.target1() > price)) { skips.badLevels++; continue; }
                if (a.isSkipLosingSetups() && calibration != null) {
                    var losing = calibration.losingLately("STOCK", st.interval(), "LONG", sig.confidence());
                    if (losing.isPresent()) {
                        var l = losing.get().lately();
                        skips.losingLately.put(sym, sig.confidence());
                        skips.losingGroup = String.format(java.util.Locale.ROOT, "%s%% confidence: %+.2fR a trade over %d calls in the last 90 days",
                            losing.get().bucket(), l.avgRAllAtTarget(), l.trades());
                        continue;
                    }
                }
                pick = new Pick(sym, w.getValue(), price, sig.stopLoss(), sig.target1(), (int) Math.round(sig.confidence()),
                    sig.signalLabel(), st.intraday() ? StockBotAccount.ENTRY_SIGNAL : null, sig.confidence());
            }
            if (Math.floor(st.maxPerTradeInr() / price) < 1) { skips.tooPricey.put(sym, price); continue; }
            List<com.tradevision.service.broker.dto.Candle> days = q.get().daily();
            if (st.intraday() && (a.isLiquidityFilter() || a.isStrengthFilter())) {
                // The market filters judge a stock on its daily candles, whatever the style.
                Optional<StockQuoteService.Quote> d = daily.apply(sym);
                if (d.isEmpty() || d.get().daily().size() < MIN_CANDLES) { skips.noPrice++; continue; }
                days = d.get().daily();
            }
            if (a.isLiquidityFilter()) {
                double turnover = MarketContextService.averageTurnover(days);
                if (turnover < MarketContextService.MIN_TURNOVER_INR) { skips.thin.put(sym, turnover); continue; }
            }
            if (a.isStrengthFilter() && nifty.isPresent()) {
                double rs = MarketContextService.strengthVsNifty(days, nifty.get());
                if (rs <= 0) { skips.weakerThanNifty.put(sym, rs); continue; }
            }
            if (st.intraday() && a.isIntradayVwapFilter()) {
                java.util.OptionalDouble vwap = IntradaySetups.vwap(q.get().daily(), today);
                if (vwap.isEmpty() || price <= vwap.getAsDouble()) {
                    skips.belowVwap.put(sym, vwap.isEmpty() ? 0 : vwap.getAsDouble());
                    continue;
                }
            }
            if (st.intraday() && a.isIntradayHourTrendFilter()) {
                // Last, as it reads another set of candles: only stocks that passed everything else get here.
                Optional<StockQuoteService.Quote> h = cache.computeIfAbsent("60m:" + sym, k -> quotes.hourly(sym)).filter(x -> fresh(x, now));
                if (h.isEmpty() || h.get().daily().size() < MIN_CANDLES) { skips.noPrice++; continue; }
                ServerSignalEngine.Signal hs = engine.analyze(h.get().daily());
                if (!"LONG".equals(hs.direction())) { skips.hourNotUp.put(sym, hs.confidence()); continue; }
            }
            picks.add(pick);
        }
        skips.report(notes, pre, st.minConfidence(), st.maxPerTradeInr());
        picks.sort(Comparator.comparingDouble((Pick p) -> -p.rank())
            .thenComparing(p -> "STARRED".equals(p.source()) ? 0 : 1)
            .thenComparing(Pick::sym));

        int bought = 0;
        for (Pick p : picks) {
            if (openInStyle >= st.maxOpenTrades()) break;
            if (stoppedMeanwhile(a, notes)) break;
            // Every buy needs the lock still held: a run that lost it must not send orders.
            lease.require();
            int qty = (int) Math.floor(st.maxPerTradeInr() / p.price());
            try {
                double dayLow = st.intraday() || a.isLive() ? 0 : daily.apply(p.sym()).map(q -> lowToday(q, now)).orElse(0.0);
                StockBotTrade t = buy(a, s, st, p.sym(), p.source(), qty, p.price(), p.stop(), p.target(), dayLow,
                    p.confidence(), p.label(), p.setup(), notes, lease);
                if (t == null) continue;   // skipped before any order: Angel One's price did not allow it
                held.add(t);
                openInStyle++;
                if (!StockBotTrade.FAILED.equals(t.getStatus())) bought++;
            } catch (AngelOneException e) {
                if (e.isSessionExpired()) throw e;
                notes.add(p.sym() + ": " + e.getMessage());
            }
        }
        String on = st.intraday() ? " on " + st.interval() + " candles" + (breakouts ? " for opening-range breakouts" : "") : "";
        String checked = scan
            ? "Checked " + watch.size() + " stocks (starred + Nifty 100)" + on
            : "Checked " + watch.size() + " starred stock" + (watch.size() == 1 ? "" : "s") + on;
        notes.add(pre + (bought == 0 ? checked + "; no new buys." : checked + "; bought " + bought + "."));
    }

    private StockBotTrade buy(StockBotAccount a, Session s, Style st, String sym, String source, int qty, double price,
                              double stop, double target, double dayLow, int confidence, String label, String setup, RunNotes notes, Lease lease) {
        StockBotTrade t = new StockBotTrade();
        t.setUserId(a.getUserId());
        t.setLive(a.isLive());
        t.setStyle(st.name());
        t.setInterval(st.interval());
        t.setSymbol(sym);
        t.setRequestedQuantity(qty);
        t.setQuantity(qty);
        t.setEntryPrice(round2(price));
        t.setStopLoss(round2(stop));
        t.setDayLowAtBuy(dayLow);
        t.setTarget(round2(target));
        t.setConfidence(confidence);
        t.setSignal(label);
        t.setSetup(setup);
        t.setSource(source);
        t.setOpenedAt(clock.instant());
        if (!a.isLive()) {
            t.setEntryConfirmed(true);
            return trades.save(t);
        }
        String skipped = orders.submitBuy(s, t, st.maxPerTradeInr(), lease);
        if (skipped != null) { notes.skip(sym + ": " + skipped + "."); return null; }
        return t;
    }

    /** The low of today's daily candle so far, or 0 when today has none yet. */
    private static double lowToday(StockQuoteService.Quote q, ZonedDateTime now) {
        if (q.daily().isEmpty()) return 0;
        com.tradevision.service.broker.dto.Candle last = q.daily().get(q.daily().size() - 1);
        return Instant.ofEpochMilli(last.time()).atZone(IST).toLocalDate().equals(now.toLocalDate()) ? last.low() : 0;
    }

    /** Time for Yahoo to publish a candle that has just closed. */
    static final long CANDLE_SETTLE_SEC = 60;

    /**
     * A breakout is bought on the candle that breaks out, so the Nifty 100 is scanned once for each
     * finished candle, soon after it closes; a plain 15-minute timer would find it late or miss it.
     */
    static boolean candleScanDue(Instant lastScan, Instant now, String interval) {
        long step = (StockBotAccount.INTERVAL_5M.equals(interval) ? 5 : 15) * 60L;
        long settled = (now.getEpochSecond() - CANDLE_SETTLE_SEC) / step * step + CANDLE_SETTLE_SEC;
        return lastScan == null || lastScan.getEpochSecond() < settled;
    }

    static final java.time.format.DateTimeFormatter DAY_MONTH =
        java.time.format.DateTimeFormatter.ofPattern("d MMM", java.util.Locale.ENGLISH);
    /** The last day NSE was seen trading: once it is today, there is nothing left to check. */
    private volatile LocalDate seenTradingOn;

    /**
     * On an exchange holiday, the last day NSE traded; empty on a trading day, or when that can't be
     * told. NIFTY and a stock that always trades must both answer and both be from an earlier day,
     * so one late price never stops the bot. Asked from 9:30 AM, when any delayed price has arrived.
     */
    private Optional<LocalDate> closedSince(Map<String, Optional<StockQuoteService.Quote>> cache, ZonedDateTime now) {
        LocalDate today = now.toLocalDate();
        if (today.equals(seenTradingOn) || now.toLocalTime().isBefore(LocalTime.of(9, 30))) return Optional.empty();
        LocalDate last = null;
        for (Optional<StockQuoteService.Quote> q : List.of(
                cache.computeIfAbsent("^NSEI", sym -> quotes.daily(sym, "5d", "NIFTY 50")),
                cache.computeIfAbsent("RELIANCE", quotes::quote))) {
            if (q.isEmpty() || q.get().lastTradeSec() <= 0) return Optional.empty();
            LocalDate d = Instant.ofEpochSecond(q.get().lastTradeSec()).atZone(IST).toLocalDate();
            if (!d.isBefore(today)) { seenTradingOn = today; return Optional.empty(); }
            if (last == null || d.isAfter(last)) last = d;
        }
        return Optional.of(last);
    }

    /** One breadth reading, shared by every account on the same candle size for a few minutes. */
    private record BreadthReading(String interval, Instant at, java.util.OptionalDouble value) {}
    private volatile BreadthReading lastBreadth;
    static final long BREADTH_EVERY_SEC = 10 * 60;

    /** The share of the Nifty 100 trading above today's opening price, on this candle size. */
    java.util.OptionalDouble breadth(String interval, Map<String, Optional<StockQuoteService.Quote>> cache, ZonedDateTime now) {
        BreadthReading b = lastBreadth;
        if (b != null && b.interval().equals(interval) && !b.at().isBefore(now.toInstant().minusSeconds(BREADTH_EVERY_SEC))
            && b.at().atZone(IST).toLocalDate().equals(now.toLocalDate()) && !b.at().isAfter(now.toInstant())) {
            return b.value();
        }
        prefetch(NseUniverse.NIFTY_100, cache, sym -> interval + ":" + sym, sym -> quotes.intraday(sym, interval));
        Function<String, Optional<StockQuoteService.Quote>> q = intradayQuotes(interval, cache, now);
        List<List<com.tradevision.service.broker.dto.Candle>> series = new ArrayList<>();
        for (String sym : NseUniverse.NIFTY_100) q.apply(sym).map(StockQuoteService.Quote::daily).filter(c -> !c.isEmpty()).ifPresent(series::add);
        java.util.OptionalDouble v = IntradaySetups.breadth(series, now.toLocalDate());
        lastBreadth = new BreadthReading(interval, now.toInstant(), v);
        return v;
    }

    /** Stocks this account already bought intraday today and has sold: one breakout a day each. */
    private Set<String> intradayTradedToday(StockBotAccount a, ZonedDateTime now) {
        Instant dayStart = now.toLocalDate().atStartOfDay(IST).toInstant();
        Set<String> out = new HashSet<>();
        for (StockBotTrade t : trades.findByUserIdAndStatusAndClosedAtAfter(a.getUserId(), StockBotTrade.CLOSED, dayStart)) {
            if (t.isIntraday() && t.isLive() == a.isLive()) out.add(t.getSymbol());
        }
        return out;
    }

    /** Estimated charges on buying and selling a closed trade's shares, by its style. */
    static double charges(StockBotTrade t) {
        int sold = t.getSoldQuantity() > 0 ? t.getSoldQuantity() : t.getQuantity();
        double soldValue = t.getSoldValue() > 0 ? t.getSoldValue() : t.getExitPrice() * sold;
        return StockBotCharges.buy(t, t.getEntryPrice() * sold) + StockBotCharges.sell(t, soldValue);
    }

    /**
     * Today's result in the account's current mode for the daily loss limit (SB-08): trades closed
     * today, less estimated charges on them and on today's buys still open, plus the loss (never
     * the gain) on each open trade at the price the bot judged it on this run. Monthly trades are
     * not in it: twenty stocks held for months lose more than a day's limit on an ordinary bad day.
     */
    double todayResult(StockBotAccount a, ZonedDateTime now, List<StockBotTrade> active, Map<String, Double> marks) {
        Instant dayStart = now.toLocalDate().atStartOfDay(IST).toInstant();
        double result = 0;
        for (StockBotTrade t : trades.findByUserIdAndStatusAndClosedAtAfter(a.getUserId(), StockBotTrade.CLOSED, dayStart)) {
            if (t.isLive() != a.isLive() || t.isMonthly()) continue;
            result += t.getPnl() - charges(t);
        }
        for (StockBotTrade t : active) {
            if (t.isLive() != a.isLive() || t.getQuantity() <= 0) continue;
            if (t.getOpenedAt() != null && !t.getOpenedAt().isBefore(dayStart)) {
                result -= StockBotCharges.buy(t, t.getEntryPrice() * t.getQuantity());
            }
            Double mark = marks.get(t.getId());
            if (mark != null) result += Math.min(0, (mark - t.getEntryPrice()) * t.getQuantity());
        }
        return round2(result);
    }

    /**
     * Fetches the quotes a run still needs in parallel, with an overall time cap (SB-12). A quote
     * not back in time counts as missing for this run: the stock is skipped, not waited on.
     */
    void prefetch(List<String> symbols, Map<String, Optional<StockQuoteService.Quote>> cache) {
        prefetch(symbols, cache, sym -> sym, quotes::quote);
    }

    /** The same, for quotes cached under {@code key} and fetched by {@code load} (intraday candles). */
    void prefetch(List<String> symbols, Map<String, Optional<StockQuoteService.Quote>> cache,
                  Function<String, String> key, Function<String, Optional<StockQuoteService.Quote>> load) {
        List<String> missing = symbols.stream().filter(sym -> !cache.containsKey(key.apply(sym))).distinct().toList();
        if (missing.size() < 2) return;
        Map<String, java.util.concurrent.Future<Optional<StockQuoteService.Quote>>> pending = new LinkedHashMap<>();
        for (String sym : missing) pending.put(key.apply(sym), quotePool.submit(() -> load.apply(sym)));
        long deadline = System.nanoTime() + scanBudget.toNanos();
        for (Map.Entry<String, java.util.concurrent.Future<Optional<StockQuoteService.Quote>>> e : pending.entrySet()) {
            try {
                long left = Math.max(0, deadline - System.nanoTime());
                cache.put(e.getKey(), e.getValue().get(left, java.util.concurrent.TimeUnit.NANOSECONDS));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                e.getValue().cancel(true);
                cache.put(e.getKey(), Optional.empty());
            } catch (Exception ex) {
                e.getValue().cancel(true);
                cache.put(e.getKey(), Optional.empty());
            }
        }
    }

    @jakarta.annotation.PreDestroy
    void stopQuotePool() { quotePool.shutdownNow(); }

    private void manage(StockBotAccount a, Session s, StockBotTrade t,
                        Function<String, Optional<StockQuoteService.Quote>> quote,
                        Map<String, Optional<StockQuoteService.Quote>> cache, ZonedDateTime now, Map<String, Double> marks, Lease lease) {
        if (t.isIntraday() && !t.isLive()) { manageIntraday(a, t, quote, cache, now, marks); return; }
        if (t.isLive()) {
            if (StockBotTrade.PENDING.equals(t.getStatus())) { orders.resolveBuy(s, t, lease); return; }
            if (StockBotTrade.CLOSING.equals(t.getStatus())) { orders.resolveExit(s, t, lease); return; }
            if (!t.isEntryConfirmed()) {
                // A trade saved before PENDING existed: an OPEN trade whose buy was never confirmed.
                t.setStatus(StockBotTrade.PENDING);
                if (t.getRequestedQuantity() == 0) t.setRequestedQuantity(t.getQuantity());
                orders.resolveBuy(s, t, lease);
                return;
            }
            if (!orders.reconcile(s, t, lease)) return;
        }
        if (!StockBotTrade.OPEN.equals(t.getStatus())) return;
        Optional<StockQuoteService.Quote> q = quote.apply(t.getSymbol());
        if (!t.isLive() && q.isPresent() && PaperSplit.follow(t, q.get().daily())) trades.save(t);
        // A live trade's stop and target are judged on Angel One's own price (SB-09). Without one
        // this run, only the signal is checked; the GTT at Angel One still guards the stop.
        double price = t.isLive() ? livePriceOrNone(s, t) : q.map(StockQuoteService.Quote::price).orElse(0.0);
        if (price > 0) marks.put(t.getId(), price);
        MissedStop missed = t.isLive() ? null : q.flatMap(x -> MissedStop.onDays(t, x.daily(), now)).orElse(null);
        String reason = null;
        if (missed != null || price > 0 && price <= t.getStopLoss()) reason = "STOP";
        else if (price > 0 && price >= t.getTarget()) reason = "TARGET";
        else if (q.isPresent() && q.get().daily().size() >= MIN_CANDLES) {
            ServerSignalEngine.Signal sig = engine.analyze(q.get().daily());
            if ("SHORT".equals(sig.direction()) && sig.confidence() >= a.getMinConfidence()) reason = "SIGNAL";
        }
        if (reason == null) {
            if (t.isLive()) orders.protect(s, t, lease);
            return;
        }
        // Only the caller that moves the trade OPEN → CLOSING may sell it.
        lease.require();
        if (!trades.transition(t.getId(), StockBotTrade.OPEN, StockBotTrade.CLOSING)) return;
        t.setRev(t.getRev() + 1);   // the claim's own change; any other since the read stops exit() at its first save
        if (t.isLive()) orders.exit(s, t, reason, lease);
        else closePaper(t, reason, price, missed, now);
    }

    /** Angel One's price, or 0 when it cannot be read: a missing price must not keep the stop-loss from being placed. */
    private double livePriceOrNone(Session s, StockBotTrade t) {
        try {
            return orders.livePrice(s, t);
        } catch (AngelOneException e) {
            if (e.isSessionExpired()) throw e;
            return 0;
        }
    }

    /**
     * A paper intraday trade: sold from 3:15 PM whatever its price (SQUARE_OFF), and at once if it
     * is somehow still open from an earlier day; before that, at its stop-loss or target, or when
     * its own candles turn to a confident SHORT (signal-chosen trades only).
     */
    private void manageIntraday(StockBotAccount a, StockBotTrade t,
                                Function<String, Optional<StockQuoteService.Quote>> daily,
                                Map<String, Optional<StockQuoteService.Quote>> cache, ZonedDateTime now, Map<String, Double> marks) {
        if (!StockBotTrade.OPEN.equals(t.getStatus())) return;
        String iv = StockBotAccount.INTERVAL_5M.equals(t.getInterval()) ? StockBotAccount.INTERVAL_5M : StockBotAccount.INTERVAL_15M;
        Optional<StockQuoteService.Quote> q = intradayQuotes(iv, cache, now).apply(t.getSymbol());
        double price = q.or(() -> daily.apply(t.getSymbol())).map(StockQuoteService.Quote::price).orElse(0.0);
        if (price <= 0) return;   // tried again next run; a square-off waits for a price
        marks.put(t.getId(), price);
        Instant dayStart = now.toLocalDate().atStartOfDay(IST).toInstant();
        boolean fromEarlierDay = t.getOpenedAt() != null && t.getOpenedAt().isBefore(dayStart);
        MissedStop missed = q.flatMap(x -> MissedStop.onCandles(t, x.daily())).orElse(null);
        String reason = null;
        if (missed != null) reason = "STOP";
        else if (fromEarlierDay || !now.toLocalTime().isBefore(SQUARE_OFF_AT)) reason = "SQUARE_OFF";
        else if (price <= t.getStopLoss()) reason = "STOP";
        else if (price >= t.getTarget()) reason = "TARGET";
        else if (!t.isBreakout() && q.isPresent() && q.get().daily().size() >= MIN_CANDLES) {
            // A breakout trade is left to its stop, target and 3:15 PM sale, as it was replayed.
            ServerSignalEngine.Signal sig = engine.analyze(q.get().daily());
            if ("SHORT".equals(sig.direction()) && sig.confidence() >= a.getIntradayMinConfidence()) reason = "SIGNAL";
        }
        if (reason == null) return;
        if (!trades.transition(t.getId(), StockBotTrade.OPEN, StockBotTrade.CLOSING)) return;
        closePaper(t, reason, price, missed, now);
    }

    /**
     * Sells a paper trade at {@code price}, or where and when a stop-loss would have sold it if the
     * bot missed that moment. Seen while the price is still under the stop, it is the lower of the two.
     */
    private void closePaper(StockBotTrade t, String reason, double price, MissedStop missed, ZonedDateTime now) {
        Instant at = clock.instant();
        double sale = price;
        if (missed != null) {
            boolean stillUnder = price <= t.getStopLoss()
                && missed.at().atZone(IST).toLocalDate().equals(now.toLocalDate());
            sale = stillUnder ? Math.min(price, missed.price()) : missed.price();
            if (!stillUnder) {
                at = missed.at();
                t.setNote(missed.note());
            }
        }
        sold(t, reason, sale, at);
        trades.save(t);
    }

    /** Marks every share of a paper trade as sold; the caller saves it. */
    static void sold(StockBotTrade t, String reason, double price, Instant at) {
        t.setExitReason(reason);
        StockBotOrders.sold(t, t.getQuantity(), price, false);
        t.setStatus(StockBotTrade.CLOSED);
        t.setClosedAt(at);
    }

    // ── Angel One session ───────────────────────────────────

    private <T> T withSession(StockBotAccount a, Function<Session, T> fn) {
        try {
            return fn.apply(session(a));
        } catch (AngelOneException e) {
            if (!e.isSessionExpired()) throw e;
            sessions.remove(a.getUserId());
            return fn.apply(session(a));
        }
    }

    private Session session(StockBotAccount a) {
        LocalDate today = now().toLocalDate();
        CachedSession c = sessions.get(a.getUserId());
        if (c != null && c.day().equals(today)) return c.session();
        String uid = a.getUserId();
        try {
            Session s = angel.login(
                encryption.decrypt(a.getEncryptedApiKey(), ctx("apikey", uid)), a.getClientCode(),
                encryption.decrypt(a.getEncryptedPin(), ctx("pin", uid)),
                Totp.at(encryption.decrypt(a.getEncryptedTotpSecret(), ctx("totp", uid)), clock.instant().getEpochSecond()));
            sessions.put(uid, new CachedSession(s, today));
            a.setLastLoginAt(clock.instant());
            a.setLastError(null);
            return s;
        } catch (AngelOneException e) {
            a.setLastError("Angel One sign-in failed: " + e.getMessage());
            a.setLastErrorAt(clock.instant());
            if (!AngelOneClient.UNREACHABLE.equals(e.getMessage())) {
                // A wrong PIN or code repeated every 5 minutes could get the account locked.
                a.setBotEnabled(false);
                a.setLastError(a.getLastError() + " The bot was paused; check the details and turn it on again.");
                accounts.pause(a.getId());
            }
            accounts.saveRun(a);
            throw new AngelOneException(a.getLastError(), e.getErrorCode(), false);
        }
    }

    // ── Market time ─────────────────────────────────────────

    /** NSE's regular session: weekdays 09:15 to 15:30 IST. Holidays are caught by {@link #fresh}. */
    static boolean inSession(ZonedDateTime ist) {
        DayOfWeek d = ist.getDayOfWeek();
        if (d == DayOfWeek.SATURDAY || d == DayOfWeek.SUNDAY) return false;
        LocalTime t = ist.toLocalTime();
        return !t.isBefore(LocalTime.of(9, 15)) && t.isBefore(LocalTime.of(15, 30));
    }

    /** New buys only from 09:30 to 15:10: not in the opening rush, not at the close. */
    static boolean entryWindow(ZonedDateTime ist) {
        LocalTime t = ist.toLocalTime();
        return inSession(ist) && !t.isBefore(LocalTime.of(9, 30)) && t.isBefore(LocalTime.of(15, 10));
    }

    static boolean fresh(StockQuoteService.Quote q, ZonedDateTime now) {
        return q.lastTradeSec() > 0 && now.toEpochSecond() - q.lastTradeSec() <= FRESH_QUOTE_SEC;
    }

    // ── Helpers ─────────────────────────────────────────────

    private static String ctx(String what, String userId) { return "stockbot:" + what + ":" + userId; }

    private static String trim(String s) { return s == null ? "" : s.trim(); }

    private static double range(double v, double min, double max, String what) {
        if (Double.isNaN(v) || v < min || v > max) {
            throw new IllegalArgumentException(what + " must be between " + fmt(min) + " and " + fmt(max) + ".");
        }
        return v;
    }

    private static String fmt(double v) { return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v); }

    static double round2(double v) { return Math.round(v * 100.0) / 100.0; }

    static String inr(double v) {
        return (v < 0 ? "−₹" : "₹") + String.format(java.util.Locale.ROOT, "%,.0f", Math.abs(v));
    }
}
