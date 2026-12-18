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

    // Monday 21 Dec 2026, 11:00 IST.
    private static final Instant MONDAY_11_IST = Instant.parse("2026-12-21T05:30:00Z");
    private static final String TOTP_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    private StockBotAccountRepository accounts;
    private StockBotTradeRepository tradeRepo;
    private UserRepository users;
    private AngelOneClient angel;
    private StockQuoteService quotes;
    private ServerSignalEngine engine;
    private StockBotService bot;

    private final List<StockBotTrade> store = new ArrayList<>();
    private final Set<String> favorites = new HashSet<>();
    private StockBotAccount account;
    private final Session session = new Session("key", "jwt", "ref");
    private final Scrip sbin = new Scrip("SBIN-EQ", "3045");

    @BeforeEach
    void setUp() {
        accounts = mock(StockBotAccountRepository.class);
        tradeRepo = mock(StockBotTradeRepository.class);
        users = mock(UserRepository.class);
        angel = mock(AngelOneClient.class);
        quotes = mock(StockQuoteService.class);
        engine = mock(ServerSignalEngine.class);
        CredentialEncryptionService enc = mock(CredentialEncryptionService.class);
        when(enc.encrypt(anyString(), anyString())).thenAnswer(i -> "enc:" + i.getArgument(0));
        when(enc.decrypt(anyString(), anyString())).thenAnswer(i -> ((String) i.getArgument(0)).substring(4));

        account = new StockBotAccount();
        account.setId("acc1");
        account.setUserId("u1");
        account.setBotEnabled(true);
        account.setMaxPerTradeInr(5000);
        account.setMinConfidence(70);
        when(accounts.findByUserId("u1")).thenAnswer(i -> Optional.of(account));
        when(accounts.save(any())).thenAnswer(i -> i.getArgument(0));

        when(tradeRepo.save(any())).thenAnswer(i -> {
            StockBotTrade t = i.getArgument(0);
            if (t.getId() == null) { t.setId("t" + (store.size() + 1)); store.add(t); }
            return t;
        });
        when(tradeRepo.findByUserIdAndStatus(anyString(), anyString())).thenAnswer(i -> store.stream()
            .filter(t -> t.getUserId().equals(i.getArgument(0)) && t.getStatus().equals(i.getArgument(1))).toList());
        when(tradeRepo.findByUserIdAndStatusAndClosedAtAfter(anyString(), anyString(), any())).thenAnswer(i -> store.stream()
            .filter(t -> t.getStatus().equals(i.getArgument(1)) && t.getClosedAt() != null
                && t.getClosedAt().isAfter(i.getArgument(2))).toList());
        when(tradeRepo.existsByUserIdAndLiveTrueAndStatus(anyString(), anyString())).thenAnswer(i -> store.stream()
            .anyMatch(t -> t.isLive() && t.getStatus().equals(i.getArgument(1))));
        when(tradeRepo.findById(anyString())).thenAnswer(i -> store.stream().filter(t -> t.getId().equals(i.getArgument(0))).findFirst());

        User user = new User();
        user.setFavoriteStocks(favorites);
        when(users.findById("u1")).thenReturn(Optional.of(user));

        bot = new StockBotService(accounts, tradeRepo, users, enc, angel, quotes, engine, mock(ShutdownState.class));
        bot.setClock(Clock.fixed(MONDAY_11_IST, ZoneOffset.UTC));
    }

    private void quote(String sym, double price) {
        List<Candle> daily = new ArrayList<>();
        for (int i = 0; i < 80; i++) daily.add(new Candle(i, price, price, price, price, 1000));
        when(quotes.quote(sym)).thenReturn(Optional.of(
            new StockQuoteService.Quote(sym, daily, price, MONDAY_11_IST.getEpochSecond() - 60)));
    }

    private void signal(String direction, double confidence, double sl, double t1) {
        when(engine.analyze(any(List.class))).thenReturn(new ServerSignalEngine.Signal(direction,
            direction.equals("LONG") ? "BUY" : direction.equals("SHORT") ? "SELL" : "NEUTRAL",
            confidence, 0, sl, t1, t1 * 1.02, t1 * 1.04, 0, 0, 0));
    }

    private ZonedDateTime at(String isoInstant) {
        return Instant.parse(isoInstant).atZone(StockBotService.IST);
    }

    private void goLive() {
        account.setLive(true);
        account.setClientCode("A123");
        account.setEncryptedApiKey("enc:key");
        account.setEncryptedPin("enc:1234");
        account.setEncryptedTotpSecret("enc:" + TOTP_SECRET);
        when(angel.login(eq("key"), eq("A123"), eq("1234"), anyString())).thenReturn(session);
    }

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

    // ── Live ────────────────────────────────────────────────

    @Test
    void liveBuyPlacesADeliveryOrderThenAGttStopLoss() {
        goLive();
        favorites.add("SBIN");
        quote("SBIN", 800);
        signal("LONG", 80, 780, 830);
        when(angel.findNseEquity(session, "SBIN")).thenReturn(Optional.of(sbin));
        when(angel.heldQuantity(session, "SBIN-EQ")).thenReturn(10);   // the user's own 10 shares
        when(angel.placeDeliveryMarketOrder(session, sbin, "BUY", 6)).thenReturn("OID1");
        when(angel.orderStatus(session, "OID1")).thenReturn(new AngelOneClient.OrderStatus("complete", 801.5, ""));
        when(angel.createStopLossGtt(eq(session), eq(sbin), eq(6), any(), any())).thenReturn("GTT9");

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        StockBotTrade t = store.get(0);
        assertThat(t.isLive()).isTrue();
        assertThat(t.getHeldBefore()).isEqualTo(10);
        assertThat(t.getEntryPrice()).isEqualTo(801.5);
        assertThat(t.isEntryConfirmed()).isTrue();
        assertThat(t.getGttRuleId()).isEqualTo("GTT9");
        verify(angel).createStopLossGtt(session, sbin, 6, new BigDecimal("780.00"), new BigDecimal("772.2"));
        verify(angel, times(1)).login(any(), any(), any(), any());
    }

    @Test
    void aRejectedLiveBuyIsMarkedFailedWithAngelOnesReason() {
        goLive();
        favorites.add("SBIN");
        quote("SBIN", 800);
        signal("LONG", 80, 780, 830);
        when(angel.findNseEquity(session, "SBIN")).thenReturn(Optional.of(sbin));
        when(angel.placeDeliveryMarketOrder(session, sbin, "BUY", 6)).thenReturn("OID1");
        when(angel.orderStatus(session, "OID1"))
            .thenReturn(new AngelOneClient.OrderStatus("rejected", 0, "Order from unregistered IP"));

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        assertThat(store.get(0).getStatus()).isEqualTo(StockBotTrade.FAILED);
        assertThat(store.get(0).getNote()).contains("unregistered IP");
        verify(angel, never()).createStopLossGtt(any(), any(), anyInt(), any(), any());
    }

    @Test
    void aLiveTradeTheGttAlreadySoldIsClosedWithoutSellingAgain() {
        goLive();
        StockBotTrade t = liveTrade();
        when(angel.heldQuantity(session, "SBIN-EQ")).thenReturn(10);   // back to the user's own 10

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        assertThat(t.getStatus()).isEqualTo(StockBotTrade.CLOSED);
        assertThat(t.getExitReason()).isEqualTo("BROKER_STOP");
        assertThat(t.getPnl()).isEqualTo(-60.0);                       // (780 - 800) x 3
        verify(angel, never()).placeDeliveryMarketOrder(any(), any(), eq("SELL"), anyInt());
    }

    @Test
    void aLiveTargetSellsOnlyTheBotsSharesAndCancelsTheGtt() {
        goLive();
        StockBotTrade t = liveTrade();
        when(angel.heldQuantity(session, "SBIN-EQ")).thenReturn(13);
        quote("SBIN", 835);
        when(angel.placeDeliveryMarketOrder(session, sbin, "SELL", 3)).thenReturn("SELL1");

        bot.runFor(account, at("2026-12-21T05:30:00Z"));

        verify(angel).cancelGtt(session, "GTT9", "3045");
        verify(angel).placeDeliveryMarketOrder(session, sbin, "SELL", 3);
        assertThat(t.getExitReason()).isEqualTo("TARGET");
        assertThat(t.getSellOrderId()).isEqualTo("SELL1");
        assertThat(t.getPnl()).isEqualTo(105.0);
    }

    private StockBotTrade liveTrade() {
        StockBotTrade t = new StockBotTrade();
        t.setId("L1");
        t.setUserId("u1");
        t.setLive(true);
        t.setSymbol("SBIN");
        t.setTradingSymbol("SBIN-EQ");
        t.setSymbolToken("3045");
        t.setQuantity(3);
        t.setHeldBefore(10);
        t.setEntryPrice(800);
        t.setEntryConfirmed(true);
        t.setStopLoss(780);
        t.setTarget(830);
        t.setGttRuleId("GTT9");
        store.add(t);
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
    void turningOnLiveTradingNeedsThePin() {
        goLive();
        account.setLive(false);
        when(angel.funds(session)).thenReturn(new ObjectMapper().createObjectNode());

        assertThatThrownBy(() -> bot.updateSettings("u1", new StockBotService.SettingsRequest(null, true, null, null, null, null, "9999", null)))
            .hasMessageContaining("PIN");
        assertThat(account.isLive()).isFalse();

        bot.updateSettings("u1", new StockBotService.SettingsRequest(null, true, null, null, null, null, "1234", null));
        assertThat(account.isLive()).isTrue();

        assertThatThrownBy(() -> bot.updateSettings("u1", new StockBotService.SettingsRequest(null, null, 100.0, null, null, null, null, null)))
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
        assertThatThrownBy(() -> bot.updateSettings("u1", new StockBotService.SettingsRequest(null, null, null, null, null, null, null, "ALL_NSE")))
            .isInstanceOf(IllegalArgumentException.class);

        bot.updateSettings("u1", new StockBotService.SettingsRequest(null, null, null, null, null, null, null, "STARRED_NIFTY100"));
        assertThat(account.scansNifty100()).isTrue();
        assertThat(account.getLastScanAt()).isNull();
        assertThat(bot.view("u1")).containsEntry("watchList", "STARRED_NIFTY100").containsEntry("scanSize", 100);
    }
}
