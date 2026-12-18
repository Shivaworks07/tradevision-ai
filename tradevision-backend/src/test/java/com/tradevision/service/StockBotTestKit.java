package com.tradevision.service;

import com.tradevision.config.ShutdownState;
import com.tradevision.model.StockBotAccount;
import com.tradevision.model.StockBotTrade;
import com.tradevision.model.User;
import com.tradevision.repository.StockBotAccountRepository;
import com.tradevision.repository.StockBotTradeRepository;
import com.tradevision.repository.UserRepository;
import com.tradevision.service.angelone.AngelOneClient;
import com.tradevision.service.angelone.AngelOneClient.OrderInfo;
import com.tradevision.service.angelone.AngelOneClient.Scrip;
import com.tradevision.service.angelone.AngelOneClient.Session;
import com.tradevision.service.angelone.AngelOneException;
import com.tradevision.service.broker.dto.Candle;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An in-memory world for stock bot tests: the trade and account collections, the distributed
 * lock, and a fake Angel One with a real order book, holdings and GTT rules. Each piece can be
 * made to fail the way the real one does (a lost reply, an outage, a refusal).
 */
class StockBotTestKit {

    static final Instant MONDAY_11_IST = Instant.parse("2026-12-21T05:30:00Z");
    static final String TOTP_SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    final List<StockBotTrade> store = new CopyOnWriteArrayList<>();
    final Set<String> favorites = new HashSet<>();
    final StockBotAccount account = new StockBotAccount();
    final Session session = new Session("key", "jwt", "ref");
    final Scrip sbin = new Scrip("SBIN-EQ", "3045");

    final StockBotAccountRepository accounts = mock(StockBotAccountRepository.class);
    final StockBotTradeRepository trades = mock(StockBotTradeRepository.class);
    final UserRepository users = mock(UserRepository.class);
    final AngelOneClient angel = mock(AngelOneClient.class);
    final StockQuoteService quotes = mock(StockQuoteService.class);
    final ServerSignalEngine engine = mock(ServerSignalEngine.class);
    final CredentialEncryptionService enc = mock(CredentialEncryptionService.class);
    final StockBotSafety safety = mock(StockBotSafety.class);
    final FakeLocks locks = new FakeLocks();
    final FakeBroker broker = new FakeBroker();

    /** When set, the next {@code n} saves of a stock bot trade fail as if MongoDB were down. */
    final AtomicInteger failNextSaves = new AtomicInteger();
    /** When >= 0, this many more saves succeed and the one after fails (then saves work again). */
    final AtomicInteger failSaveAfter = new AtomicInteger(-1);
    Clock clock = Clock.fixed(MONDAY_11_IST, ZoneOffset.UTC);

