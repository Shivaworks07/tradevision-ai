package com.tradevision.service;

import com.tradevision.model.PriceAlert;
import com.tradevision.repository.PriceAlertRepository;
import com.tradevision.service.push.WebPushService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.UpdateDefinition;

import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PriceAlertServiceTest {

    private final PriceAlertRepository repo = mock(PriceAlertRepository.class);
    private final MongoTemplate mongo = mock(MongoTemplate.class);
    private final WebPushService push = mock(WebPushService.class);
    private final Map<String, Double> crypto = new HashMap<>();
    private final Map<String, Double> stocks = new HashMap<>();
    private final List<String> stockReads = new ArrayList<>();
    /** Tuesday 11:00 IST, NSE open. */
    private Instant now = ZonedDateTime.of(2026, 12, 22, 11, 0, 0, 0, ZoneId.of("Asia/Kolkata")).toInstant();
    private PriceAlertService svc;

    @BeforeEach
    void setUp() {
        PriceAlertService.Prices prices = new PriceAlertService.Prices() {
            public Map<String, Double> crypto(Collection<String> pairs) {
                Map<String, Double> m = new HashMap<>();
                for (String p : pairs) if (crypto.containsKey(p)) m.put(p, crypto.get(p));
                return m;
            }
            public Optional<Double> stock(String s) { stockReads.add(s); return Optional.ofNullable(stocks.get(s)); }
        };
        Clock clock = new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId z) { return this; }
            public Instant instant() { return now; }
        };
        svc = new PriceAlertService(repo, mongo, push, prices, clock);
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    private static PriceAlert alert(String id, String market, String symbol, String cond, double price) {
        PriceAlert a = new PriceAlert();
        a.setId(id); a.setUserId("u1"); a.setMarket(market); a.setSymbol(symbol); a.setName(symbol);
        a.setCondition(cond); a.setPrice(price); a.setActive(true);
        return a;
    }

    @Test
    void create_savesACryptoAlertAsAUsdtPair_withThePriceNow() {
        crypto.put("BTCUSDT", 95_000.0);
        PriceAlert a = svc.create("u1", new PriceAlertService.CreateRequest("crypto", "btc", null, "above", 100_000.0, " breakout "));
        assertThat(a.getSymbol()).isEqualTo("BTCUSDT");
        assertThat(a.getName()).isEqualTo("BTC");
        assertThat(a.getCondition()).isEqualTo("ABOVE");
        assertThat(a.getPriceAtCreate()).isEqualTo(95_000.0);
        assertThat(a.getNote()).isEqualTo("breakout");
        assertThat(a.isActive()).isTrue();
        assertThat(a.getUserId()).isEqualTo("u1");
    }

    @Test
    void create_refusesALevelAlreadyReached_sayingThePriceNow() {
        stocks.put("RELIANCE", 1520.0);
        assertThatThrownBy(() -> svc.create("u1", new PriceAlertService.CreateRequest("STOCK", "RELIANCE.NS", "Reliance", "ABOVE", 1500.0, null)))
            .hasMessage("It's already above that: the price is ₹1,520 now.");
    }

    @Test
    void create_refusesBadInput_unknownSymbols_andTooManyAlerts() {
        assertThatThrownBy(() -> svc.create("u1", new PriceAlertService.CreateRequest("FOREX", "EURUSD", null, "ABOVE", 1.0, null))).hasMessageContaining("stocks or crypto");
        assertThatThrownBy(() -> svc.create("u1", new PriceAlertService.CreateRequest("STOCK", "RELIANCE", null, "NEAR", 1.0, null))).hasMessageContaining("above or below");
        assertThatThrownBy(() -> svc.create("u1", new PriceAlertService.CreateRequest("STOCK", "RELIANCE", null, "ABOVE", -5.0, null))).hasMessageContaining("above zero");
        assertThatThrownBy(() -> svc.create("u1", new PriceAlertService.CreateRequest("STOCK", "REL IANCE<script>", null, "ABOVE", 5.0, null))).hasMessage("Unknown symbol.");
        assertThatThrownBy(() -> svc.create("u1", new PriceAlertService.CreateRequest("CRYPTO", "NOPE", null, "ABOVE", 5.0, null))).hasMessageContaining("Couldn't get a price");
        when(repo.countByUserIdAndActiveTrue("u1")).thenReturn(50L);
        crypto.put("BTCUSDT", 1.0);
        assertThatThrownBy(() -> svc.create("u1", new PriceAlertService.CreateRequest("CRYPTO", "BTC", null, "ABOVE", 5.0, null))).hasMessageContaining("50 alerts");
        verify(repo, never()).save(any());
    }

    @Test
    void check_firesAReachedAlertOnce_andPushesItWithALinkToTheCoin() {
        PriceAlert hit = alert("a1", "CRYPTO", "BTCUSDT", "BELOW", 90_000);
        PriceAlert notYet = alert("a2", "CRYPTO", "ETHUSDT", "ABOVE", 5_000);
        when(repo.findByActiveTrue()).thenReturn(List.of(hit, notYet));
        crypto.put("BTCUSDT", 89_500.0);
        crypto.put("ETHUSDT", 4_000.0);
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(PriceAlert.class)))
            .thenReturn(hit).thenReturn(null);

        assertThat(svc.check()).isEqualTo(1);
        verify(push).sendToUser(eq("u1"), eq("🔔 BTCUSDT is below $90,000"), contains("Now $89,500"), eq("/app/crypto?coin=BTC"), eq("price-a1"));

        // Another check sees it still in its list, but the database already switched it off.
        assertThat(svc.check()).isZero();
        verify(push, times(1)).sendToUser(any(), any(), any(), any(), any());
    }

    @Test
    void check_readsStocksOnlyWhileNseIsOpen_atMostOnceAMinute_andOncePerSymbol() {
        when(repo.findByActiveTrue()).thenReturn(List.of(
            alert("s1", "STOCK", "RELIANCE", "ABOVE", 1600), alert("s2", "STOCK", "RELIANCE", "BELOW", 1300)));
        stocks.put("RELIANCE", 1500.0);

        svc.check();
        assertThat(stockReads).containsExactly("RELIANCE");
        now = now.plusSeconds(30);
        svc.check();
        assertThat(stockReads).hasSize(1);
        now = now.plusSeconds(31);
        svc.check();
        assertThat(stockReads).hasSize(2);

        now = ZonedDateTime.of(2026, 12, 26, 11, 0, 0, 0, ZoneId.of("Asia/Kolkata")).toInstant(); // Saturday
        svc.check();
        assertThat(stockReads).hasSize(2);
        verify(mongo, never()).findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(PriceAlert.class));
    }

    @Test
    void nseOpen_isTheRegularWeekdaySession() {
        ZoneId ist = ZoneId.of("Asia/Kolkata");
        assertThat(PriceAlertService.nseOpen(ZonedDateTime.of(2026, 12, 22, 9, 14, 0, 0, ist).toInstant())).isFalse();
        assertThat(PriceAlertService.nseOpen(ZonedDateTime.of(2026, 12, 22, 9, 15, 0, 0, ist).toInstant())).isTrue();
        assertThat(PriceAlertService.nseOpen(ZonedDateTime.of(2026, 12, 22, 15, 30, 0, 0, ist).toInstant())).isTrue();
        assertThat(PriceAlertService.nseOpen(ZonedDateTime.of(2026, 12, 22, 15, 31, 0, 0, ist).toInstant())).isFalse();
        assertThat(PriceAlertService.nseOpen(ZonedDateTime.of(2026, 12, 27, 11, 0, 0, 0, ist).toInstant())).isFalse();
    }

    @Test
    void money_showsRupeesOrDollarsWithSensibleDecimals() {
        assertThat(PriceAlertService.money("STOCK", 1520)).isEqualTo("₹1,520");
        assertThat(PriceAlertService.money("STOCK", 1520.55)).isEqualTo("₹1,520.55");
        assertThat(PriceAlertService.money("CRYPTO", 0.5123)).isEqualTo("$0.5123");
        assertThat(PriceAlertService.money("CRYPTO", 0.000012345)).isEqualTo("$0.00001235");
    }
}
