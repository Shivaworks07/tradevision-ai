package com.tradevision.service;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.tradevision.service.broker.dto.Candle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StockBotServiceTest {

    private static final Instant MONDAY_11_IST = StockBotTestKit.MONDAY_11_IST;
    private static final String TOTP_SECRET = StockBotTestKit.TOTP_SECRET;

    private StockBotTestKit kit;
    private StockBotAccountRepository accounts;
    private StockBotTradeRepository tradeRepo;
    private AngelOneClient angel;
    private StockQuoteService quotes;
    private ServerSignalEngine engine;
    private StockBotService bot;
    private List<StockBotTrade> store;
    private Set<String> favorites;
    private StockBotAccount account;
    private Session session;

    @BeforeEach
    void setUp() {
        kit = new StockBotTestKit();
        accounts = kit.accounts;
        tradeRepo = kit.trades;
        angel = kit.angel;
        quotes = kit.quotes;
        engine = kit.engine;
        store = kit.store;
        favorites = kit.favorites;
        account = kit.account;
        session = kit.session;
        bot = kit.newBot();
    }

    private void quote(String sym, double price) { kit.quote(sym, price); }

    private void signal(String direction, double confidence, double sl, double t1) { kit.signal(direction, confidence, sl, t1); }

    private ZonedDateTime at(String isoInstant) {
        return Instant.parse(isoInstant).atZone(StockBotService.IST);
    }

    private void goLive() { kit.goLive(); }

    /** Per-stock calls: the engine is told apart by each stock's (flat) price. */
    private final java.util.Map<Double, ServerSignalEngine.Signal> callsByPrice = new java.util.HashMap<>();

    private void stock(String sym, double price, double confidence) {
        quote(sym, price);
        callsByPrice.put(price, new ServerSignalEngine.Signal("LONG", "BUY", confidence, 0,
            price * 0.95, price * 1.05, price * 1.07, price * 1.09, 0, 0, 0));
        when(engine.analyze(any(List.class))).thenAnswer(i -> {
            List<Candle> c = i.getArgument(0);
            return callsByPrice.getOrDefault(c.get(0).close(), new ServerSignalEngine.Signal("NEUTRAL", "NEUTRAL", 40, 0, 0, 0, 0, 0, 0, 0, 0));
        });
    }

    // ── Paper ───────────────────────────────────────────────

    @Test
    void paperBuysAStarredStockOnAConfidentLongCall() {
        favorites.add("RELIANCE");
        quote("RELIANCE", 1200);
        signal("LONG", 78, 1150, 1260);

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        assertThat(store).hasSize(1);
        StockBotTrade t = store.get(0);
        assertThat(t.isLive()).isFalse();
        assertThat(t.getQuantity()).isEqualTo(4);            // floor(5000 / 1200)
        assertThat(t.getEntryPrice()).isEqualTo(1200);
        assertThat(t.getStopLoss()).isEqualTo(1150);
        assertThat(t.getTarget()).isEqualTo(1260);
        assertThat(t.getStatus()).isEqualTo(StockBotTrade.OPEN);
        verify(angel, never()).login(any(), any(), any(), any());
        assertThat(account.getLastRunNote()).contains("bought 1");
    }

    @Test
    void skipsWeakCallsUnaffordableStocksAndStaleQuotes() {
        favorites.addAll(List.of("TCS", "MRF", "INFY"));
        quote("TCS", 3500);
        signal("LONG", 65, 3400, 3600);                  // under the 70% minimum
        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(store).isEmpty();

        signal("LONG", 80, 3400, 3600);
        quote("MRF", 130000);                            // one share costs more than ₹5,000
        when(quotes.quote("INFY")).thenReturn(Optional.of(new StockQuoteService.Quote("INFY", List.of(), 1500,
            MONDAY_11_IST.getEpochSecond() - 3600)));    // last trade an hour ago (holiday)
        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(store).extracting(StockBotTrade::getSymbol).containsExactly("TCS");
    }

    @Test
    void noNewBuysOutsideTheEntryWindowOrPastTheLimits() {
        favorites.addAll(List.of("A1", "A2", "A3", "A4"));
        for (String s : favorites) quote(s, 100);
        signal("LONG", 80, 95, 110);

        bot.runFor(account, at("2026-12-21T03:50:00Z"));        // 09:20 IST, opening rush
        assertThat(store).isEmpty();

        account.setMaxOpenTrades(2);
        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(store).hasSize(2);
        assertThat(account.getLastRunNote()).contains("bought 2");

        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(store).hasSize(2);
        assertThat(account.getLastRunNote()).contains("limit of 2 open trades");
    }

    @Test
    void theDailyLossLimitStopsNewBuys() {
        StockBotTrade loser = new StockBotTrade();
        loser.setUserId("u1");
        loser.setSymbol("X");
        loser.setStatus(StockBotTrade.CLOSED);
        loser.setPnl(-2500);
        loser.setClosedAt(MONDAY_11_IST.minusSeconds(600));
        store.add(loser);
        favorites.add("RELIANCE");
        quote("RELIANCE", 1200);
        signal("LONG", 80, 1150, 1260);

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        assertThat(store).hasSize(1);
        assertThat(account.getLastRunNote()).contains("Daily loss limit");
    }

    @Test
    void eachRunSaysWhatBlockedOrSkippedABuy() {
        favorites.addAll(List.of("TCS", "MRF", "INFY", "WIPRO"));
        stock("TCS", 3500, 65);                          // a buy call, under the 70% minimum
        stock("MRF", 130000, 80);                        // one share costs more than ₹5,000
        stock("INFY", 1500, 80);
        callsByPrice.put(1500.0, new ServerSignalEngine.Signal("NEUTRAL", "NEUTRAL", 40, 0, 0, 0, 0, 0, 0, 0, 0));
        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        assertThat(store).isEmpty();
        assertThat(account.getLastRunChecks()).extracting(StockBotAccount.RunCheck::getLevel, StockBotAccount.RunCheck::getText)
            .contains(
                org.assertj.core.groups.Tuple.tuple("SKIP", "1 buy call under your 70% confidence: TCS 65%."),
                org.assertj.core.groups.Tuple.tuple("SKIP", "One share costs more than your ₹5,000 per trade: MRF ₹130,000."),
                org.assertj.core.groups.Tuple.tuple("SKIP", "1 stock with no buy call right now."),
                org.assertj.core.groups.Tuple.tuple("SKIP", "1 stock without a fresh price or enough history."));
        // The details stay off the one-line note.
        assertThat(account.getLastRunNote()).doesNotContain("TCS 65%").contains("no new buys");
        assertThat(bot.view("u1")).containsKey("lastRunChecks");
    }

    @Test
    void aLimitThatStopsNewBuysIsMarkedBlock() {
        account.setBotEnabled(false);
        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(account.getLastRunChecks()).extracting(StockBotAccount.RunCheck::getLevel).containsExactly("BLOCK");

        account.setBotEnabled(true);
        bot.runFor(account, at("2026-12-21T09:45:00Z"));   // 15:15 IST, past the buying hours
        assertThat(account.getLastRunChecks()).extracting(StockBotAccount.RunCheck::getText)
            .anyMatch(t -> t.startsWith("Outside buying hours"));
    }

    private MarketContextService market(double close, double ema50, double change3m) {
        MarketContextService m = mock(MarketContextService.class);
        when(m.nifty()).thenReturn(Optional.of(new MarketContextService.Trend("NIFTY 50", close, close, ema50, 0, change3m, 0)));
        bot.setMarketContext(m);
        return m;
    }

    @Test
    void theNiftyTrendFilterStopsBuysWhileNiftyIsBelowItsAverage() {
        favorites.add("RELIANCE");
        quote("RELIANCE", 1200);
        signal("LONG", 80, 1150, 1260);
        market(24_000, 25_000, 0);

        // Off: the bot still buys, and says where NIFTY is.
        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(store).hasSize(1);
        assertThat(account.getLastRunChecks()).extracting(StockBotAccount.RunCheck::getText)
            .anyMatch(t -> t.startsWith("NIFTY is below its 50-day average (24,000 against 25,000)") && t.contains("filter is off"));

        store.clear();
        account.setNiftyTrendFilter(true);
        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(store).isEmpty();
        assertThat(account.getLastRunChecks()).extracting(StockBotAccount.RunCheck::getLevel, StockBotAccount.RunCheck::getText)
            .contains(org.assertj.core.groups.Tuple.tuple("BLOCK",
                "NIFTY is below its 50-day average (24,000 against 25,000): no new buys while the market filter is on."));
    }

    @Test
    void aMarketFilterThatCantReadNiftyBuysNothing() {
        favorites.add("RELIANCE");
        quote("RELIANCE", 1200);
        signal("LONG", 80, 1150, 1260);
        MarketContextService m = mock(MarketContextService.class);
        when(m.nifty()).thenReturn(Optional.empty());
        bot.setMarketContext(m);
        account.setStrengthFilter(true);

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        assertThat(store).isEmpty();
        assertThat(account.getLastRunChecks()).extracting(StockBotAccount.RunCheck::getLevel).contains("BLOCK");
    }

    @Test
    void theStrengthAndLiquidityFiltersSkipWeakAndThinStocks() {
        favorites.add("RELIANCE");
        quote("RELIANCE", 1200);                         // flat for months, 1,000 shares a day
        signal("LONG", 80, 1150, 1260);
        market(26_000, 25_000, 0.05);                    // NIFTY up 5% in 3 months

        account.setStrengthFilter(true);
        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(store).isEmpty();
        assertThat(account.getLastRunChecks()).extracting(StockBotAccount.RunCheck::getText)
            .contains("Buy calls weaker than NIFTY over 3 months (strength filter): RELIANCE -5.0%.");

        account.setStrengthFilter(false);
        account.setLiquidityFilter(true);
        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(store).isEmpty();
        assertThat(account.getLastRunChecks()).extracting(StockBotAccount.RunCheck::getText)
            .contains("Buy calls trading under ₹10 crore a day (liquidity filter): RELIANCE ₹0.1 crore.");

        account.setLiquidityFilter(false);
        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(store).hasSize(1);
    }

    @Test
    void theEventDayPauseStopsBuysOnAnRbiPolicyDay() {
        favorites.add("RELIANCE");
        quote("RELIANCE", 1200);
        signal("LONG", 80, 1150, 1260);
        account.setEventDayPause(true);
        kit.clock = java.time.Clock.fixed(Instant.parse("2027-02-05T05:30:00Z"), ZoneOffset.UTC);
        quote("RELIANCE", 1200);
        bot = kit.newBot();

        bot.runFor(account, at("2027-02-05T05:30:00Z"));        // Friday 11:00 IST

        assertThat(store).isEmpty();
        assertThat(account.getLastRunChecks()).extracting(StockBotAccount.RunCheck::getText)
            .contains("RBI policy decision today: no new buys (event-day pause).");
        assertThat(bot.updateSettings("u1", new StockBotService.SettingsRequest(null, null, null, null, null, null, null, null, null,
            true, true, true, false, true)).isEventDayPause()).isFalse();
        assertThat(account.isNiftyTrendFilter() && account.isStrengthFilter() && account.isLiquidityFilter()
            && account.isSkipLosingSetups()).isTrue();
    }

    @Test
    void theLosingSetupSwitchSkipsBuyCallsOfAKindThatHasBeenLosingLately() {
        favorites.add("RELIANCE");
        quote("RELIANCE", 1200);
        signal("LONG", 80, 1150, 1260);
        CallCalibrationService cal = mock(CallCalibrationService.class);
        var lately = new CallSimulator.Stats(64, 20, 40, 31.3, -0.21, -0.15);
        when(cal.losingLately("STOCK", "1d", "LONG", 80)).thenReturn(Optional.of(new com.tradevision.model.CallCalibration.Group(
            "STOCK", "1d", "LONG", "80+", 0, lately, lately, lately, lately)));
        bot.setCalibration(cal);

        // Off: the record is not used.
        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(store).hasSize(1);

        store.clear();
        account.setSkipLosingSetups(true);
        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(store).isEmpty();
        assertThat(account.getLastRunChecks()).extracting(StockBotAccount.RunCheck::getLevel, StockBotAccount.RunCheck::getText)
            .contains(org.assertj.core.groups.Tuple.tuple("SKIP", "Buy calls of a kind that has been losing lately "
                + "(80+% confidence: -0.21R a trade over 64 calls in the last 90 days; past-record filter): RELIANCE 80%."));
    }

    @Test
    void paperTradesCloseAtTheStopTheTargetOrAConfidentSellCall() {
        StockBotTrade a = paperTrade("AAA", 100, 95, 110);
        StockBotTrade b = paperTrade("BBB", 100, 95, 110);
        StockBotTrade c = paperTrade("CCC", 100, 95, 110);
        quote("AAA", 94.5);
        quote("BBB", 111);
        quote("CCC", 101);
        signal("SHORT", 82, 0, 0);

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        assertThat(a.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(a.getExitReason()).isEqualTo("STOP");
        assertThat(a.getPnl()).isEqualTo(-11.0);                 // (94.5 - 100) x 2
        assertThat(b.getExitReason()).isEqualTo("TARGET");
        assertThat(b.getPnl()).isEqualTo(22.0);
        assertThat(c.getExitReason()).isEqualTo("SIGNAL");
    }

    private StockBotTrade paperTrade(String sym, double entry, double sl, double target) {
        StockBotTrade t = new StockBotTrade();
        t.setId("p" + store.size());
        t.setUserId("u1");
        t.setSymbol(sym);
        t.setQuantity(2);
        t.setEntryPrice(entry);
        t.setEntryConfirmed(true);
        t.setStopLoss(sl);
        t.setTarget(target);
        store.add(t);
        return t;
    }

    // ── Live (the order lifecycle is in StockBotLiveOrdersTest) ──

    private StockBotTrade liveTrade() {
        StockBotTrade t = kit.liveTrade();
        quote("SBIN", 805);
        signal("WAIT", 45, 0, 0);
        return t;
    }

    @Test
    void anExpiredSessionSignsInAgainOnce() {
        goLive();
        liveTrade();
        when(angel.heldQuantity(session, "SBIN-EQ"))
            .thenThrow(new AngelOneException("Invalid Token", "AG8001", true))
            .thenReturn(13);

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        verify(angel, times(2)).login(any(), any(), any(), any());
    }

    @Test
    void aRefusedSignInPausesTheBot() {
        goLive();
        liveTrade();
        when(angel.login(any(), any(), any(), any())).thenThrow(new AngelOneException("Invalid totp", "AB1050", false));

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        assertThat(account.isBotEnabled()).isFalse();
        assertThat(account.getLastError()).contains("Invalid totp").contains("paused");
    }

    // ── Account ─────────────────────────────────────────────

    @Test
    void connectSavesEncryptedDetailsOnlyAfterAngelOneAcceptsThem() {
        when(angel.login(eq("key-1"), eq("A123"), eq("1234"), anyString()))
            .thenThrow(new AngelOneException("Invalid PIN", "AB1007", false));
        assertThatThrownBy(() -> bot.connect("u1", new StockBotService.ConnectRequest("a123", "key-1", "1234", TOTP_SECRET)))
            .hasMessageContaining("Invalid PIN");
        verify(accounts, never()).save(any());

        when(angel.login(eq("key-3"), any(), any(), anyString()))
            .thenThrow(new AngelOneException(AngelOneClient.UNREACHABLE, "", false));
        assertThatThrownBy(() -> bot.connect("u1", new StockBotService.ConnectRequest("A123", "key-3", "1234", TOTP_SECRET)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Could not reach Angel One. Try again in a minute.");
        verify(accounts, never()).save(any());

        when(angel.login(eq("key-2"), eq("A123"), eq("1234"), anyString())).thenReturn(session);
        when(angel.profile(session)).thenReturn(new ObjectMapper().createObjectNode().put("name", "RAVI K"));
        StockBotAccount saved = bot.connect("u1", new StockBotService.ConnectRequest("a123", "key-2", "1234", TOTP_SECRET));

        assertThat(saved.getClientCode()).isEqualTo("A123");
        assertThat(saved.getEncryptedPin()).isEqualTo("enc:1234");
        assertThat(saved.getEncryptedTotpSecret()).isEqualTo("enc:" + TOTP_SECRET);
        assertThat(saved.getKeyHint()).isEqualTo("ey-2");
        assertThat(saved.getAccountName()).isEqualTo("RAVI K");

        assertThatThrownBy(() -> bot.connect("u1", new StockBotService.ConnectRequest("A123", "key-2", "12", TOTP_SECRET)))
            .hasMessageContaining("PIN");
        assertThatThrownBy(() -> bot.connect("u1", new StockBotService.ConnectRequest("A123", "key-2", "1234", "hello!")))
            .hasMessageContaining("authenticator secret");
    }

    @Test
    void tooManySignInAttemptsAreRefusedBeforeAngelOneIsCalled() {
        org.mockito.Mockito.doThrow(new IllegalStateException("Too many Angel One sign-in attempts. Wait 15 minutes and try again."))
            .when(kit.safety).checkConnectRate("u1");
        assertThatThrownBy(() -> bot.connect("u1", new StockBotService.ConnectRequest("A123", "key-2", "1234", TOTP_SECRET)))
            .hasMessageContaining("Too many");
        verify(angel, never()).login(any(), any(), any(), any());
    }

    @Test
    void liveBuysPauseWhenTheAccountIndexIsNotConfirmed() {
        goLive();
        when(kit.safety.liveBuysAllowed()).thenReturn(false);
        quote("SBIN", 800);
        signal("BUY", 82, 780, 830);
        bot.runFor(account, at("2026-12-21T05:30:00Z"));
        assertThat(store).isEmpty();
        assertThat(account.getLastRunNote()).contains("Live buys paused");
    }

    @Test
    void turningOnLiveTradingNeedsThePinAndTheEmailedCode() {
        goLive();
        account.setLive(false);
        when(angel.funds(session)).thenReturn(new ObjectMapper().createObjectNode());

        assertThatThrownBy(() -> bot.updateSettings("u1", new StockBotService.SettingsRequest(null, true, null, null, null, null, "9999", null, null)))
            .hasMessageContaining("PIN");
        assertThat(account.isLive()).isFalse();

        // The right PIN but a wrong or missing emailed code keeps paper mode.
        org.mockito.Mockito.doThrow(new IllegalArgumentException("Invalid code."))
            .when(kit.safety).verifyLiveOtp("u1", null);
        assertThatThrownBy(() -> bot.updateSettings("u1", new StockBotService.SettingsRequest(null, true, null, null, null, null, "1234", null, null)))
            .hasMessage("Invalid code.");
        assertThat(account.isLive()).isFalse();

        bot.updateSettings("u1", new StockBotService.SettingsRequest(null, true, null, null, null, null, "1234", null, "482913"));
        assertThat(account.isLive()).isTrue();
        verify(kit.safety).verifyLiveOtp("u1", "482913");
        verify(kit.safety, org.mockito.Mockito.atLeastOnce()).checkSignInCheckRate("u1");

        assertThatThrownBy(() -> bot.updateSettings("u1", new StockBotService.SettingsRequest(null, null, 100.0, null, null, null, null, null, null)))
            .hasMessageContaining("between 500 and 200000");
    }

    @Test
    void disconnectIsRefusedWhileLiveTradesAreOpen() {
        goLive();
        liveTrade();
        assertThatThrownBy(() -> bot.disconnect("u1")).isInstanceOf(IllegalStateException.class);

        store.clear();
        bot.disconnect("u1");
        assertThat(account.hasCredentials()).isFalse();
        assertThat(account.isLive()).isFalse();
        assertThat(account.isBotEnabled()).isFalse();
    }

    @Test
    void marketHours() {
        assertThat(StockBotService.inSession(at("2026-12-21T03:44:00Z"))).isFalse();  // 09:14 Mon
        assertThat(StockBotService.inSession(at("2026-12-21T03:45:00Z"))).isTrue();   // 09:15
        assertThat(StockBotService.inSession(at("2026-12-21T10:00:00Z"))).isFalse();  // 15:30
        assertThat(StockBotService.inSession(at("2026-12-19T05:30:00Z"))).isFalse();  // Saturday
        assertThat(StockBotService.entryWindow(at("2026-12-21T09:45:00Z"))).isFalse(); // 15:15
        assertThat(StockBotService.entryWindow(at("2026-12-21T09:30:00Z"))).isTrue();  // 15:00
    }

    // ── Nifty 100 scan ──────────────────────────────────────

    @Test
    void theScanBuysTheStrongestNifty100CallsAndSaysWhereTheyCameFrom() {
        account.setWatchList(StockBotAccount.WATCH_STARRED_NIFTY100);
        account.setMaxOpenTrades(2);
        stock("SBIN", 800, 75);
        stock("INFY", 1500, 90);
        stock("TCS", 3000, 80);

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        assertThat(store).extracting(StockBotTrade::getSymbol).containsExactly("INFY", "TCS");
        assertThat(store).allSatisfy(t -> assertThat(t.getSource()).isEqualTo("NIFTY100"));
        assertThat(account.getLastScanAt()).isEqualTo(MONDAY_11_IST);
        assertThat(account.getLastRunNote()).contains("Checked 100 stocks (starred + Nifty 100)").contains("bought 2");
    }

    @Test
    void starredStocksAreCheckedEveryRunButTheScanAtMostEvery15Minutes() {
        account.setWatchList(StockBotAccount.WATCH_STARRED_NIFTY100);
        favorites.add("ZEEL");
        quote("ZEEL", 120);
        quote("INFY", 1500);
        signal("WAIT", 40, 0, 0);

        bot.runFor(account, at("2026-12-21T05:30:00Z"));          // 11:00 — scan
        bot.runFor(account, at("2026-12-21T05:35:00Z"));          // 11:05 — starred only
        assertThat(account.getLastRunNote()).contains("Checked 1 starred stock;");
        bot.runFor(account, at("2026-12-21T05:45:00Z"));          // 11:15 — scan again

        verify(quotes, times(3)).quote("ZEEL");
        verify(quotes, times(2)).quote("INFY");
    }

    @Test
    void aStarredStockWinsATieWithAScannedOne() {
        account.setWatchList(StockBotAccount.WATCH_STARRED_NIFTY100);
        account.setMaxOpenTrades(1);
        favorites.add("ZEEL");
        stock("ZEEL", 120, 80);
        stock("HDFCBANK", 1700, 80);

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        assertThat(store).singleElement().satisfies(t -> {
            assertThat(t.getSymbol()).isEqualTo("ZEEL");
            assertThat(t.getSource()).isEqualTo("STARRED");
        });
    }

    @Test
    void starredOnlyNeverScans() {
        quote("INFY", 1500);
        signal("LONG", 90, 1400, 1600);

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        verify(quotes, never()).quote("INFY");
        assertThat(account.getLastRunNote()).contains("Star stocks");
    }

    @Test
    void theWatchListSettingIsCheckedAndAChangeScansOnTheNextRun() {
        account.setLastScanAt(MONDAY_11_IST);
        assertThatThrownBy(() -> bot.updateSettings("u1", new StockBotService.SettingsRequest(null, null, null, null, null, null, null, "ALL_NSE", null)))
            .isInstanceOf(IllegalArgumentException.class);

        bot.updateSettings("u1", new StockBotService.SettingsRequest(null, null, null, null, null, null, null, "STARRED_NIFTY100", null));
        assertThat(account.scansNifty100()).isTrue();
        assertThat(account.getLastScanAt()).isNull();
        assertThat(bot.view("u1")).containsEntry("watchList", "STARRED_NIFTY100").containsEntry("scanSize", 100);
    }
}