    StockBotTestKit() {
        when(enc.encrypt(anyString(), anyString())).thenAnswer(i -> "enc:" + i.getArgument(0));
        when(enc.decrypt(anyString(), anyString())).thenAnswer(i -> ((String) i.getArgument(0)).substring(4));

        account.setId("acc1");
        account.setUserId("u1");
        account.setBotEnabled(true);
        account.setMaxPerTradeInr(5000);
        account.setMinConfidence(70);
        when(accounts.findByUserId("u1")).thenAnswer(i -> Optional.of(account));
        when(accounts.findByBotEnabledTrue()).thenAnswer(i -> account.isBotEnabled() ? List.of(account) : List.of());
        when(accounts.save(any())).thenAnswer(i -> i.getArgument(0));

        when(trades.save(any())).thenAnswer(i -> {
            if (failSaveAfter.get() == 0) {
                failSaveAfter.set(-1);
                throw new org.springframework.dao.DataAccessResourceFailureException("MongoDB unavailable");
            }
            if (failSaveAfter.get() > 0) failSaveAfter.decrementAndGet();
            if (failNextSaves.get() > 0) {
                failNextSaves.decrementAndGet();
                throw new org.springframework.dao.DataAccessResourceFailureException("MongoDB unavailable");
            }
            StockBotTrade t = i.getArgument(0);
            if (t.getId() == null) t.setId("t" + (store.size() + 1));
            if (store.stream().noneMatch(x -> x == t)) store.add(t);
            return t;
        });
        when(trades.findByUserIdAndStatus(anyString(), anyString())).thenAnswer(i -> store.stream()
            .filter(t -> t.getUserId().equals(i.getArgument(0)) && t.getStatus().equals(i.getArgument(1))).toList());
        when(trades.findByUserIdAndStatusIn(anyString(), any())).thenAnswer(i -> {
            Collection<String> st = i.getArgument(1);
            return store.stream().filter(t -> t.getUserId().equals(i.getArgument(0)) && st.contains(t.getStatus())).toList();
        });
        when(trades.findByStatusIn(any())).thenAnswer(i -> {
            Collection<String> st = i.getArgument(0);
            return store.stream().filter(t -> st.contains(t.getStatus())).toList();
        });
        when(trades.findByUserIdAndStatusAndClosedAtAfter(anyString(), anyString(), any())).thenAnswer(i -> store.stream()
            .filter(t -> t.getStatus().equals(i.getArgument(1)) && t.getClosedAt() != null
                && t.getClosedAt().isAfter(i.getArgument(2))).toList());
        when(trades.existsByUserIdAndLiveTrueAndStatusIn(anyString(), any())).thenAnswer(i -> {
            Collection<String> st = i.getArgument(1);
            return store.stream().anyMatch(t -> t.isLive() && st.contains(t.getStatus()));
        });
        when(trades.existsByBuyOrderIdOrSellOrderId(anyString(), anyString())).thenAnswer(i -> store.stream()
            .anyMatch(t -> i.getArgument(0).equals(t.getBuyOrderId()) || i.getArgument(1).equals(t.getSellOrderId())));
        when(trades.findById(anyString())).thenAnswer(i -> store.stream().filter(t -> t.getId().equals(i.getArgument(0))).findFirst());
        // The atomic claim, as MongoDB's single-document update makes it: one winner per trade.
        when(trades.transition(anyString(), anyString(), anyString())).thenAnswer(i -> {
            synchronized (store) {
                Optional<StockBotTrade> t = store.stream().filter(x -> x.getId().equals(i.getArgument(0))).findFirst();
                if (t.isEmpty() || !t.get().getStatus().equals(i.getArgument(1))) return false;
                t.get().setStatus(i.getArgument(2));
                t.get().setStatusChangedAt(clock.instant());
                return true;
            }
        });

        when(safety.liveBuysAllowed()).thenReturn(true);

        User user = new User();
        user.setFavoriteStocks(favorites);
        when(users.findById("u1")).thenReturn(Optional.of(user));
        broker.wire();
    }

    StockBotService newBot() {
        StockBotOrders orders = new StockBotOrders(angel, trades);
        StockBotService bot = new StockBotService(accounts, trades, users, enc, angel, quotes, engine,
            mock(ShutdownState.class), orders, locks, safety);
        bot.setClock(clock);
        return bot;
    }

    void goLive() {
        account.setLive(true);
        account.setClientCode("A123");
        account.setEncryptedApiKey("enc:key");
        account.setEncryptedPin("enc:1234");
        account.setEncryptedTotpSecret("enc:" + TOTP_SECRET);
        when(angel.login(any(), any(), any(), any())).thenReturn(session);
    }

    void quote(String sym, double price) {
        List<Candle> daily = new ArrayList<>();
        for (int i = 0; i < 80; i++) daily.add(new Candle(i, price, price, price, price, 1000));
        when(quotes.quote(sym)).thenReturn(Optional.of(
            new StockQuoteService.Quote(sym, daily, price, clock.instant().getEpochSecond() - 60)));
    }

