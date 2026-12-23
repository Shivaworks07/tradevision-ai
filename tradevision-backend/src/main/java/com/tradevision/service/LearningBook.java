package com.tradevision.service;

import com.tradevision.model.LearningTrial;
import com.tradevision.model.LearningTrial.Account;
import com.tradevision.model.LearningTrial.Closed;
import com.tradevision.model.LearningTrial.Holding;
import com.tradevision.model.LearningTrial.Order;
import com.tradevision.model.LearningTrial.Point;
import com.tradevision.model.StockCallDay.Call;
import com.tradevision.service.NseDailyPrices.Bar;
import com.tradevision.service.NseDailyPrices.Day;

import java.util.ArrayList;
import java.util.List;

/**
 * Plays the learning trial's two paper accounts a day at a time, with the stock bot's swing rules:
 * buy at the next open, sell at the stop or at Target 1 (1.5 times as far), at most 15 stocks. A
 * price that opens beyond the stop sells at that worse price; a day that touches both counts as
 * the stop. After 60 trading days a trade is closed at that day's close.
 */
final class LearningBook {

    private LearningBook() {}

    static final double START_MONEY = 250_000;
    static final int SLOTS = 15, LONGEST = 60;
    static final double SLIPPAGE = 0.001, TARGET_TO_RISK = 1.5;
    /** The size a trade's percent result is worked out for: one slot of the starting money, rounded down. */
    private static final double TYPICAL_TRADE = 12_500;

    static Account account() {
        Account a = new Account();
        a.setCash(START_MONEY);
        return a;
    }

    static double worth(Account a) {
        return a.getCash() + a.getHoldings().stream().mapToDouble(h -> h.getShares() * h.getLastPrice()).sum();
    }

    /** Fills yesterday's orders and plays the day's prices. */
    static void play(LearningTrial t, Day day) {
        for (Account a : List.of(t.getToday(), t.getModel())) {
            a.getHoldings().forEach(h -> adjust(h, day));
            buy(a, day);
            sell(a, day);
        }
        if (t.getFund() == null) {
            Bar b = day.bySymbol().get(StockRuleBook.FUND);
            if (b != null) t.setFund(holding(b, START_MONEY / b.open(), b.open(), day));
        } else {
            adjust(t.getFund(), day);
        }
        if (t.getFund() != null) t.getFund().setLastPrice(close(t.getFund(), day));
        t.setLastDay(day.date().toString());
        t.getHistory().add(new Point(t.getLastDay(), worth(t.getToday()), worth(t.getModel()),
            t.getFund() == null ? START_MONEY : t.getFund().getShares() * t.getFund().getLastPrice()));
    }

    /** Orders for the next open: the best of {@code ranked} that aren't held, as many as there are free slots. */
    static void order(Account a, List<Call> ranked) {
        double slice = worth(a) / SLOTS;
        a.setToBuy(new ArrayList<>(ranked.stream()
            .filter(c -> a.getHoldings().stream().noneMatch(h -> h.getIsin().equals(c.getIsin()) || h.getSymbol().equals(c.getSymbol())))
            .filter(c -> c.getPrice() * 1.02 <= slice)
            .limit(Math.max(0, SLOTS - a.getHoldings().size()))
            .map(c -> new Order(c.getSymbol(), c.getIsin(), c.getRisk(), c.getConfidence(), c.getPrice())).toList()));
    }

    /**
     * How a call ended, in percent after charges.
     *
     * @param after the trading days after the call, oldest first
     * @return null while it is still running; NaN when it could not have been bought
     */
    static Double result(Call call, List<Day> after) {
        if (after.isEmpty()) return null;
        Bar first = after.get(0).find(call.getSymbol(), call.getIsin());
        if (first == null) return Double.NaN;
        Holding h = holding(first, 1, first.open(), after.get(0));
        levels(h, call.getRisk());
        for (Day day : after) {
            adjust(h, day);
            Exit e = exit(h, day);
            if (e != null) {
                double shares = TYPICAL_TRADE / h.getEntry(), out = shares * e.price;
                double cost = StockBotCharges.buy(TYPICAL_TRADE) + StockBotCharges.sell(out) + SLIPPAGE * (TYPICAL_TRADE + out);
                return (out - TYPICAL_TRADE - cost) / TYPICAL_TRADE * 100;
            }
        }
        return null;
    }

