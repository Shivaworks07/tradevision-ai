package com.tradevision.service;

import com.tradevision.model.StockBotAccount;
import com.tradevision.model.StockBotAccount.MonthlyPick;
import com.tradevision.model.StockBotAccount.RunCheck;
import com.tradevision.model.StockBotTrade;
import com.tradevision.repository.StockBotTradeRepository;
import com.tradevision.service.NseDailyPrices.Bar;
import com.tradevision.service.StockBotOrders.Lease;
import com.tradevision.service.StockQuoteService.Quote;
import com.tradevision.service.broker.dto.Candle;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The stock bot's monthly trades: it holds the trained model's 20 best stocks and picks again every
 * 20 trading days, keeping a stock while it stays in the best 40. No stop-loss, target or market
 * filter, because the rule was tested without them; see {@link StockRuleBook}, which plays the same
 * rule on NSE's daily file.
 *
 * <p>Paper only, by construction: it has no broker session and no order service.
 */
@Component
@RequiredArgsConstructor
class StockBotMonthly {

    static final int STOCKS = StockRuleBook.STOCKS, PICK_EVERY = StockRuleBook.PICK_EVERY;
    static final String REPICK = "REPICK";
    private static final String PRE = "Monthly: ";

    private final StockBotTradeRepository trades;
    private final StockModelPicks picks;

    /** What a run lends: its prices, a way to fetch many at once, and whether the user has stopped the bot meanwhile. */
    record Run(Function<String, Optional<Quote>> quote, Consumer<List<String>> prefetch, BooleanSupplier stopped,
               ZonedDateTime now, StockBotService.RunNotes notes, Lease lease) {}

    /** Trading days until the next picks; 0 when they are due. */
    int nextPickIn(StockBotAccount a) {
        return a.getMonthlyPickedOn() == null ? 0 : Math.max(0, PICK_EVERY - picks.tradingDaysSince(a.getMonthlyPickedOn()));
    }

    /**
     * Looks after what is held: once a day follows splits, and sells the stocks the last picks let
     * go. Like every open trade's exit, this goes on while the bot or monthly trading is off.
     */
    void follow(StockBotAccount a, Run run) {
        List<StockBotTrade> held = held(a);
        String today = run.now().toLocalDate().toString();
        List<StockBotTrade> look = held.stream().filter(t -> t.isLeaving() || !today.equals(t.getSplitCheckedOn())).toList();
        if (look.isEmpty()) return;
        run.prefetch().accept(look.stream().map(StockBotTrade::getSymbol).toList());
        for (StockBotTrade t : look) {
            Quote q = run.quote().apply(t.getSymbol()).orElse(null);
            Bar bar = q == null ? null : today(q, run.now());
            if (bar == null) continue;   // not traded yet today, or no price: looked at again on the next run
            run.lease().require();
            PaperSplit.follow(t, q.daily());
            t.setSplitCheckedOn(today);
            trades.save(t);
            if (t.isLeaving()) sell(t, q, bar, run);
        }
    }

    private void sell(StockBotTrade t, Quote q, Bar bar, Run run) {
        if (StockRuleBook.atLowerLimit(bar, lastClose(q))) {
            run.notes().detail(RunCheck.INFO, PRE + "waiting to sell, no buyers at the lower price limit (stuck): " + t.getSymbol() + ".");
            return;
        }
        if (!trades.transition(t.getId(), StockBotTrade.OPEN, StockBotTrade.CLOSING)) return;
        StockBotService.sold(t, REPICK, q.price(), run.now().toInstant());
        trades.save(t);
        run.notes().add(PRE + "sold " + t.getSymbol() + ", no longer among the best " + StockRuleBook.KEEP_WITHIN + ".");
    }

    /** Picks when it is time and buys what was picked. Called from 9:30 AM to 3:10 PM on trading days, with the bot on. */
    void run(StockBotAccount a, Run run) {
        if (a.isLive()) {
            run.notes().block(PRE + "runs in paper mode only; turn live trading off to use it.");
            return;
        }
        String today = run.now().toLocalDate().toString();
        if (!a.getMonthlyToBuy().isEmpty() && !today.equals(a.getMonthlyBuyOn())) {
            run.notes().detail(RunCheck.SKIP, PRE + "left out until the next picks, no price or no sellers on the day (not bought): "
                + names(a.getMonthlyToBuy()) + ".");
            a.setMonthlyToBuy(new ArrayList<>());
        }
        if (nextPickIn(a) == 0 && !pick(a, run)) return;
        buy(a, run);
        run.notes().detail(RunCheck.INFO, PRE + "holding " + held(a).size() + " of " + STOCKS + " stocks; picks again in "
            + nextPickIn(a) + " trading days.");
    }

