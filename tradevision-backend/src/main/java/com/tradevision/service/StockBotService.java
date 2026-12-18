package com.tradevision.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.tradevision.config.ShutdownState;
import com.tradevision.model.StockBotAccount;
import com.tradevision.model.StockBotTrade;
import com.tradevision.model.User;
import com.tradevision.repository.StockBotAccountRepository;
import com.tradevision.repository.StockBotTradeRepository;
import com.tradevision.repository.UserRepository;
import com.tradevision.service.angelone.AngelOneClient;
import com.tradevision.service.angelone.AngelOneClient.Scrip;
import com.tradevision.service.angelone.AngelOneClient.Session;
import com.tradevision.service.angelone.AngelOneException;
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
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * The stock bot: every 5 minutes while NSE is open it checks each enabled user's starred stocks
 * (and, if they choose, the Nifty 100 at most every 15 minutes) with the server's signal engine on
 * daily candles, buys the strongest confident LONG calls first, and sells at the stop-loss, at the
 * first target, or when the call turns to a confident SHORT.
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
    /** The Nifty 100 scan costs 100 quote requests, so it runs at most this often (the starred list every run). */
    static final long SCAN_EVERY_SEC = 15 * 60 - 30;

    private final StockBotAccountRepository accounts;
    private final StockBotTradeRepository trades;
    private final UserRepository users;
    private final CredentialEncryptionService encryption;
    private final AngelOneClient angel;
    private final StockQuoteService quotes;
    private final ServerSignalEngine engine;
    private final ShutdownState shutdownState;
    private Clock clock = Clock.systemUTC();

    /** Angel One sessions last the trading day; one sign-in per user per IST date. */
    private final Map<String, CachedSession> sessions = new ConcurrentHashMap<>();
    private record CachedSession(Session session, LocalDate day) {}

    public StockBotService(StockBotAccountRepository accounts, StockBotTradeRepository trades, UserRepository users,
                           CredentialEncryptionService encryption, AngelOneClient angel, StockQuoteService quotes,
                           ServerSignalEngine engine, ShutdownState shutdownState) {
        this.accounts = accounts;
        this.trades = trades;
        this.users = users;
        this.encryption = encryption;
        this.angel = angel;
        this.quotes = quotes;
        this.engine = engine;
        this.shutdownState = shutdownState;
    }

    void setClock(Clock clock) { this.clock = clock; }

    ZonedDateTime now() { return ZonedDateTime.now(clock).withZoneSameInstant(IST); }

    // ── Account ─────────────────────────────────────────────

    public record ConnectRequest(String clientCode, String apiKey, String pin, String totpSecret) {}

    public record SettingsRequest(Boolean botEnabled, Boolean live, Double maxPerTradeInr, Integer maxOpenTrades,
                                  Integer minConfidence, Double dailyLossLimitInr, String pin, String watchList) {}

    public StockBotAccount account(String userId) {
        return accounts.findByUserId(userId).orElseGet(() -> {
            StockBotAccount a = new StockBotAccount();
            a.setUserId(userId);
            return a;
        });
    }

    /** What the screen shows: everything except the secrets. */
    public Map<String, Object> view(String userId) {
        StockBotAccount a = account(userId);
        List<StockBotTrade> recent = trades.findByUserIdOrderByOpenedAtDesc(userId, PageRequest.of(0, 100));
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
        v.put("watchList", a.scansNifty100() ? StockBotAccount.WATCH_STARRED_NIFTY100 : StockBotAccount.WATCH_STARRED);
        v.put("scanSize", NseUniverse.NIFTY_100.size());
        v.put("lastScanAt", a.getLastScanAt());
        v.put("lastLoginAt", a.getLastLoginAt());
        v.put("lastError", a.getLastError());
        v.put("lastErrorAt", a.getLastErrorAt());
        v.put("lastRunAt", a.getLastRunAt());
        v.put("lastRunNote", a.getLastRunNote());
        v.put("marketOpen", inSession(now()));
        v.put("trades", recent);
        v.put("summary", summary(recent));
        return v;
    }

    static Map<String, Object> summary(List<StockBotTrade> recent) {
        int open = 0, closed = 0, wins = 0;
        double pnl = 0;
        for (StockBotTrade t : recent) {
            if (StockBotTrade.OPEN.equals(t.getStatus())) open++;
            if (StockBotTrade.CLOSED.equals(t.getStatus())) {
                closed++;
                pnl += t.getPnl();
                if (t.getPnl() > 0) wins++;
            }
        }
        Map<String, Object> s = new HashMap<>();
        s.put("open", open);
        s.put("closed", closed);
        s.put("wins", wins);
        s.put("pnl", round2(pnl));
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
        if (req.maxOpenTrades() != null) a.setMaxOpenTrades((int) range(req.maxOpenTrades(), 1, 10, "Open trades"));
        if (req.minConfidence() != null) a.setMinConfidence((int) range(req.minConfidence(), 55, 95, "Minimum confidence"));
        if (req.dailyLossLimitInr() != null) a.setDailyLossLimitInr(range(req.dailyLossLimitInr(), 100, 100_000, "Daily loss limit"));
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
            String stored = encryption.decrypt(a.getEncryptedPin(), ctx("pin", userId));
            if (req.pin() == null || !MessageDigest.isEqual(stored.getBytes(StandardCharsets.UTF_8),
                    req.pin().trim().getBytes(StandardCharsets.UTF_8))) {
                throw new IllegalArgumentException("Enter your Angel One PIN to turn on live trading.");
            }
            sessions.remove(userId);
            withSession(a, s -> angel.funds(s)); // proves the sign-in works right now
            a.setLive(true);
        } else if (Boolean.FALSE.equals(req.live())) {
            a.setLive(false);
        }
        if (req.botEnabled() != null) a.setBotEnabled(req.botEnabled());
        a.setUpdatedAt(clock.instant());
        return accounts.save(a);
    }

    /** Removes the saved sign-in. Refused while live trades are open: their stop-losses need it. */
    public void disconnect(String userId) {
        if (trades.existsByUserIdAndLiveTrueAndStatus(userId, StockBotTrade.OPEN)) {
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

    /** Sells one open trade now, at market (live) or at the latest price (paper). */
    public StockBotTrade closeManually(String userId, String tradeId) {
        StockBotTrade t = trades.findById(tradeId)
            .filter(x -> userId.equals(x.getUserId()) && StockBotTrade.OPEN.equals(x.getStatus()))
            .orElseThrow(() -> new IllegalArgumentException("No such open trade."));
        double price = quotes.quote(t.getSymbol()).map(StockQuoteService.Quote::price).orElse(0.0);
        if (t.isLive()) {
            if (!inSession(now())) throw new IllegalStateException("NSE is closed. A live trade can be sold while the market is open.");
            StockBotAccount a = account(userId);
            if (!a.hasCredentials()) throw new IllegalStateException("Connect Angel One again to sell this trade.");
            withSession(a, s -> { exitLive(s, t, "MANUAL", price); return null; });
        } else {
            if (price <= 0) throw new IllegalStateException("No price for " + t.getSymbol() + " right now. Try again shortly.");
            closePaper(t, "MANUAL", price);
        }
        return trades.save(t);
    }

    // ── The bot ─────────────────────────────────────────────

    @Scheduled(fixedDelay = 300_000, initialDelay = 120_000, scheduler = "maintenanceScheduler")
    public void runScheduled() {
        if (shutdownState.isShuttingDown()) return;
        ZonedDateTime now = now();
        if (!inSession(now)) return;
        // One quote per stock per run, however many users' bots look at it.
        Map<String, Optional<StockQuoteService.Quote>> shared = new HashMap<>();
        for (StockBotAccount a : accounts.findByBotEnabledTrue()) {
            try {
                runFor(a, now, shared);
            } catch (Exception e) {
                log.warn("[StockBot] run failed for user {}: {}", a.getUserId(), e.getMessage());
                a.setLastError(e.getMessage());
                a.setLastErrorAt(clock.instant());
                accounts.save(a);
            }
        }
    }

    void runFor(StockBotAccount a, ZonedDateTime now) {
        runFor(a, now, new HashMap<>());
    }

    void runFor(StockBotAccount a, ZonedDateTime now, Map<String, Optional<StockQuoteService.Quote>> cache) {
        Function<String, Optional<StockQuoteService.Quote>> quote =
            sym -> cache.computeIfAbsent(sym, quotes::quote).filter(q -> fresh(q, now));
        List<String> notes = new ArrayList<>();

        List<StockBotTrade> open = trades.findByUserIdAndStatus(a.getUserId(), StockBotTrade.OPEN);
        boolean needSession = a.isLive() || open.stream().anyMatch(StockBotTrade::isLive);
        if (needSession && !a.hasCredentials()) {
            notes.add("Live trading needs your Angel One account connected.");
            needSession = false;
        }

        if (needSession) {
            try {
                withSession(a, s -> { manageAndEnter(a, s, open, quote, now, notes); return null; });
            } catch (AngelOneException e) {
                notes.add("Angel One: " + e.getMessage());
            }
        } else {
            manageAndEnter(a, null, open, quote, now, notes);
        }
        a.setLastRunAt(clock.instant());
        a.setLastRunNote(String.join(" ", notes));
        accounts.save(a);
    }

    private void manageAndEnter(StockBotAccount a, Session s, List<StockBotTrade> open,
                                Function<String, Optional<StockQuoteService.Quote>> quote,
                                ZonedDateTime now, List<String> notes) {
        for (StockBotTrade t : open) {
            if (t.isLive() && s == null) continue;
            try {
                manage(a, s, t, quote);
            } catch (AngelOneException e) {
                if (e.isSessionExpired()) throw e;
                t.setNote("Angel One: " + e.getMessage());
                trades.save(t);
            }
        }
        if (!entryWindow(now)) return;
        if (a.isLive() && s == null) return;

        List<StockBotTrade> stillOpen = trades.findByUserIdAndStatus(a.getUserId(), StockBotTrade.OPEN);
        long openInMode = stillOpen.stream().filter(t -> t.isLive() == a.isLive()).count();
        if (openInMode >= a.getMaxOpenTrades()) { notes.add("At the limit of " + a.getMaxOpenTrades() + " open trades."); return; }

        Instant dayStart = now.toLocalDate().atStartOfDay(IST).toInstant();
        double todayPnl = trades.findByUserIdAndStatusAndClosedAtAfter(a.getUserId(), StockBotTrade.CLOSED, dayStart).stream()
            .filter(t -> t.isLive() == a.isLive()).mapToDouble(StockBotTrade::getPnl).sum();
        if (todayPnl <= -a.getDailyLossLimitInr()) { notes.add("Daily loss limit reached; no new buys today."); return; }

        TreeSet<String> starred = new TreeSet<>();
        users.findById(a.getUserId()).map(User::getFavoriteStocks).ifPresent(f ->
            f.forEach(sym -> starred.add(sym.trim().toUpperCase().replaceAll("\\.NS$", ""))));
        boolean scan = a.scansNifty100() && (a.getLastScanAt() == null
            || a.getLastScanAt().isBefore(now.toInstant().minusSeconds(SCAN_EVERY_SEC)));
        if (starred.isEmpty() && !scan) {
            notes.add(a.scansNifty100() ? "Waiting for the next Nifty 100 scan." : "Star stocks in the app for the bot to watch.");
            return;
        }
        Map<String, String> watch = new LinkedHashMap<>();   // symbol → why the bot looks at it
        starred.forEach(sym -> watch.put(sym, "STARRED"));
        if (scan) {
            NseUniverse.NIFTY_100.forEach(sym -> watch.putIfAbsent(sym, "NIFTY100"));
            a.setLastScanAt(now.toInstant());
        }

        // Score every stock first, then buy the strongest calls (starred first on a tie) up to the limits.
        record Pick(String sym, String source, double price, ServerSignalEngine.Signal sig) {}
        List<Pick> picks = new ArrayList<>();
        for (Map.Entry<String, String> w : watch.entrySet()) {
            String sym = w.getKey();
            if (stillOpen.stream().anyMatch(t -> sym.equals(t.getSymbol()))) continue;
            Optional<StockQuoteService.Quote> q = quote.apply(sym);
            if (q.isEmpty() || q.get().daily().size() < MIN_CANDLES) continue;
            ServerSignalEngine.Signal sig = engine.analyze(q.get().daily());
            double price = q.get().price();
            if (!"LONG".equals(sig.direction()) || sig.confidence() < a.getMinConfidence()) continue;
            if (!(sig.stopLoss() > 0 && sig.stopLoss() < price && sig.target1() > price)) continue;
            if (Math.floor(a.getMaxPerTradeInr() / price) < 1) continue;
            picks.add(new Pick(sym, w.getValue(), price, sig));
        }
        picks.sort(Comparator.comparingDouble((Pick p) -> -p.sig().confidence())
            .thenComparing(p -> "STARRED".equals(p.source()) ? 0 : 1)
            .thenComparing(Pick::sym));

        int bought = 0;
        for (Pick p : picks) {
            if (openInMode >= a.getMaxOpenTrades()) break;
            int qty = (int) Math.floor(a.getMaxPerTradeInr() / p.price());
            try {
                buy(a, s, p.sym(), p.source(), qty, p.price(), p.sig());
                openInMode++;
                bought++;
            } catch (AngelOneException e) {
                if (e.isSessionExpired()) throw e;
                notes.add(p.sym() + ": " + e.getMessage());
            }
        }
        String checked = scan
            ? "Checked " + watch.size() + " stocks (starred + Nifty 100)"
            : "Checked " + watch.size() + " starred stock" + (watch.size() == 1 ? "" : "s");
        notes.add(bought == 0 ? checked + "; no new buys." : checked + "; bought " + bought + ".");
    }

    private void buy(StockBotAccount a, Session s, String sym, String source, int qty, double price, ServerSignalEngine.Signal sig) {
        StockBotTrade t = new StockBotTrade();
        t.setUserId(a.getUserId());
        t.setLive(a.isLive());
        t.setSymbol(sym);
        t.setQuantity(qty);
        t.setEntryPrice(round2(price));
        t.setStopLoss(round2(sig.stopLoss()));
        t.setTarget(round2(sig.target1()));
        t.setConfidence((int) Math.round(sig.confidence()));
        t.setSignal(sig.signalLabel());
        t.setSource(source);
        t.setOpenedAt(clock.instant());
        if (!a.isLive()) {
            t.setEntryConfirmed(true);
            trades.save(t);
            return;
        }
        Scrip scrip = angel.findNseEquity(s, sym)
            .orElseThrow(() -> new AngelOneException("not found on NSE at Angel One", "", false));
        t.setTradingSymbol(scrip.tradingSymbol());
        t.setSymbolToken(scrip.symbolToken());
        t.setHeldBefore(angel.heldQuantity(s, scrip.tradingSymbol()));
        t.setBuyOrderId(angel.placeDeliveryMarketOrder(s, scrip, "BUY", qty));
        trades.save(t);
        confirmEntry(s, t);
    }

    /** Live: once Angel One reports the buy filled, record the fill price and place the GTT stop-loss. */
    private void confirmEntry(Session s, StockBotTrade t) {
        AngelOneClient.OrderStatus st = angel.orderStatus(s, t.getBuyOrderId());
        if (st == null) return;
        if ("complete".equals(st.status())) {
            if (st.averagePrice() > 0) t.setEntryPrice(round2(st.averagePrice()));
            t.setEntryConfirmed(true);
            try {
                BigDecimal trigger = BigDecimal.valueOf(t.getStopLoss()).setScale(2, RoundingMode.HALF_UP);
                // The GTT places a limit sell; 1% under the trigger so a fast fall still fills.
                BigDecimal limit = trigger.multiply(BigDecimal.valueOf(0.99)).setScale(1, RoundingMode.DOWN);
                t.setGttRuleId(angel.createStopLossGtt(s, scrip(t), t.getQuantity(), trigger, limit));
                t.setNote(null);
            } catch (AngelOneException e) {
                t.setNote("The stop-loss could not be placed at Angel One (" + e.getMessage()
                    + "). The bot watches the stop itself while the market is open.");
            }
        } else if ("rejected".equals(st.status()) || "cancelled".equals(st.status())) {
            t.setStatus(StockBotTrade.FAILED);
            t.setClosedAt(clock.instant());
            t.setNote("Angel One " + st.status() + " the buy" + (st.reason().isBlank() ? "." : ": " + st.reason()));
        }
        trades.save(t);
    }

    private void manage(StockBotAccount a, Session s, StockBotTrade t,
                        Function<String, Optional<StockQuoteService.Quote>> quote) {
        if (t.isLive()) {
            if (!t.isEntryConfirmed()) {
                confirmEntry(s, t);
                if (!t.isEntryConfirmed()) return;
            }
            if (botHeld(s, t) == 0) {
                // Nothing of the bot's left: the GTT stop-loss (or the user) sold it.
                close(t, "BROKER_STOP", t.getStopLoss());
                t.setNote("Sold at Angel One (GTT stop-loss or by hand); exit price taken as the stop.");
                trades.save(t);
                return;
            }
        }
        Optional<StockQuoteService.Quote> q = quote.apply(t.getSymbol());
        if (q.isEmpty()) return;
        double price = q.get().price();
        String reason = null;
        if (price <= t.getStopLoss()) reason = "STOP";
        else if (price >= t.getTarget()) reason = "TARGET";
        else if (q.get().daily().size() >= MIN_CANDLES) {
            ServerSignalEngine.Signal sig = engine.analyze(q.get().daily());
            if ("SHORT".equals(sig.direction()) && sig.confidence() >= a.getMinConfidence()) reason = "SIGNAL";
        }
        if (reason == null) return;
        if (t.isLive()) exitLive(s, t, reason, price);
        else closePaper(t, reason, price);
        trades.save(t);
    }

    private void exitLive(Session s, StockBotTrade t, String reason, double price) {
        int qty = botHeld(s, t);
        if (t.getGttRuleId() != null) {
            try { angel.cancelGtt(s, t.getGttRuleId(), t.getSymbolToken()); }
            catch (AngelOneException e) { log.info("[StockBot] GTT {} not cancelled: {}", t.getGttRuleId(), e.getMessage()); }
        }
        if (qty > 0) {
            t.setSellOrderId(angel.placeDeliveryMarketOrder(s, scrip(t), "SELL", qty));
        }
        close(t, reason, price);
        trades.save(t);
    }

    /** The bot's own shares still held: never more than it bought, never the user's earlier shares. */
    private int botHeld(Session s, StockBotTrade t) {
        int held = angel.heldQuantity(s, t.getTradingSymbol());
        return Math.max(0, Math.min(t.getQuantity(), held - t.getHeldBefore()));
    }

    private void closePaper(StockBotTrade t, String reason, double price) { close(t, reason, price); }

    private void close(StockBotTrade t, String reason, double price) {
        t.setStatus(StockBotTrade.CLOSED);
        t.setExitReason(reason);
        t.setExitPrice(round2(price));
        t.setPnl(round2((price - t.getEntryPrice()) * t.getQuantity()));
        t.setClosedAt(clock.instant());
    }

    private static Scrip scrip(StockBotTrade t) { return new Scrip(t.getTradingSymbol(), t.getSymbolToken()); }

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
            }
            accounts.save(a);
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
}
