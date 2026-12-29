package com.tradevision.service;

import com.tradevision.config.ShutdownState;
import com.tradevision.model.BrokerCredential;
import com.tradevision.model.BrokerMode;
import com.tradevision.model.Position;
import com.tradevision.model.StockBotTrade;
import com.tradevision.model.User;
import com.tradevision.repository.BrokerCredentialRepository;
import com.tradevision.repository.PositionRepository;
import com.tradevision.repository.StockBotTradeRepository;
import com.tradevision.repository.UserRepository;
import com.tradevision.service.broker.PaperBrokerAdapter;
import com.tradevision.service.broker.dto.Candle;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;

import static com.tradevision.service.DailySummaryService.IST;
import static com.tradevision.service.DailySummaryService.plain;
import static com.tradevision.service.DailySummaryService.signed;

/**
 * Emails each opted-in user a weekly report on their bots, to judge whether they are worth real
 * money: the trades closed that week after charges, the result so far with open trades counted,
 * and, for stocks, what the same money would have made in NIFTY 50 over the same time.
 *
 * It goes out on Saturday from 09:00 IST, about the seven days before that Saturday. The check runs
 * every 30 minutes; a failed send, or a price that could not be fetched, is tried again. From
 * Sunday it is sent with whatever prices there are. A weekend missed altogether is skipped.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WeeklyReportService {

    static final LocalTime SEND_FROM = LocalTime.of(9, 0);
    /** Below this many closed trades, the report says it is too early to judge the bot. */
    static final int ENOUGH_TRADES = 50;
    private static final long HOUR_MS = 60 * 60_000L;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);
    private static final DateTimeFormatter DAY_YEAR = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    private final UserRepository userRepo;
    private final StockBotTradeRepository stockTrades;
    private final StockQuoteService quotes;
    private final BrokerCredentialRepository credentialRepo;
    private final PositionRepository positionRepo;
    private final EmailService emailService;
    private final MongoTemplate mongo;
    private final ShutdownState shutdownState;

    /** Replaced in tests. */
    Clock clock = Clock.systemUTC();

    /** The email text, and whether every price it needed was there. */
    record Report(String body, boolean complete) {}

    /** Prices fetched for one run, shared by all its reports and only fetched when needed. */
    final class Prices {
        private Optional<StockQuoteService.Quote> nifty;
        private final Map<String, Optional<StockQuoteService.Quote>> stocks = new HashMap<>();

        Optional<StockQuoteService.Quote> nifty() {
            if (nifty == null) nifty = quotes.niftyHourly();
            return nifty;
        }

        OptionalDouble stock(String symbol) {
            return stocks.computeIfAbsent(symbol, quotes::quote).stream().mapToDouble(StockQuoteService.Quote::price).findFirst();
        }
    }

    @Scheduled(fixedDelay = 30 * 60_000, initialDelay = 180_000, scheduler = "maintenanceScheduler")
    public void sendDue() {
        if (shutdownState.isShuttingDown()) return;
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(IST);
        boolean sunday = now.getDayOfWeek() == DayOfWeek.SUNDAY;
        if (!sunday && (now.getDayOfWeek() != DayOfWeek.SATURDAY || now.toLocalTime().isBefore(SEND_FROM))) return;
        LocalDate saturday = now.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.SATURDAY));
        Prices prices = new Prices();
        for (User user : userRepo.findByWeeklyReportEmailTrueAndBlockedFalse()) {
            if (user.getEmail() == null || user.getEmail().isBlank() || saturday.equals(user.getWeeklyReportSentFor())) continue;
            if (!claim(user.getId(), saturday)) continue; // another instance, or an earlier run, has it
            boolean done;
            try {
                Report report = compose(user, saturday, prices);
                done = report == null // nothing to report: no bot has traded and none is connected
                    || ((report.complete() || sunday)
                        && emailService.sendAlert(user.getEmail(), "Your TradeVision 360 bots: week of " + week(saturday), report.body()));
            } catch (Exception e) {
                log.warn("Weekly report for user {} failed: {}", user.getId(), e.getMessage());
                done = false;
            }
            if (!done) release(user.getId(), saturday, user.getWeeklyReportSentFor());
        }
    }

    /** Marks this week's report as taken, atomically, so it can go out only once. */
    private boolean claim(String userId, LocalDate saturday) {
        return mongo.updateFirst(
            new Query(Criteria.where("_id").is(userId).and("weeklyReportSentFor").ne(saturday)),
            new Update().set("weeklyReportSentFor", saturday), User.class).getModifiedCount() == 1;
    }

    /** Gives the claim back after a failed send, so the next run tries again. */
    private void release(String userId, LocalDate saturday, LocalDate previous) {
        mongo.updateFirst(
            new Query(Criteria.where("_id").is(userId).and("weeklyReportSentFor").is(saturday)),
            new Update().set("weeklyReportSentFor", previous), User.class);
    }

    private static String week(LocalDate saturday) {
        return DAY.format(saturday.minusDays(7)) + " to " + DAY_YEAR.format(saturday.minusDays(1));
    }

    /** The report for the seven days before {@code saturday}, or null when the user has no bot to report on. */
    Report compose(User user, LocalDate saturday, Prices prices) {
        List<StockBotTrade> stock = stockTrades.findByUserIdAndStatusIn(user.getId(),
            List.of(StockBotTrade.OPEN, StockBotTrade.CLOSING, StockBotTrade.CLOSED));
        List<BrokerCredential> credentials = credentialRepo.findByUserIdAndActiveTrue(user.getId());
        if (stock.isEmpty() && credentials.isEmpty()) return null;
        StringBuilder out = new StringBuilder("Hi ").append(user.getFirstName() == null ? "there" : user.getFirstName())
            .append(",\n\nHere is how your bots did from ").append(week(saturday)).append(" (IST).\n");
        boolean complete = true;
        for (boolean live : new boolean[] { false, true }) {
            List<StockBotTrade> mode = stock.stream().filter(t -> t.isLive() == live).toList();
            if (!mode.isEmpty()) complete &= stockSection(out, live, mode, saturday, prices);
        }
        for (BrokerCredential c : credentials) cryptoSection(out, user, c, saturday);
        out.append("\nPast results don't predict future ones. You can turn this email off on the Stock bot or Bot connection page.\n");
        return new Report(out.toString(), complete);
    }

    // ── Stocks ───────────────────────────────────────────────

    /** Writes the stock bot's part; false when a price it needed was missing. */
    private boolean stockSection(StringBuilder out, boolean live, List<StockBotTrade> all, LocalDate saturday, Prices prices) {
        Instant from = saturday.minusDays(7).atStartOfDay(IST).toInstant(), to = saturday.atStartOfDay(IST).toInstant();
        List<StockBotTrade> closed = all.stream().filter(t -> StockBotTrade.CLOSED.equals(t.getStatus())).toList();
        List<StockBotTrade> open = all.stream().filter(t -> !StockBotTrade.CLOSED.equals(t.getStatus()) && t.getQuantity() > 0).toList();
        List<StockBotTrade> thatWeek = closed.stream()
            .filter(t -> t.getClosedAt() != null && !t.getClosedAt().isBefore(from) && t.getClosedAt().isBefore(to)).toList();

        out.append("\nSTOCK BOT (").append(live ? "live" : "paper").append(")\n");
        if (thatWeek.isEmpty()) out.append("  That week: no trades closed.\n");
        closedLine(out, "Swing", thatWeek.stream().filter(StockBotTrade::isSwing).toList());
        closedLine(out, "Intraday", thatWeek.stream().filter(StockBotTrade::isIntraday).toList());
        closedLine(out, "Monthly", thatWeek.stream().filter(StockBotTrade::isMonthly).toList());

        double net = closed.stream().mapToDouble(WeeklyReportService::closedNet).sum();
        boolean pricesOk = true;
        if (!open.isEmpty()) {
            double openNet = 0;
            for (StockBotTrade t : open) {
                OptionalDouble price = prices.stock(t.getSymbol());
                if (price.isEmpty()) { pricesOk = false; break; }
                openNet += openNet(t, price.getAsDouble());
            }
            out.append("  Open now: ").append(count(open.size(), "trade")).append(pricesOk
                ? ", " + rupees(openNet) + " after charges if sold at the last price.\n"
                : ". Their latest prices weren't available, so the result so far is left out.\n");
            net += openNet;
        }
        if (!pricesOk) return false;

        LocalDate started = all.stream().map(StockBotTrade::getOpenedAt).filter(Objects::nonNull).min(Instant::compareTo)
            .map(i -> i.atZone(IST).toLocalDate()).orElse(null);
        out.append("  Since the start").append(started == null ? "" : " (" + DAY_YEAR.format(started) + ")")
            .append(": ").append(rupees(net)).append(" after charges").append(open.isEmpty() ? ".\n" : ", open trades included.\n");

        Optional<StockQuoteService.Quote> nifty = prices.nifty();
        if (nifty.isPresent()) niftyLines(out, all, net, saturday, nifty.get());
        else out.append("  NIFTY 50 prices weren't available, so there is no comparison this week.\n");
        if (closed.size() < ENOUGH_TRADES) {
            out.append("  Too early to judge: ").append(count(closed.size(), "closed trade")).append(" so far. Wait for at least ")
                .append(ENOUGH_TRADES).append(".\n");
        }
        return nifty.isPresent();
    }

    private static void closedLine(StringBuilder out, String style, List<StockBotTrade> trades) {
        if (trades.isEmpty()) return;
        long won = trades.stream().filter(t -> closedNet(t) > 0).count();
        out.append("  ").append(style).append(" that week: ").append(count(trades.size(), "trade")).append(" closed (")
            .append(won).append(" won, ").append(trades.size() - won).append(" lost after charges), ")
            .append(rupees(trades.stream().mapToDouble(WeeklyReportService::closedNet).sum())).append(" after ")
            .append(amount(trades.stream().mapToDouble(StockBotService::charges).sum())).append(" of charges.\n");
    }

    private static void niftyLines(StringBuilder out, List<StockBotTrade> all, double net, LocalDate saturday, StockQuoteService.Quote nifty) {
        double same = 0;
        for (StockBotTrade t : all) {
            if (StockBotTrade.CLOSED.equals(t.getStatus()) ? t.getClosedAt() == null : t.getQuantity() <= 0) continue;
            OptionalDouble in = priceAt(nifty.daily(), t.getOpenedAt());
            OptionalDouble end = StockBotTrade.CLOSED.equals(t.getStatus()) ? priceAt(nifty.daily(), t.getClosedAt()) : OptionalDouble.of(nifty.price());
            if (in.isEmpty() || end.isEmpty()) {
                out.append("  Some trades are too old to compare with NIFTY 50.\n");
                return;
            }
            same += t.getEntryPrice() * shares(t) * (end.getAsDouble() / in.getAsDouble() - 1);
        }
        out.append("  The same money in NIFTY 50 for the same time: ").append(rupees(same)).append(", before any charges.\n");
        double gap = net - same;
        out.append(Math.abs(gap) < 0.005 ? "  The bot is level with NIFTY 50.\n"
            : "  The bot is " + (gap > 0 ? "ahead of" : "behind") + " NIFTY 50 by " + amount(Math.abs(gap)) + ".\n");
        OptionalDouble a = priceAt(nifty.daily(), saturday.minusDays(7).atStartOfDay(IST).toInstant());
        OptionalDouble b = priceAt(nifty.daily(), saturday.atStartOfDay(IST).toInstant());
        if (a.isPresent() && b.isPresent()) {
            out.append("  NIFTY 50 itself moved ").append(signed(BigDecimal.valueOf((b.getAsDouble() / a.getAsDouble() - 1) * 100))).append("% that week.\n");
        }
    }

    /**
     * The index at a moment, from hourly candles: between the open and close of the candle running
     * then, or the last close when the market was shut. Empty before the first candle.
     */
    static OptionalDouble priceAt(List<Candle> hourly, Instant at) {
        if (at == null) return OptionalDouble.empty();
        long ms = at.toEpochMilli();
        int lo = 0, hi = hourly.size() - 1, found = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (hourly.get(mid).time() <= ms) { found = mid; lo = mid + 1; } else hi = mid - 1;
        }
        if (found < 0) return OptionalDouble.empty();
        Candle c = hourly.get(found);
        double part = Math.min(1, (ms - c.time()) / (double) HOUR_MS);
        return OptionalDouble.of(c.open() + (c.close() - c.open()) * part);
    }

    /** All the shares a trade was for: its quantity is only what is still held. */
    private static int shares(StockBotTrade t) {
        return StockBotTrade.CLOSED.equals(t.getStatus()) && t.getSoldQuantity() > 0 ? t.getSoldQuantity() : t.getQuantity() + t.getSoldQuantity();
    }

    private static double closedNet(StockBotTrade t) {
        return t.getPnl() - StockBotService.charges(t);
    }

    /** An open trade's result if the shares still held were sold at {@code price}, after charges. */
    private static double openNet(StockBotTrade t, double price) {
        double bought = t.getEntryPrice() * shares(t), rest = price * t.getQuantity();
        return t.getSoldValue() + rest - bought - StockBotCharges.buy(t, bought) - StockBotCharges.sell(t, rest)
            - (t.getSoldValue() > 0 ? StockBotCharges.sell(t, t.getSoldValue()) : 0);
    }

    // ── Crypto ───────────────────────────────────────────────

    private void cryptoSection(StringBuilder out, User user, BrokerCredential c, LocalDate saturday) {
        LocalDateTime from = DailySummaryService.serverTime(saturday.minusDays(7)), to = DailySummaryService.serverTime(saturday);
        List<Position> closed = positionRepo.findByUserIdAndCredentialIdAndStatusIn(
            user.getId(), c.getId(), TradingPerformanceService.CLOSED_STATUSES);
        int open = (int) positionRepo.countByUserIdAndCredentialIdAndStatusIn(
            user.getId(), c.getId(), TradingPerformanceService.OPEN_STATUSES);
        BigDecimal capital = c.getMode() == BrokerMode.PAPER ? PaperBrokerAdapter.STARTING_BALANCE_USDT : null;
        var total = TradingPerformanceService.summarize(c.getMode(), capital, closed, open);
        var thatWeek = TradingPerformanceService.summarize(c.getMode(), capital, closed.stream()
            .filter(p -> p.getClosedAt() != null && !p.getClosedAt().isBefore(from) && p.getClosedAt().isBefore(to)).toList(), open);

        out.append("\nCRYPTO BOT (").append(c.getMode().name().toLowerCase(Locale.ROOT))
            .append(c.getKeyHint() == null ? "" : ", " + c.getKeyHint()).append(")\n");
        out.append("  That week: ").append(thatWeek.closedTrades() == 0 ? "no trades closed.\n"
            : count(thatWeek.closedTrades(), "trade") + " closed (" + thatWeek.wins() + " won, " + thatWeek.losses() + " lost), "
                + signed(thatWeek.netPnl()) + " USDT.\n");
        out.append("  Open now: ").append(count(open, "position")).append(".\n");
        if (total.closedTrades() > 0) {
            out.append("  Since the start: ").append(signed(total.netPnl())).append(" USDT from ")
                .append(count(total.closedTrades(), "closed trade")).append(".\n");
        }
        if (total.closedTrades() < ENOUGH_TRADES) {
            out.append("  Too early to judge: wait for at least ").append(ENOUGH_TRADES).append(" closed trades.\n");
        }
    }

    private static String count(int n, String what) {
        return (n == 0 ? "no" : String.valueOf(n)) + " " + what + (n == 1 ? "" : "s");
    }

    private static String amount(double v) {
        return "₹" + plain(BigDecimal.valueOf(v));
    }

    /** "+₹120.50", "-₹40.00" or "₹0.00". */
    private static String rupees(double v) {
        String a = amount(Math.abs(v));
        return a.equals("₹0.00") ? a : (v > 0 ? "+" : "-") + a;
    }
}
