package com.tradevision.service;

import com.tradevision.model.StockRuleTrial;
import com.tradevision.model.StockRuleTrial.Closed;
import com.tradevision.model.StockRuleTrial.Holding;
import com.tradevision.model.StockRuleTrial.Pick;
import com.tradevision.model.StockRuleTrial.Point;
import com.tradevision.model.StockRuleTrial.Portfolio;
import com.tradevision.service.NseDailyPrices.Bar;
import com.tradevision.service.NseDailyPrices.Day;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Plays the paper trial one trading day at a time. Each rule holds its top 20 stocks and picks
 * again every 20 trading days after the close, keeping a stock while it stays in the top 40. Orders
 * fill at the next day's open, 0.1% worse, with Angel One's delivery charges. Whole shares only.
 */
final class StockRuleBook {

    private StockRuleBook() {}

    static final String WINNERS = "WINNERS", MODEL = "MODEL";
    static final double START_MONEY = 250_000;
    static final int STOCKS = 20, KEEP_WITHIN = 40, PICK_EVERY = 20;
    static final double SLIPPAGE = 0.001;
    static final String FUND = "NIFTYBEES";

    /** A new trial's first picks, made on {@code day}'s close. */
    static StockRuleTrial start(Day day, StockRuleRanking.Ranking ranking) {
        StockRuleTrial t = new StockRuleTrial();
        t.setStartedOn(day.date().toString());
        for (String rule : List.of(WINNERS, MODEL)) {
            Portfolio p = new Portfolio();
            p.setRule(rule);
            p.setCash(START_MONEY);
            t.getPortfolios().add(p);
        }
        t.setAverageValue(START_MONEY);
        pick(t, ranking);
        t.setLastDay(day.date().toString());
        t.getHistory().add(new Point(day.date().toString(), START_MONEY, START_MONEY, START_MONEY, START_MONEY));
        return t;
    }

    /** Plays the next trading day. {@code ranking} is only asked for on a day the rules pick. */
    static void play(StockRuleTrial t, Day day, Supplier<StockRuleRanking.Ranking> ranking) {
        Map<Holding, Double> lastClose = new java.util.IdentityHashMap<>();
        for (Portfolio p : t.getPortfolios()) p.getHoldings().forEach(h -> lastClose.put(h, adjust(h, day)));
        t.getAverage().forEach(h -> lastClose.put(h, adjust(h, day)));
        if (t.getFund() != null) adjust(t.getFund(), day);

        for (Portfolio p : t.getPortfolios()) {
            sell(p, day, lastClose);
            buy(p, day);
            for (Holding h : p.getHoldings()) h.setLastPrice(close(h, day));
        }
        replaceAverage(t, day);
        t.getAverage().forEach(h -> h.setLastPrice(close(h, day)));
        if (t.getFund() == null) {
            Bar b = day.bySymbol().get(FUND);
            if (b != null) t.setFund(holding(b, START_MONEY / b.open(), b.open(), day));
        }
        if (t.getFund() != null) t.getFund().setLastPrice(close(t.getFund(), day));

        t.setLastDay(day.date().toString());
        t.setDaysSincePick(t.getDaysSincePick() + 1);
        t.getHistory().add(new Point(t.getLastDay(), worth(t.getPortfolios().get(0)), worth(t.getPortfolios().get(1)), averageWorth(t),
            t.getFund() == null ? START_MONEY : t.getFund().getShares() * t.getFund().getLastPrice()));
        if (t.getDaysSincePick() >= PICK_EVERY) pick(t, ranking.get());
    }

    static double worth(Portfolio p) {
        return p.getCash() + p.getHoldings().stream().mapToDouble(h -> h.getShares() * h.getLastPrice()).sum();
    }

    private static double averageWorth(StockRuleTrial t) {
        return t.getAverageValue() * t.getAverage().stream().mapToDouble(h -> h.getLastPrice() / h.getEntry()).average().orElse(1);
    }

    private static void pick(StockRuleTrial t, StockRuleRanking.Ranking ranking) {
        t.setDaysSincePick(0);
        t.setAverageNext(new ArrayList<>(ranking.universe().stream().map(StockRuleBook::pick).toList()));
        for (Portfolio p : t.getPortfolios()) {
            List<Bar> best = WINNERS.equals(p.getRule()) ? ranking.winners() : ranking.model();
            Map<String, Integer> place = new HashMap<>();
            for (int i = 0; i < best.size(); i++) place.put(best.get(i).symbol(), i);
            Set<String> held = new HashSet<>();
            for (Holding h : p.getHoldings()) {
                h.setLeaving(place.getOrDefault(h.getSymbol(), Integer.MAX_VALUE) >= KEEP_WITHIN);
                held.add(h.getSymbol());
            }
            long staying = p.getHoldings().stream().filter(h -> !h.isLeaving()).count();
            // One share must fit in one stock's slice of the money, as it must for a real account this size.
            double slice = worth(p) / STOCKS;
            p.setToBuy(new ArrayList<>(best.stream().filter(b -> !held.contains(b.symbol()) && b.close() * 1.02 <= slice)
                .limit(Math.max(0, STOCKS - staying)).map(StockRuleBook::pick).toList()));
        }
    }