    void signal(String direction, double confidence, double sl, double t1) {
        when(engine.analyze(any(List.class))).thenReturn(new ServerSignalEngine.Signal(direction,
            direction.equals("LONG") ? "BUY" : direction.equals("SHORT") ? "SELL" : "NEUTRAL",
            confidence, 0, sl, t1, t1 * 1.02, t1 * 1.04, 0, 0, 0));
    }

    /** An OPEN live trade of 3 SBIN bought at 800, stop 780, target 830, with GTT9; the user also holds 10. */
    StockBotTrade liveTrade() {
        StockBotTrade t = new StockBotTrade();
        t.setId("L1");
        t.setUserId("u1");
        t.setLive(true);
        t.setSymbol("SBIN");
        t.setTradingSymbol("SBIN-EQ");
        t.setSymbolToken("3045");
        t.setRequestedQuantity(3);
        t.setQuantity(3);
        t.setHeldBefore(10);
        t.setEntryPrice(800);
        t.setEntryConfirmed(true);
        t.setStopLoss(780);
        t.setTarget(830);
        t.setGttRuleId("GTT9");
        t.setStatus(StockBotTrade.OPEN);
        store.add(t);
        broker.held = 13;
        broker.gtts.put("GTT9", 3);
        return t;
    }

    void at(String iso) { clock = Clock.fixed(Instant.parse(iso), ZoneOffset.UTC); }

    // ── Fake Angel One ──────────────────────────────────────

    /** What placing an order does: fill it, lose the reply, refuse it, ... */
    enum Place { FILL, PARTIAL_THEN_CANCEL, STAY_OPEN, REJECT_LATER, REFUSE, ACCEPT_BUT_LOSE_REPLY, LOSE_BEFORE_REACHING }

    class FakeBroker {
        final Map<String, OrderInfo> book = new LinkedHashMap<>();
        final Map<String, Integer> gtts = new HashMap<>();
        final List<String> placed = new CopyOnWriteArrayList<>();
        int held = 0;                 // SBIN-EQ shares in the account
        double fillPrice = 801.5;
        int partialFill = 0;
        Place buy = Place.FILL;
        Place sell = Place.FILL;
        boolean orderBookDown = false;
        /** Angel One last prices by trading symbol; unset ones follow the quote. */
        final Map<String, Double> ltp = new java.util.HashMap<>();
        boolean ltpDown = false;
        /** The order book goes down right after the next order is accepted. */
        boolean bookDownAfterPlace = false;
        boolean gttCreateFails = false;
        boolean gttCancelFails = false;
        int nextId = 1;