    private record Exit(double price, String reason) {}

    /** Counts the day; the sale it brings, if any. */
    private static Exit exit(Holding h, Day day) {
        h.setDays(h.getDays() + 1);
        Bar b = day.find(h.getSymbol(), h.getIsin());
        if (b != null) {
            h.setLastPrice(b.close());
            if (b.open() <= h.getStop()) return new Exit(b.open(), "STOP");
            if (b.low() <= h.getStop()) return new Exit(h.getStop(), "STOP");
            if (h.getDays() > 1 && b.open() >= h.getTarget()) return new Exit(b.open(), "TARGET");
            if (b.high() >= h.getTarget()) return new Exit(h.getTarget(), "TARGET");
        }
        return h.getDays() >= LONGEST ? new Exit(h.getLastPrice(), "TIME") : null;
    }

    private static void sell(Account a, Day day) {
        for (Holding h : List.copyOf(a.getHoldings())) {
            Bar b = day.find(h.getSymbol(), h.getIsin());
            boolean stuck = b != null && StockRuleBook.atLowerLimit(b, h.getLastPrice());
            Exit e = exit(h, day);
            if (e == null || stuck) continue;   // stuck at its lower limit, nobody buys: it leaves on a later day
            double price = e.price * (1 - SLIPPAGE), value = price * h.getShares(), charge = StockBotCharges.sell(value);
            double profit = value - charge - h.getPaid();
            a.setCash(a.getCash() + value - charge);
            a.setCharges(a.getCharges() + charge);
            a.getClosed().add(new Closed(h.getSymbol(), h.getBoughtOn(), day.date().toString(), h.getEntry(), price, e.reason, profit, profit / h.getPaid() * 100));
            a.getHoldings().removeIf(x -> x == h);
        }
    }

    private static void buy(Account a, Day day) {
        double slice = worth(a) / SLOTS;
        for (Order o : a.getToBuy()) {
            Bar b = day.find(o.getSymbol(), o.getIsin());
            if (!StockRuleBook.buyable(b, o.getClose())) continue;
            double money = Math.min(slice, a.getCash()), price = b.open() * (1 + SLIPPAGE);
            double shares = Math.floor((money - StockBotCharges.buy(money)) / price);
            if (shares < 1) continue;
            double charge = StockBotCharges.buy(shares * price);
            Holding h = holding(b, shares, price, day);
            h.setConfidence(o.getConfidence());
            levels(h, o.getRisk());
            h.setPaid(shares * price + charge);
            a.setCash(a.getCash() - h.getPaid());
            a.setCharges(a.getCharges() + charge);
            a.getHoldings().add(h);
        }
        a.getToBuy().clear();
    }

    private static void levels(Holding h, double risk) {
        h.setStop(h.getEntry() * (1 - risk));
        h.setTarget(h.getEntry() * (1 + TARGET_TO_RISK * risk));
    }

    /** Follows a rename and a split. */
    private static void adjust(Holding h, Day day) {
        Bar b = day.find(h.getSymbol(), h.getIsin());
        if (b == null) return;
        h.setSymbol(b.symbol());
        h.setIsin(b.isin());
        double f = h.getDays() == 0 && h.getBoughtOn().equals(day.date().toString()) ? 1 : StockRuleRanking.splitFactor(b.open(), h.getLastPrice());
        if (f == 1) return;
        h.setShares(h.getShares() / f);
        h.setEntry(h.getEntry() * f);
        h.setStop(h.getStop() * f);
        h.setTarget(h.getTarget() * f);
        h.setLastPrice(h.getLastPrice() * f);
    }

    private static double close(Holding h, Day day) {
        Bar b = day.find(h.getSymbol(), h.getIsin());
        return b == null ? h.getLastPrice() : b.close();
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