    private static Pick pick(Bar b) { return new Pick(b.symbol(), b.isin(), b.close()); }

    /** Follows a rename and a split; returns the last close in today's shares. */
    private static double adjust(Holding h, Day day) {
        Bar b = day.find(h.getSymbol(), h.getIsin());
        if (b == null) return h.getLastPrice();
        h.setSymbol(b.symbol());
        h.setIsin(b.isin());
        double f = StockRuleRanking.splitFactor(b.open(), h.getLastPrice());
        if (f != 1) {
            h.setShares(h.getShares() / f);
            h.setEntry(h.getEntry() * f);
            h.setLastPrice(h.getLastPrice() * f);
        }
        return h.getLastPrice();
    }

    private static double close(Holding h, Day day) {
        Bar b = day.find(h.getSymbol(), h.getIsin());
        return b == null ? h.getLastPrice() : b.close();
    }

    private static void sell(Portfolio p, Day day, Map<Holding, Double> lastClose) {
        for (Holding h : List.copyOf(p.getHoldings())) {
            Bar b = h.isLeaving() ? day.find(h.getSymbol(), h.getIsin()) : null;
            // Not traded, or stuck at its lower limit with no buyers: try again the next day.
            if (b == null || atLowerLimit(b, lastClose.get(h))) continue;
            double price = b.open() * (1 - SLIPPAGE), value = price * h.getShares(), charge = StockBotCharges.sell(value);
            p.setCash(p.getCash() + value - charge);
            p.setCharges(p.getCharges() + charge);
            double profit = value - charge - h.getPaid();
            p.getClosed().add(new Closed(h.getSymbol(), h.getBoughtOn(), day.date().toString(), h.getEntry(), price, profit, profit / h.getPaid() * 100));
            p.getHoldings().removeIf(x -> x == h);
        }
    }

    /** Stuck at its lower price limit all day: plenty to buy, but nobody to sell to. */
    static boolean atLowerLimit(Bar b, double lastClose) { return b.high() == b.low() && b.open() < lastClose * 0.985; }

    /**
     * Whether an order at the open would have been filled: the stock traded, and wasn't locked at one
     * price for want of sellers. One stuck at its lower limit is bought, as a real order would be.
     *
     * @param lastClose the close before, in the shares of that day; 0 when unknown
     */
    static boolean buyable(Bar b, double lastClose) {
        if (b == null) return false;
        return b.high() != b.low() || atLowerLimit(b, lastClose * StockRuleRanking.splitFactor(b.open(), lastClose));
    }

    private static void buy(Portfolio p, Day day) {
        int left = p.getToBuy().size();
        for (Pick pick : p.getToBuy()) {
            double money = Math.max(0, p.getCash()) / left--;
            Bar b = day.find(pick.getSymbol(), pick.getIsin());
            if (!buyable(b, pick.getClose())) continue;   // left out this time
            double price = b.open() * (1 + SLIPPAGE);
            double shares = Math.floor((money - StockBotCharges.buy(money)) / price);
            if (shares < 1) continue;
            double charge = StockBotCharges.buy(shares * price);
            Holding h = holding(b, shares, price, day);
            h.setPaid(shares * price + charge);
            p.setCash(p.getCash() - h.getPaid());
            p.setCharges(p.getCharges() + charge);
            p.getHoldings().add(h);
        }
        p.getToBuy().clear();
    }

    private static void replaceAverage(StockRuleTrial t, Day day) {
        if (t.getAverageNext().isEmpty()) return;
        for (Holding h : t.getAverage()) {
            Bar b = day.find(h.getSymbol(), h.getIsin());
            if (b != null) h.setLastPrice(b.open());
        }
        t.setAverageValue(averageWorth(t));
        List<Holding> next = new ArrayList<>();
        for (Pick pick : t.getAverageNext()) {
            Bar b = day.find(pick.getSymbol(), pick.getIsin());
            if (b != null) next.add(holding(b, 0, b.open(), day));
        }
        t.setAverage(next);
        t.getAverageNext().clear();
    }

    private static Holding holding(Bar b, double shares, double price, Day day) {
        Holding h = new Holding();
        h.setSymbol(b.symbol());
        h.setIsin(b.isin());
        h.setBoughtOn(day.date().toString());
        h.setShares(shares);
        h.setEntry(price);
        h.setLastPrice(price);
        h.setPaid(shares * price);
        return h;
    }
}