        void wire() {
            when(angel.findNseEquity(any(), anyString())).thenAnswer(i -> Optional.of(sbin));
            // Angel One's price: set per listing, else the same as the quote, or 0 when "down".
            when(angel.ltp(any(), anyString(), anyString())).thenAnswer(i -> {
                if (ltpDown) return 0.0;
                String ts = i.getArgument(1);
                if (ltp.containsKey(ts)) return ltp.get(ts);
                return quotes.quote(ts.replace("-EQ", "")).map(StockQuoteService.Quote::price).orElse(0.0);
            });
            when(angel.heldQuantity(any(), anyString())).thenAnswer(i -> {
                if (orderBookDown) throw new AngelOneException(AngelOneClient.UNREACHABLE, "", false, true);
                return held;
            });
            when(angel.orders(any())).thenAnswer(i -> {
                if (orderBookDown) throw new AngelOneException(AngelOneClient.UNREACHABLE, "", false, true);
                return new ArrayList<>(book.values());
            });
            when(angel.placeDeliveryLimitOrder(any(), any(), anyString(), anyInt(), any(), any())).thenAnswer(i -> {
                String side = i.getArgument(2);
                int qty = i.getArgument(3);
                Place how = "BUY".equals(side) ? buy : sell;
                placed.add(side + " " + qty);
                if (how == Place.REFUSE) throw new AngelOneException("Insufficient funds", "AB4008", false);
                if (how == Place.LOSE_BEFORE_REACHING) throw new AngelOneException(AngelOneClient.UNREACHABLE, "", false, true);
                String id = "O" + nextId++;
                int filled = switch (how) {
                    case FILL, ACCEPT_BUT_LOSE_REPLY -> qty;
                    case PARTIAL_THEN_CANCEL -> partialFill;
                    default -> 0;
                };
                String status = switch (how) {
                    case FILL, ACCEPT_BUT_LOSE_REPLY -> "complete";
                    case PARTIAL_THEN_CANCEL -> "cancelled";
                    case REJECT_LATER -> "rejected";
                    default -> "open";
                };
                String tag = i.getArgument(5);
                book.put(id, order(id, status, side, qty, filled, filled > 0 ? fillPrice : 0, tag == null ? "" : tag));
                held += "BUY".equals(side) ? filled : -filled;
                if (bookDownAfterPlace) orderBookDown = true;
                if (how == Place.ACCEPT_BUT_LOSE_REPLY) throw new AngelOneException(AngelOneClient.UNREACHABLE, "", false, true);
                return id;
            });
            when(angel.createStopLossGtt(any(), any(), anyInt(), any(BigDecimal.class), any(BigDecimal.class))).thenAnswer(i -> {
                if (gttCreateFails) throw new AngelOneException("GTT rejected", "AB9000", false);
                String id = "G" + nextId++;
                gtts.put(id, i.getArgument(2));
                return id;
            });
            doAnswer(i -> {
                if (gttCancelFails) throw new AngelOneException("Rule already triggered", "AB9001", false);
                gtts.remove((String) i.getArgument(1));
                return null;
            }).when(angel).cancelGtt(any(), anyString(), anyString());
            doAnswer(i -> {
                String id = i.getArgument(2);
                OrderInfo o = book.get(id);
                book.put(id, order(id, "cancelled", o.side(), o.quantity(), o.filled(), o.averagePrice(), o.orderTag()));
                return null;
            }).when(angel).cancelOrder(any(), any(), anyString());
        }

        OrderInfo order(String id, String status, String side, int qty, int filled, double avg) {
            return order(id, status, side, qty, filled, avg, "");
        }

        OrderInfo order(String id, String status, String side, int qty, int filled, double avg, String tag) {
            return new OrderInfo(id, status, "SBIN-EQ", side, "DELIVERY", "LIMIT", qty, filled,
                "complete".equals(status) || "cancelled".equals(status) || "rejected".equals(status) ? 0 : qty - filled,
                avg, "rejected".equals(status) ? "RMS: margin exceeded" : "", "NORMAL", tag);
        }

        long count(String side) { return placed.stream().filter(p -> p.startsWith(side)).count(); }
    }

    // ── Fake distributed lock ───────────────────────────────

    /** {@link DistributedLockService} with its real rules: one holder per key, renew and release by the holder only. */
    static class FakeLocks extends DistributedLockService {
        final Map<String, String> held = new HashMap<>();
        boolean down = false;

        FakeLocks() { super(null); }

        @Override
        public synchronized LockLease tryAcquireWithDiagnosis(String key, String instanceId, java.time.Duration d) {
            if (down) return new LockLease(AcquireResult.INFRASTRUCTURE_FAILURE, -1);
            if (held.containsKey(key)) return new LockLease(AcquireResult.HELD_BY_OTHER, -1);
            held.put(key, instanceId);
            return new LockLease(AcquireResult.ACQUIRED, 1);
        }

        @Override
        public synchronized boolean renew(String key, String instanceId, java.time.Duration d) {
            return !down && instanceId.equals(held.get(key));
        }

        @Override
        public synchronized void release(String key, String instanceId) {
            if (instanceId.equals(held.get(key))) held.remove(key);
        }
    }
}
