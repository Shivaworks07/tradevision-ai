package com.tradevision.service;

import com.mongodb.client.result.UpdateResult;
import com.tradevision.config.ShutdownState;
import com.tradevision.model.StockBotTrade;
import com.tradevision.model.User;
import com.tradevision.repository.BrokerCredentialRepository;
import com.tradevision.repository.PositionRepository;
import com.tradevision.repository.StockBotTradeRepository;
import com.tradevision.repository.UserRepository;
import com.tradevision.service.broker.dto.Candle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WeeklyReportServiceTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalDate SAT = LocalDate.of(2026, 12, 26);

    private final UserRepository users = mock(UserRepository.class);
    private final StockBotTradeRepository trades = mock(StockBotTradeRepository.class);
    private final StockQuoteService quotes = mock(StockQuoteService.class);
    private final BrokerCredentialRepository credentials = mock(BrokerCredentialRepository.class);
    private final EmailService email = mock(EmailService.class);
    private final MongoTemplate mongo = mock(MongoTemplate.class);
    private final WeeklyReportService service = new WeeklyReportService(users, trades, quotes, credentials,
        mock(PositionRepository.class), email, mongo, mock(ShutdownState.class));

    private final User user = new User();
    private final List<StockBotTrade> stock = new ArrayList<>();

    @BeforeEach
    void setUp() {
        user.setId("u1");
        user.setEmail("trader@example.com");
        user.setFirstName("Asha");
        when(users.findByWeeklyReportEmailTrueAndBlockedFalse()).thenReturn(List.of(user));
        when(trades.findByUserIdAndStatusIn(eq("u1"), any())).thenReturn(stock);
        when(credentials.findByUserIdAndActiveTrue("u1")).thenReturn(List.of());
        when(mongo.updateFirst(any(), any(), eq(User.class))).thenReturn(UpdateResult.acknowledged(1, 1L, null));
        when(email.sendAlert(any(), any(), any())).thenReturn(true);
        // NIFTY: flat at 100 on Fri 18 Dec, 100 to 110 in the 9:15 hour of Mon 21 Dec, then flat; 121 now.
        when(quotes.niftyHourly()).thenReturn(Optional.of(new StockQuoteService.Quote("NIFTY 50", List.of(
            candle(ist(18, 14, 15), 100, 100), candle(ist(21, 9, 15), 100, 110), candle(ist(21, 10, 15), 110, 110),
            candle(ist(25, 14, 15), 110, 110)), 121, 0)));
    }

    private static Instant ist(int day, int h, int m) {
        return ZonedDateTime.of(2026, 12, day, h, m, 0, 0, IST).toInstant();
    }

    private static Candle candle(Instant at, double open, double close) {
        return new Candle(at.toEpochMilli(), open, Math.max(open, close), Math.min(open, close), close, 0);
    }

    private static StockBotTrade trade(String style, String status, double entry, int held, int sold, Instant opened, Instant closed) {
        StockBotTrade t = new StockBotTrade();
        t.setUserId("u1");
        t.setSymbol("SBIN");
        t.setStyle(style);
        t.setStatus(status);
        t.setEntryPrice(entry);
        t.setQuantity(held);
        t.setSoldQuantity(sold);
        t.setOpenedAt(opened);
        t.setClosedAt(closed);
        return t;
    }

    private static StockBotTrade closed(String style, double entry, double exit, int shares, Instant opened, Instant at) {
        StockBotTrade t = trade(style, StockBotTrade.CLOSED, entry, 0, shares, opened, at);
        t.setExitPrice(exit);
        t.setSoldValue(exit * shares);
        t.setPnl((exit - entry) * shares);
        return t;
    }

    private void at(int day, int h, int m) {
        service.clock = Clock.fixed(ist(day, h, m), ZoneId.of("UTC"));
    }

    private String body() { return service.compose(user, SAT, service.new Prices()).body(); }

    @Test
    @DisplayName("Reports the week by style, the result so far with open trades, and the same money in NIFTY 50")
    void comparesWithNifty() {
        stock.add(closed(StockBotTrade.INTRADAY, 100, 104, 100, ist(21, 9, 45), ist(21, 10, 15)));   // NIFTY 105 -> 110
        stock.add(closed(StockBotTrade.SWING, 100, 98, 50, ist(18, 14, 30), ist(18, 15, 0)));        // the week before
        stock.add(trade(StockBotTrade.SWING, StockBotTrade.OPEN, 100, 20, 0, ist(21, 10, 15), null)); // NIFTY 110 -> 121 now
        when(quotes.quote("SBIN")).thenReturn(Optional.of(new StockQuoteService.Quote("SBIN", List.of(), 110, 0)));

        double intraday = 400 - StockBotCharges.intradayBuy(10_000) - StockBotCharges.intradaySell(10_400);
        double before = -100 - StockBotCharges.buy(5_000) - StockBotCharges.sell(4_900);
        double open = 200 - StockBotCharges.buy(2_000) - StockBotCharges.sell(2_200);
        double nifty = 10_000 * (110 / 105.0 - 1) + 0 + 2_000 * 0.1;
        double net = intraday + before + open;

        String body = body();
        assertThat(body).contains("Hi Asha", "from 19 Dec to 25 Dec 2026 (IST)", "STOCK BOT (paper)")
            .contains("Intraday that week: 1 trade closed (1 won, 0 lost after charges), " + money(intraday))
            .doesNotContain("Swing that week")
            .contains("Open now: 1 trade, " + money(open) + " after charges if sold at the last price.")
            .contains("Since the start (18 Dec 2026): " + money(net) + " after charges, open trades included.")
            .contains("The same money in NIFTY 50 for the same time: " + money(nifty) + ", before any charges.")
            .contains("The bot is behind NIFTY 50 by ₹" + String.format("%,.2f", nifty - net) + ".")
            .contains("NIFTY 50 itself moved +10.00% that week.")
            .contains("Too early to judge: 2 closed trades so far. Wait for at least 50.");
    }

    @Test
    @DisplayName("Counts the part of an open trade that is already sold")
    void partlySold() {
        StockBotTrade t = trade(StockBotTrade.SWING, StockBotTrade.OPEN, 100, 10, 10, ist(21, 10, 15), null);
        t.setSoldValue(1_050);
        stock.add(t);
        when(quotes.quote("SBIN")).thenReturn(Optional.of(new StockQuoteService.Quote("SBIN", List.of(), 110, 0)));
        double open = 1_050 + 1_100 - 2_000 - StockBotCharges.buy(2_000) - StockBotCharges.sell(1_050) - StockBotCharges.sell(1_100);
        assertThat(body()).contains("Open now: 1 trade, " + money(open)).contains("NIFTY 50 for the same time: +₹200.00");
    }

    private static String money(double v) {
        return (v > 0 ? "+" : "-") + "₹" + String.format("%,.2f", Math.abs(v));
    }

    @Test
    @DisplayName("Goes out from 9:00 on Saturday, not on weekdays, and not again once sent")
    void timing() {
        stock.add(closed(StockBotTrade.SWING, 100, 98, 50, ist(21, 9, 45), ist(22, 10, 0)));
        at(25, 12, 0); service.sendDue();
        at(26, 8, 59); service.sendDue();
        verifyNoInteractions(email);

        at(26, 9, 0); service.sendDue();
        ArgumentCaptor<String> subject = ArgumentCaptor.forClass(String.class);
        verify(email).sendAlert(eq("trader@example.com"), subject.capture(), any());
        assertThat(subject.getValue()).isEqualTo("Your TradeVision 360 bots: week of 19 Dec to 25 Dec 2026");

        user.setWeeklyReportSentFor(SAT);
        at(26, 9, 30); service.sendDue();
        at(27, 10, 0); service.sendDue();
        verify(email, times(1)).sendAlert(any(), any(), any());
        at(28, 10, 0); user.setWeeklyReportSentFor(null); service.sendDue();   // Monday: that weekend is over
        verify(email, times(1)).sendAlert(any(), any(), any());
    }

    @Test
    @DisplayName("Waits on Saturday for a missing price, and says so on Sunday instead of guessing")
    void missingPrice() {
        stock.add(trade(StockBotTrade.SWING, StockBotTrade.OPEN, 100, 20, 0, ist(21, 10, 15), null));
        when(quotes.quote("SBIN")).thenReturn(Optional.empty());
        at(26, 9, 0); service.sendDue();
        verifyNoInteractions(email);
        verify(mongo, times(2)).updateFirst(any(), any(), eq(User.class));   // claimed, then given back

        at(27, 0, 10); service.sendDue();
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(email).sendAlert(any(), any(), body.capture());
        assertThat(body.getValue()).contains("latest prices weren't available").doesNotContain("Since the start");
    }

    @Test
    @DisplayName("Sends nothing to someone without a bot, and never twice when another instance has the claim")
    void nothingToSend() {
        at(26, 9, 0); service.sendDue();
        verifyNoInteractions(email);
        verify(mongo, times(1)).updateFirst(any(), any(), eq(User.class));

        stock.add(closed(StockBotTrade.SWING, 100, 98, 50, ist(21, 9, 45), ist(22, 10, 0)));
        when(mongo.updateFirst(any(), any(), eq(User.class))).thenReturn(UpdateResult.acknowledged(0, 0L, null));
        service.sendDue();
        verifyNoInteractions(email);
    }
}