    /** Picks from the last close. Done twice from the same prices it changes nothing, so a run cut short is safe to repeat. */
    private boolean pick(StockBotAccount a, Run run) {
        StockModelPicks.Picks p = picks.latest(run.now().toLocalDate()).orElse(null);
        if (p == null) {
            run.notes().block(PRE + "NSE's daily prices are missing or old, so the model can't pick yet. It tries again on the next run.");
            return false;
        }
        run.lease().require();
        List<StockBotTrade> held = held(a);
        Set<String> have = new HashSet<>();
        int leaving = 0;
        for (StockBotTrade t : held) {
            int place = place(p.best(), t);
            if (place >= 0) t.setSymbol(p.best().get(place).symbol());   // follows a rename
            t.setLeaving(place < 0 || place >= StockRuleBook.KEEP_WITHIN);
            if (t.isLeaving()) leaving++;
            trades.save(t);
            have.add(t.getSymbol());
        }
        List<MonthlyPick> buy = new ArrayList<>();
        for (int i = 0; i < p.best().size() && held.size() - leaving + buy.size() < STOCKS; i++) {
            Bar b = p.best().get(i);
            // One share must fit in one stock's money, with room for a small rise at the open.
            if (have.contains(b.symbol()) || b.close() * 1.02 > a.getMonthlyPerStockInr()) continue;
            buy.add(new MonthlyPick(b.symbol(), b.isin(), i + 1));
        }
        a.setMonthlyPickedOn(p.day().toString());
        a.setMonthlyBuyOn(run.now().toLocalDate().toString());
        a.setMonthlyToBuy(buy);
        run.notes().add(PRE + "picked from the close on " + StockBotService.DAY_MONTH.format(p.day()) + ": keeping " + (held.size() - leaving)
            + ", selling " + leaving + ", buying " + buy.size() + ".");
        if (leaving > 0) follow(a, run);
        return true;
    }

    private static int place(List<Bar> best, StockBotTrade t) {
        for (int i = 0; i < best.size(); i++) {
            if (best.get(i).symbol().equals(t.getSymbol()) || best.get(i).isin().equals(t.getIsin())) return i;
        }
        return -1;
    }

    private void buy(StockBotAccount a, Run run) {
        if (a.getMonthlyToBuy().isEmpty() || run.stopped().getAsBoolean()) return;
        Set<String> have = new HashSet<>();
        held(a).forEach(t -> have.add(t.getSymbol()));
        run.prefetch().accept(a.getMonthlyToBuy().stream().map(MonthlyPick::getSymbol).toList());
        List<MonthlyPick> waiting = new ArrayList<>();
        int bought = 0;
        for (MonthlyPick pick : a.getMonthlyToBuy()) {
            if (have.contains(pick.getSymbol())) continue;   // bought by a run that ended before it could say so
            Quote q = run.quote().apply(pick.getSymbol()).orElse(null);
            Bar bar = q == null ? null : today(q, run.now());
            // No price yet, or locked at the upper limit with no sellers: tried again on each run today.
            if (bar == null || !StockRuleBook.buyable(bar, lastClose(q))) { waiting.add(pick); continue; }
            int shares = (int) Math.floor(a.getMonthlyPerStockInr() / q.price());
            if (shares < 1) {
                run.notes().detail(RunCheck.SKIP, PRE + "one share now costs more than your " + StockBotService.inr(a.getMonthlyPerStockInr())
                    + " per stock (skipped): " + pick.getSymbol() + ".");
                continue;
            }
            run.lease().require();
            trades.save(trade(a, pick, shares, q.price(), run.now().toInstant()));
            bought++;
        }
        a.setMonthlyToBuy(waiting);
        if (bought > 0) run.notes().add(PRE + "bought " + bought + ".");
        if (!waiting.isEmpty()) {
            run.notes().detail(RunCheck.SKIP, PRE + "no price or no sellers yet, trying again today (waiting): " + names(waiting) + ".");
        }
    }

    private static StockBotTrade trade(StockBotAccount a, MonthlyPick pick, int shares, double price, Instant now) {
        StockBotTrade t = new StockBotTrade();
        t.setUserId(a.getUserId());
        t.setStyle(StockBotTrade.MONTHLY);
        t.setInterval("1d");
        t.setSource(StockBotTrade.SOURCE_MODEL);
        t.setSignal("Model's no. " + pick.getRank());
        t.setSymbol(pick.getSymbol());
        t.setIsin(pick.getIsin());
        t.setRequestedQuantity(shares);
        t.setQuantity(shares);
        t.setEntryPrice(StockBotService.round2(price));
        t.setEntryConfirmed(true);
        t.setOpenedAt(now);
        return t;
    }

    private List<StockBotTrade> held(StockBotAccount a) {
        return trades.findByUserIdAndStatus(a.getUserId(), StockBotTrade.OPEN).stream().filter(StockBotTrade::isMonthly).toList();
    }

    /** Today's prices so far, or null when the stock has not traded today. */
    private static Bar today(Quote q, ZonedDateTime now) {
        if (q.daily().isEmpty()) return null;
        Candle c = q.daily().get(q.daily().size() - 1);
        LocalDate day = Instant.ofEpochMilli(c.time()).atZone(StockBotService.IST).toLocalDate();
        if (!day.equals(now.toLocalDate())) return null;
        return new Bar(q.symbol(), "", true, (float) c.open(), (float) c.high(), (float) c.low(), (float) q.price(), c.volume());
    }

    private static double lastClose(Quote q) {
        int n = q.daily().size();
        return n < 2 ? q.price() : q.daily().get(n - 2).close();
    }

    private static String names(List<MonthlyPick> p) { return String.join(", ", p.stream().map(MonthlyPick::getSymbol).toList()); }
}
