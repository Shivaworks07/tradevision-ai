package com.tradevision.service;

import com.tradevision.model.StockBotTrade;
import com.tradevision.model.StockBotTrade.Fill;
import com.tradevision.repository.StockBotTradeRepository;
import com.tradevision.service.angelone.AngelOneClient;
import com.tradevision.service.angelone.AngelOneClient.GttRule;
import com.tradevision.service.angelone.AngelOneClient.OrderInfo;
import com.tradevision.service.angelone.AngelOneClient.Scrip;
import com.tradevision.service.angelone.AngelOneClient.Session;
import com.tradevision.service.angelone.AngelOneException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * The live (Angel One) order lifecycle of a stock bot trade. Every step is saved before the
 * next request goes out, and nothing is treated as bought or sold until Angel One's order book
 * says so:
 *
 * <ul>
 *   <li>A buy is saved as PENDING before it is sent. A lost reply (timeout, dropped connection,
 *       5xx) leaves it PENDING; the order book is then searched for it. Only when the order book
 *       shows no such order <em>and</em> no shares were added, after a grace period, is it FAILED.</li>
 *   <li>The quantity that actually filled becomes the trade's quantity, and the GTT stop-loss is
 *       placed for exactly that.</li>
 *   <li>An exit is only started by the caller that won the atomic OPEN→CLOSING claim. The GTT is
 *       cancelled first (so it cannot sell the same shares again); if that fails because the GTT
 *       already fired and its limit order is stuck below a gap, that order is cancelled instead.
 *       The trade closes only when Angel One reports the sell filled; a refused or part-filled sell
 *       puts the remaining shares back to OPEN with a fresh stop-loss.</li>
 *   <li>Only orders proven to be the bot's are ever adopted or cancelled: by the id Angel One
 *       returned, by the bot's own order tag, or as the order of a stop-loss rule Angel One says
 *       has fired (see {@link #stopOrder}). An order that merely looks alike is the user's.</li>
 *   <li>The bot's shares are the sum of its own recorded fills, never "holdings minus what was
 *       held before", so the user can trade the same stock by hand (see {@link #reconcile}).</li>
 *   <li>Every request that changes something at Angel One is preceded by {@link Lease#require},
 *       and every save is refused once a newer run has saved the trade.</li>
 *   <li>When the state cannot be worked out safely (two candidate orders, shares that appeared
 *       with no order) the trade is flagged {@code needsReview}, the user is alerted, and the bot
 *       leaves it alone.</li>
 * </ul>
 *
 * Every Angel One field used here is from its official SDKs (smartapi-python, smartapigo).
 */
@Component
public class StockBotOrders {

    private static final Logger log = LoggerFactory.getLogger(StockBotOrders.class);
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    /** How long a lost order may take to show up in the order book before "not there" is believed. */
    static final long LOST_ORDER_GRACE_SEC = 10 * 60;
    /** Exit attempts in a row that may fail before the trade is flagged for a person to check. */
    static final int MAX_EXIT_ATTEMPTS = 3;
    /** A live buy is skipped when Angel One's price and the quote the signal used differ by more than this. */
    static final double MAX_PRICE_GAP = 0.015;
    /** A buy's limit sits this far above Angel One's price, a sell's this far below, so it fills like a market order would. */
    static final double BUY_LIMIT_BAND = 0.005;
    static final double SELL_LIMIT_BAND = 0.01;
    /** NSE's price step that every limit price is rounded to. */
    static final BigDecimal TICK = new BigDecimal("0.05");
    /** A buy or sell still unfilled this long after it was sent is cancelled; what filled is kept. */
    static final long ORDER_TIMEOUT_SEC = 3 * 60;
    /**
     * A trade claimed for an exit (CLOSING) with no sell sent yet is only given back to OPEN after
     * this long: until then another runner may be about to send that sell. The exit sends its sell
     * within a few Angel One calls of the claim (at most about a minute with every timeout hit).
     */
    static final long STALE_CLAIM_SEC = 3 * 60;

    /** Another run now holds this user's lock: the current one must stop without touching anything else. */
    static class LostLeaseException extends RuntimeException {
        LostLeaseException() { super("Another run took over."); }
    }

    /**
     * One run's hold on its user's lock. {@code renew} extends it and says whether it is still
     * held; {@code fence} is the lock's generation, which only ever goes up (0 = no lock, tests).
     */
    record Lease(BooleanSupplier renew, long fence) {
        void require() { if (!renew.getAsBoolean()) throw new LostLeaseException(); }
    }

    private final AngelOneClient angel;
    private final StockBotTradeRepository trades;
    private StockBotAlerts alerts;   // absent in some tests
    private Clock clock = Clock.systemUTC();

    public StockBotOrders(AngelOneClient angel, StockBotTradeRepository trades) {
        this.angel = angel;
        this.trades = trades;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setAlerts(StockBotAlerts alerts) { this.alerts = alerts; }

    void setClock(Clock clock) { this.clock = clock; }

    /** Saves a trade unless anyone has changed it since it was read; then this run's copy is out of date and it stops. */
    private void save(StockBotTrade t, Lease lease) {
        t.setFence(lease.fence());
        if (!trades.saveFenced(t)) throw new LostLeaseException();
    }

    /** Saves a note about a trade the caller could not finish checking. */
    void note(StockBotTrade t, String note, Lease lease) {
        t.setNote(note);
        save(t, lease);
    }

    // ── Buy ─────────────────────────────────────────────────

    /**
     * Sends a live delivery buy sized to {@code maxPerTradeInr} at Angel One's price. The trade is saved as PENDING
     * before anything is sent, so a crash or a lost reply can never leave an order without a
     * record. If that first save fails, no order is sent.
     * Returns why the buy was skipped before anything was saved or sent (Angel One's price
     * missing, too far from the quote, or outside the stop-loss and target), or null once the
     * trade is PENDING or settled.
     */
    String submitBuy(Session s, StockBotTrade t, double maxPerTradeInr, Lease lease) {
        Scrip scrip = angel.findNseEquity(s, t.getSymbol())
            .orElseThrow(() -> new AngelOneException("not found on NSE at Angel One", "", false));
        // The order is sized and checked on Angel One's own price, not the third-party quote the
        // signal came from: a stale or wrong quote must not decide a real order (SB-09).
        double ltp = angel.ltp(s, scrip.tradingSymbol(), scrip.symbolToken());
        if (ltp <= 0) return "no price from Angel One right now";
        double quoted = t.getEntryPrice();
        if (quoted > 0 && Math.abs(ltp - quoted) / quoted > MAX_PRICE_GAP) {
            return String.format(java.util.Locale.ROOT, "Angel One's price ₹%.2f is more than %.1f%% from the quote ₹%.2f; skipped",
                ltp, MAX_PRICE_GAP * 100, quoted);
        }
        if (!(t.getStopLoss() < ltp && ltp < t.getTarget())) {
            return String.format(java.util.Locale.ROOT, "Angel One's price ₹%.2f is outside the stop-loss and target; skipped", ltp);
        }
        int qty = (int) Math.floor(maxPerTradeInr / ltp);
        if (qty < 1) return String.format(java.util.Locale.ROOT, "one share costs more than ₹%.0f", maxPerTradeInr);
        t.setRequestedQuantity(qty);
        t.setEntryPrice(Math.round(ltp * 100) / 100.0);
        t.setTradingSymbol(scrip.tradingSymbol());
        t.setSymbolToken(scrip.symbolToken());
        t.setHeldBefore(angel.heldQuantity(s, scrip.tradingSymbol()));
        t.setStatus(StockBotTrade.PENDING);
        t.setQuantity(0);
        t.setEntryConfirmed(false);
        t.setBuyRequestedAt(clock.instant());
        t.setNote("Buy sent to Angel One; waiting for it to fill.");
        // The id is chosen here so the order's tag is in the same save as the PENDING record.
        if (t.getId() == null) t.setId(new org.bson.types.ObjectId().toHexString());
        t.setBuyOrderTag(tag("B", t));
        t.setFence(lease.fence());
        lease.require();
        trades.save(t);   // a new record: nothing to fence against yet

        lease.require();
        try {
            t.setBuyOrderId(angel.placeDeliveryLimitOrder(s, scrip, "BUY", t.getRequestedQuantity(), buyLimit(ltp), t.getBuyOrderTag()));
        } catch (AngelOneException e) {
            if (e.isOutcomeUnknown()) {
                t.setNote("No clear answer from Angel One about the buy (" + e.getMessage()
                    + "). It may have gone through: the bot checks Angel One's order book before doing anything else with "
                    + t.getSymbol() + ".");
                save(t, lease);
                return null;
            }
            fail(t, "Angel One refused the buy: " + e.getMessage());
            save(t, lease);
            if (e.isSessionExpired()) throw e;
            return null;
        }
        // If this save fails the order book still finds the order on the next run, by its tag.
        save(t, lease);
        resolveBuy(s, t, lease);
        return null;
    }

    static BigDecimal buyLimit(double ltp) {
        return BigDecimal.valueOf(ltp * (1 + BUY_LIMIT_BAND)).divide(TICK, 0, RoundingMode.CEILING).multiply(TICK);
    }

    static BigDecimal sellLimit(double ltp) {
        BigDecimal p = BigDecimal.valueOf(ltp * (1 - SELL_LIMIT_BAND)).divide(TICK, 0, RoundingMode.FLOOR).multiply(TICK);
        return p.signum() > 0 ? p : TICK;
    }

    /**
     * Asks Angel One to cancel an order still open {@link #ORDER_TIMEOUT_SEC} after it was sent.
     * The order book then shows it "cancelled" with whatever filled, which the next run books.
     * A failed cancel is tried again on the next run.
     */
    private boolean cancelIfStale(Session s, OrderInfo o, Instant sentAt, Lease lease) {
        if (sentAt == null || clock.instant().getEpochSecond() - sentAt.getEpochSecond() < ORDER_TIMEOUT_SEC) return false;
        lease.require();
        try {
            angel.cancelOrder(s, o.variety(), o.orderId());
        } catch (AngelOneException e) {
            if (e.isSessionExpired()) throw e;
            log.info("[StockBot] cancel of order {} failed, retrying next run: {}", o.orderId(), e.getMessage());
        }
        return true;
    }

    /** Angel One's last price for a live trade's listing, or 0 when it has none. */
    double livePrice(Session s, StockBotTrade t) {
        if (t.getTradingSymbol() == null || t.getSymbolToken() == null) return 0;
        return angel.ltp(s, t.getTradingSymbol(), t.getSymbolToken());
    }

    /** Works out what happened to a PENDING buy. A missing reply alone never decides it. */
    void resolveBuy(Session s, StockBotTrade t, Lease lease) {
        List<OrderInfo> book = angel.orders(s);
        OrderInfo o;
        if (t.getBuyOrderId() != null) {
            o = byId(book, t.getBuyOrderId());
            if (o == null) {
                if (withinGrace(t.getBuyRequestedAt())) { waiting(t, "Waiting for the buy to show in Angel One's order book.", lease); return; }
                review(t, "Angel One's order book does not show buy order " + t.getBuyOrderId() + ". Check it in the Angel One app.", lease);
                return;
            }
        } else {
            List<OrderInfo> found = tagged(book, t.getBuyOrderTag());
            if (found.size() > 1) {
                review(t, "Angel One shows " + found.size() + " buys of " + t.getSymbol()
                    + " with the bot's tag; there should be one. Check them in the Angel One app.", lease);
                return;
            }
            if (found.isEmpty()) {
                if (withinGrace(t.getBuyRequestedAt())) { waiting(t, "Checking Angel One's order book for the buy.", lease); return; }
                if (hasLookalike(book, t, "BUY", t.getRequestedQuantity())) {
                    review(t, "Angel One shows a buy of " + t.getRequestedQuantity() + " " + t.getSymbol()
                        + " without the bot's tag. The bot cannot tell whether it is yours, so it left it alone. Check it in the Angel One app.", lease);
                    return;
                }
                int held = angel.heldQuantity(s, t.getTradingSymbol());
                if (held > t.getHeldBefore()) {
                    review(t, "Angel One shows more " + t.getSymbol() + " shares than before but no buy with the bot's tag. Check before the bot continues.", lease);
                    return;
                }
                fail(t, "Angel One has no record of the buy and no shares were added, so nothing was bought.");
                save(t, lease);
                return;
            }
            o = found.get(0);
            t.setBuyOrderId(o.orderId());
        }

        if (!o.isFinal()) {
            if (cancelIfStale(s, o, t.getBuyRequestedAt(), lease)) {
                waiting(t, "The buy did not fill within " + ORDER_TIMEOUT_SEC / 60 + " minutes; asked Angel One to cancel the rest.", lease);
                return;
            }
            waiting(t, "Waiting for Angel One to fill the buy (" + o.status() + ").", lease);
            return;
        }
        int filled = Math.min(o.filled(), t.getRequestedQuantity());
        if (filled <= 0) {
            fail(t, "Angel One " + o.status() + " the buy" + (o.reason().isBlank() ? "." : ": " + o.reason()));
            save(t, lease);
            return;
        }
        t.setQuantity(filled);
        if (o.averagePrice() > 0) t.setEntryPrice(round2(o.averagePrice()));
        t.setFills(new ArrayList<>(List.of(new Fill(o.orderId(), Fill.BUY, filled, t.getEntryPrice(), o.averagePrice() <= 0, clock.instant()))));
        t.setLastHeld(null);
        t.setEntryConfirmed(true);
        t.setStatus(StockBotTrade.OPEN);
        t.setNote(filled < t.getRequestedQuantity()
            ? "Partly filled: " + filled + " of " + t.getRequestedQuantity() + " shares. The stop-loss covers the " + filled + "."
            : null);
        save(t, lease);
        protect(s, t, lease);
    }

    // ── Stop-loss ───────────────────────────────────────────

    /**
     * Places the GTT stop-loss for the shares the bot holds, if there isn't one. That it is being
     * asked for is saved first, so an unclear answer or a crash leaves an open question which
     * {@link #settleStopRequest} answers from Angel One's own GTT list before another is ever
     * placed: a second rule could sell the same shares twice.
     */
    void protect(Session s, StockBotTrade t, Lease lease) {
        if (t.getGttRuleId() != null || t.getQuantity() <= 0 || t.isNeedsReview()) return;
        if (t.getGttRequestedAt() != null && (!settleStopRequest(s, t, lease) || t.getGttRuleId() != null)) return;
        BigDecimal trigger = BigDecimal.valueOf(t.getStopLoss()).setScale(2, RoundingMode.HALF_UP);
        // The GTT places a limit sell 1% under the trigger so a fast fall still fills. A gap below
        // that is handled by exit(): it cancels the stuck order and sells with a fresh limit under Angel One's price.
        BigDecimal limit = trigger.multiply(BigDecimal.valueOf(0.99)).setScale(1, RoundingMode.DOWN);
        t.setGttRequestedAt(clock.instant());
        t.setGttQuantity(t.getQuantity());
        t.setGttTrigger(trigger.doubleValue());
        t.setGttLimit(limit.doubleValue());
        save(t, lease);
        lease.require();
        try {
            t.setGttRuleId(angel.createStopLossGtt(s, scrip(t), t.getQuantity(), trigger, limit));
            t.setGttRequestedAt(null);
            t.setGttSeenWaitingAt(clock.instant());
        } catch (AngelOneException e) {
            if (e.isOutcomeUnknown()) {
                waiting(t, "No clear answer from Angel One about the stop-loss. The bot checks Angel One's GTT list before placing another.", lease);
                return;
            }
            t.setGttRequestedAt(null);   // a clear no: nothing was created
            t.setNote(appendNote(t.getNote(), "The stop-loss could not be placed at Angel One (" + e.getMessage()
                + "). The bot tries again on its next run and watches the stop itself while NSE is open."));
            save(t, lease);
            if (e.isSessionExpired()) throw e;
            return;
        }
        save(t, lease);
    }

    /**
     * Answers whether a stop-loss that got no clear reply exists, from Angel One's GTT list: a
     * sell rule for this stock with exactly the shares, trigger and limit asked for, made since.
     * Returns true once answered ({@code gttRuleId} is then the rule found, or null when there is
     * none and another may be placed); false while it is still open or needs the user.
     */
    private boolean settleStopRequest(Session s, StockBotTrade t, Lease lease) {
        List<GttRule> rules;
        try {
            rules = angel.gttRules(s);
        } catch (AngelOneException e) {
            if (e.isSessionExpired()) throw e;
            if (withinGrace(t.getGttRequestedAt())) waiting(t, "Could not read Angel One's GTT list yet (" + e.getMessage() + "); no stop-loss is placed until it can.", lease);
            else review(t, "Angel One gave no clear answer about the stop-loss and its GTT list could not be read. Check the GTT list in the Angel One app.", lease);
            return false;
        }
        String since = t.getGttRequestedAt().atZone(IST).toLocalDate().toString();
        List<GttRule> found = rules.stream()
            .filter(r -> !r.isCancelled() && "SELL".equals(r.side()) && "DELIVERY".equals(r.productType())
                && t.getTradingSymbol().equalsIgnoreCase(r.tradingSymbol()) && r.quantity() == t.getGttQuantity()
                && same(r.triggerPrice(), t.getGttTrigger()) && same(r.price(), t.getGttLimit())
                && (day(r.createdDate()) == null || day(r.createdDate()).compareTo(since) >= 0))
            .filter(r -> r.id().isEmpty() || (!t.getPastGttRuleIds().contains(r.id()) && !trades.existsByGttRuleId(r.id())))
            .toList();
        if (found.size() > 1) {
            review(t, "Angel One shows " + found.size() + " identical stop-loss rules for " + t.getGttQuantity() + " " + t.getSymbol()
                + ". Delete them in the Angel One app (GTT list), then press Mark checked: the bot places a new one.", lease);
            return false;
        }
        if (found.size() == 1 && found.get(0).id().isEmpty()) {
            review(t, "The stop-loss for " + t.getGttQuantity() + " " + t.getSymbol() + " is in place, but Angel One did not say its id, so the bot cannot manage it."
                + " Delete it in the Angel One app (GTT list), then press Mark checked: the bot places a new one.", lease);
            return false;
        }
        if (found.isEmpty()) {
            if (withinGrace(t.getGttRequestedAt())) { waiting(t, "Checking Angel One's GTT list for the stop-loss.", lease); return false; }
            t.setNote(null);
        } else {
            t.setGttRuleId(found.get(0).id());
            t.setNote(null);
        }
        t.setGttRequestedAt(null);
        save(t, lease);
        return true;
    }

    // ── Reconciling with Angel One ──────────────────────────

    /**
     * Checks an OPEN trade against Angel One before anything else is decided about it. The bot's
     * shares are the ones in its own record of fills; that record changes only for a fill that can
     * be shown to be the bot's: its stop-loss order, or shares that must be gone because the whole
     * account now holds fewer than the bot's own. Shares the user sells or buys by hand come out
     * of, or go to, the user's own.
     *
     * Returns true when the trade is still OPEN and its shares are confirmed; false when it was
     * closed, is waiting for a clearer picture, or was flagged for the user.
     */
    boolean reconcile(Session s, StockBotTrade t, Lease lease) {
        if (t.getFills() == null || t.getFills().isEmpty()) seedFills(t);
        if (t.ownedByFills() != t.getQuantity()) {
            review(t, "The bot's record of its " + t.getSymbol() + " buys and sells does not add up to the " + t.getQuantity() + " shares it should hold.", lease);
            return false;
        }
        boolean stopUnread = false;
        if (t.getGttRuleId() != null) {
            GttRule rule = null;
            try {
                rule = angel.gttRule(s, t.getGttRuleId());
            } catch (AngelOneException e) {
                if (e.isSessionExpired()) throw e;
                // Not knowing is safe here: selling needs the rule cancelled first, which fails if it has fired.
                log.info("[StockBot] stop-loss rule {} not read: {}", t.getGttRuleId(), e.getMessage());
                stopUnread = true;
            }
            if (t.getStopOrderId() != null || (rule != null && rule.isFired())) return settleStop(s, t, rule, lease);
            if (rule != null && rule.isCancelled()) {
                retireRule(t);
                t.setNote("The stop-loss was no longer at Angel One; the bot places it again.");
                save(t, lease);
            } else if (rule != null && !rule.isWaiting()) {
                return unclear(t, "Angel One gives the stop-loss for " + t.getSymbol() + " the status \"" + rule.status()
                    + "\", which the bot does not know. Check in the Angel One app whether it is still in place.", lease);
            } else if (rule != null) {
                t.setGttSeenWaitingAt(clock.instant());
            }
        }

        int held = angel.heldQuantity(s, t.getTradingSymbol());
        if (held < t.getQuantity()) return missingShares(s, t, held, lease);
        if (t.getLastHeld() != null && held < t.getLastHeld()) {
            if (stopUnread) {
                return unclear(t, "Some " + t.getSymbol() + " shares were sold, and Angel One does not say whether the bot's stop-loss sold them."
                    + " Check in the Angel One app.", lease);
            }
            t.setNote((t.getLastHeld() - held) + " " + t.getSymbol() + " shares were sold outside the bot; they count as your own. "
                + "The bot still holds its " + t.getQuantity() + ". Use Sell now to sell those.");
        }
        t.setLastHeld(held);
        t.setMismatchSince(null);
        save(t, lease);
        return true;
    }

    /** Books what a stop-loss that fired has sold, from its own order. */
    private boolean settleStop(Session s, StockBotTrade t, GttRule rule, Lease lease) {
        List<OrderInfo> found = stopOrder(angel.orders(s), t, rule);
        if (found.size() == 1) {
            OrderInfo o = found.get(0);
            t.setStopOrderId(o.orderId());
            t.setMismatchSince(null);
            if (!o.isFinal()) { save(t, lease); return true; }   // still trying to fill; exit() can cancel it by its id
            bookStop(t, o);
            save(t, lease);
            return StockBotTrade.OPEN.equals(t.getStatus()) || t.getQuantity() > 0;
        }
        // The order book only covers today. A rule that fired after the last run of an earlier day is
        // booked only when the account lost exactly its shares since the last check that added up.
        if (found.isEmpty() && !firedToday(t, rule) && t.getLastHeld() != null) {
            int held = angel.heldQuantity(s, t.getTradingSymbol());
            if (t.getLastHeld() - held == t.getQuantity()) {
                bookSell(t, null, Fill.STOP, t.getQuantity(), t.getStopLoss(), true);
                retireRule(t);
                t.setExitReason("BROKER_STOP");
                closeTrade(t);
                t.setNote("Sold by the stop-loss at Angel One; exit price taken as the stop, Angel One's fill was not found.");
                save(t, lease);
                return false;
            }
        }
        return unclear(t, "Angel One says the stop-loss for " + t.getSymbol() + " fired, but "
            + (found.size() > 1 ? found.size() + " orders look like its sell." : "its sell order was not found.")
            + " Check in the Angel One app whether the bot's " + t.getQuantity() + " shares were sold.", lease);
    }

    /**
     * The order a fired stop-loss rule sent. Angel One documents no link from an order to its GTT
     * rule, so this needs all of: the bot's own rule, by id, reported as fired; fired today; and
     * an untagged delivery sell with exactly the rule's shares and limit price that belongs to no
     * other trade. The rule's order must be in today's book, so if exactly one fits, it is that
     * one; if several do, the answer is "unclear", never a pick. Once known it is found by id.
     */
    private List<OrderInfo> stopOrder(List<OrderInfo> book, StockBotTrade t, GttRule rule) {
        if (t.getStopOrderId() != null) {
            OrderInfo o = byId(book, t.getStopOrderId());
            return o == null ? List.of() : List.of(o);
        }
        if (rule == null || !rule.isFired() || !firedToday(t, rule) || t.getGttLimit() <= 0) return List.of();
        return book.stream()
            .filter(o -> "SELL".equals(o.side()) && "DELIVERY".equals(o.productType()) && blank(o.orderTag()) && !blank(o.orderId())
                && t.getTradingSymbol().equalsIgnoreCase(o.tradingSymbol())
                && o.quantity() == t.getGttQuantity() && same(o.limitPrice(), t.getGttLimit())
                && !knownOrder(t, o.orderId()))
            .toList();
    }

    /** Whether the rule fired today: it was seen waiting earlier today, or Angel One says it changed today. */
    private boolean firedToday(StockBotTrade t, GttRule rule) {
        String today = clock.instant().atZone(IST).toLocalDate().toString();
        return (t.getGttSeenWaitingAt() != null && today.equals(t.getGttSeenWaitingAt().atZone(IST).toLocalDate().toString()))
            || (rule != null && today.equals(day(rule.updatedDate())));
    }

    private void bookStop(StockBotTrade t, OrderInfo o) {
        int filled = Math.min(o.filled(), t.getQuantity());
        boolean priced = o.averagePrice() > 0;
        if (filled > 0) bookSell(t, o.orderId(), Fill.STOP, filled, priced ? o.averagePrice() : t.getStopLoss(), !priced);
        retireRule(t);
        if (t.getQuantity() == 0) {
            t.setExitReason("BROKER_STOP");
            closeTrade(t);
            t.setNote("Sold by the stop-loss at Angel One" + (priced ? "." : "; exit price taken as the stop."));
        } else {
            t.setNote("The stop-loss at Angel One sold " + filled + " shares (" + o.status() + "); " + t.getQuantity() + " are still held.");
        }
    }

    /**
     * The whole account holds fewer shares than the bot's own, so some of the bot's are certainly
     * gone. They are booked as sold by hand only when today's order book shows sells that cover
     * them and the bot's own stop-loss did not make those sells; anything else is unclear.
     */
    private boolean missingShares(Session s, StockBotTrade t, int held, Lease lease) {
        int gone = t.getQuantity() - held;
        String what = "Angel One shows " + held + " " + t.getSymbol() + " shares but the bot holds " + t.getQuantity();
        if (withinGrace(t.getBuyRequestedAt())) { waiting(t, what + "; the new shares may not show yet.", lease); return false; }
        List<OrderInfo> sells = angel.orders(s).stream()
            .filter(o -> o.isFinal() && o.filled() > 0 && "SELL".equals(o.side()) && "DELIVERY".equals(o.productType())
                && t.getTradingSymbol().equalsIgnoreCase(o.tradingSymbol()) && !knownOrder(t, o.orderId()))
            .toList();
        int sold = sells.stream().mapToInt(OrderInfo::filled).sum();
        if (sold < gone) return unclear(t, what + ", and no sell explains the difference.", lease);
        if (t.getGttRuleId() != null) {
            // The stop-loss must not stay for shares that are gone. Cancelling it also proves it did not make these sells.
            lease.require();
            try {
                angel.cancelGtt(s, t.getGttRuleId(), t.getSymbolToken());
            } catch (AngelOneException e) {
                if (e.isSessionExpired()) throw e;
                return unclear(t, what + ", and its stop-loss could not be cancelled (" + e.getMessage() + ").", lease);
            }
            retireRule(t);
        }
        boolean priced = sold == gone && sells.stream().allMatch(o -> o.averagePrice() > 0);
        double price = priced ? sells.stream().mapToDouble(o -> o.filled() * o.averagePrice()).sum() / sold : t.getStopLoss();
        bookSell(t, null, Fill.HAND, gone, price, !priced);
        t.setLastHeld(held);
        t.setMismatchSince(null);
        if (t.getQuantity() == 0) {
            t.setExitReason("MANUAL");
            closeTrade(t);
            t.setNote("Sold by hand at Angel One" + (priced ? "." : "; exit price taken as the stop, the exact price was not found."));
            save(t, lease);
            return false;
        }
        t.setNote(gone + " of the bot's shares were sold by hand at Angel One; " + t.getQuantity() + " are still held.");
        save(t, lease);
        return true;
    }

    /** Angel One's numbers do not match the bot's record: wait a while in case they catch up, then ask the user. */
    private boolean unclear(StockBotTrade t, String what, Lease lease) {
        if (t.getMismatchSince() == null) t.setMismatchSince(clock.instant());
        if (withinGrace(t.getMismatchSince())) waiting(t, what + " Checking again on the next run.", lease);
        else { t.setMismatchSince(null); review(t, what, lease); }
        return false;
    }

    /** Books a sell of the bot's shares once: an order already in the record is never counted again. */
    private void bookSell(StockBotTrade t, String orderId, String kind, int shares, double price, boolean estimated) {
        if (orderId != null && t.getFills().stream().anyMatch(f -> orderId.equals(f.orderId()))) return;
        t.getFills().add(new Fill(orderId, kind, shares, round2(price), estimated, clock.instant()));
        sold(t, shares, price, estimated);
    }

    /** The record of a trade saved before fills were kept: what it bought, and what it has sold. */
    private void seedFills(StockBotTrade t) {
        t.setFills(new ArrayList<>());
        t.getFills().add(new Fill(t.getBuyOrderId(), Fill.BUY, t.getQuantity() + t.getSoldQuantity(), t.getEntryPrice(), false, t.getOpenedAt()));
        if (t.getSoldQuantity() > 0) {
            t.getFills().add(new Fill(null, Fill.SELL, t.getSoldQuantity(), t.getExitPrice(), t.isExitPriceEstimated(), t.getOpenedAt()));
        }
    }

    /** The current stop-loss rule is gone or used up. */
    private void retireRule(StockBotTrade t) {
        if (t.getGttRuleId() != null) t.getPastGttRuleIds().add(t.getGttRuleId());
        t.setGttRuleId(null);
        t.setGttSeenWaitingAt(null);
        t.setStopOrderId(null);
    }

    /**
     * A flagged trade is left alone, but not unwatched: once a day the user is alerted if its price
     * is at or below the stop-loss.
     */
    void watchFlagged(Session s, StockBotTrade t, Lease lease) {
        if (t.getQuantity() <= 0) return;
        double price = livePrice(s, t);
        if (price <= 0 || price > t.getStopLoss()) return;
        String today = clock.instant().atZone(IST).toLocalDate().toString();
        if (today.equals(t.getStopAlertOn())) return;
        t.setStopAlertOn(today);
        save(t, lease);
        if (alerts != null) alerts.belowStop(t, price);
    }

    // ── Exit ────────────────────────────────────────────────

    /**
     * Sells the bot's shares of a trade the caller has already claimed (status CLOSING). The trade
     * is CLOSED only once Angel One confirms the sell; anything else returns it to OPEN.
     */
    void exit(Session s, StockBotTrade t, String reason, Lease lease) {
        t.setStatus(StockBotTrade.CLOSING);
        // A stop-loss that may exist unseen could sell the same shares again: find out first.
        if (t.getGttRuleId() == null && t.getGttRequestedAt() != null && !settleStopRequest(s, t, lease)) { giveBack(t, lease); return; }
        if (!reconcile(s, t, lease)) { giveBack(t, lease); return; }
        t.setExitReason(reason);

        // The sell is a limit order priced off Angel One's own price; without one, nothing is sent.
        double ref = livePrice(s, t);
        if (ref <= 0) { reopen(s, t, "No price from Angel One to set the sell's limit; trying again on the next run.", lease); return; }
        if (t.getGttRuleId() != null && !cancelProtection(s, t, lease)) return;

        int qty = t.getQuantity();   // the bot's own shares, confirmed by reconcile() above
        t.setSellRequestedQuantity(qty);
        t.setSellRequestedAt(clock.instant());
        t.setSellOrderId(null);
        t.setSellOrderTag(tag("S" + t.getSellsSent(), t));
        t.setSellsSent(t.getSellsSent() + 1);
        t.setNote("Sell sent to Angel One; waiting for it to fill.");
        save(t, lease);
        lease.require();
        try {
            t.setSellOrderId(angel.placeDeliveryLimitOrder(s, scrip(t), "SELL", qty, sellLimit(ref), t.getSellOrderTag()));
        } catch (AngelOneException e) {
            if (e.isOutcomeUnknown()) {
                t.setNote("No clear answer from Angel One about the sell (" + e.getMessage() + "). The bot checks its order book before doing anything else.");
                save(t, lease);
                return;
            }
            reopen(s, t, "Angel One refused the sell: " + e.getMessage(), lease);
            if (e.isSessionExpired()) throw e;
            return;
        }
        save(t, lease);
        resolveExit(s, t, lease);
    }

    /** An exit that stopped before touching anything at Angel One: OPEN again, with the note already set. */
    private void giveBack(StockBotTrade t, Lease lease) {
        if (!StockBotTrade.CLOSING.equals(t.getStatus())) return;   // closed meanwhile
        t.setStatus(StockBotTrade.OPEN);
        save(t, lease);
    }

    /** Works out what happened to a CLOSING trade's sell. */
    void resolveExit(Session s, StockBotTrade t, Lease lease) {
        if (t.getSellRequestedAt() == null) {
            if (t.getStatusChangedAt() != null
                    && clock.instant().getEpochSecond() - t.getStatusChangedAt().getEpochSecond() < STALE_CLAIM_SEC) {
                return;   // claimed moments ago: the runner that claimed it is sending the sell
            }
            // Claimed for an exit, but the app stopped before a sell was sent.
            reopen(s, t, "The exit did not get as far as a sell order; trying again.", lease);
            return;
        }
        List<OrderInfo> book = angel.orders(s);
        OrderInfo o;
        if (t.getSellOrderId() != null) {
            o = byId(book, t.getSellOrderId());
            if (o == null) {
                if (withinGrace(t.getSellRequestedAt())) { waiting(t, "Waiting for the sell to show in Angel One's order book.", lease); return; }
                review(t, "Angel One's order book does not show sell order " + t.getSellOrderId() + ". Check it in the Angel One app.", lease);
                return;
            }
        } else {
            List<OrderInfo> found = tagged(book, t.getSellOrderTag());
            if (found.size() > 1) {
                review(t, "Angel One shows " + found.size() + " sells of " + t.getSymbol() + " with the bot's tag; there should be one. Check them in the Angel One app.", lease);
                return;
            }
            if (found.isEmpty()) {
                if (withinGrace(t.getSellRequestedAt())) { waiting(t, "Checking Angel One's order book for the sell.", lease); return; }
                if (hasLookalike(book, t, "SELL", t.getSellRequestedQuantity())) {
                    review(t, "Angel One shows a sell of " + t.getSellRequestedQuantity() + " " + t.getSymbol()
                        + " without the bot's tag. The bot cannot tell whether it is yours, so it left it alone. Check it in the Angel One app.", lease);
                    return;
                }
                int held = angel.heldQuantity(s, t.getTradingSymbol());
                if (held >= t.getQuantity() && t.getLastHeld() != null && held >= t.getLastHeld()) {
                    reopen(s, t, "Angel One has no record of the sell and the shares are still held; nothing was sold.", lease);
                } else {
                    review(t, "Fewer " + t.getSymbol() + " shares are held but Angel One shows no sell with the bot's tag. Check before the bot continues.", lease);
                }
                return;
            }
            o = found.get(0);
            t.setSellOrderId(o.orderId());
        }

        if (!o.isFinal()) {
            if (cancelIfStale(s, o, t.getSellRequestedAt(), lease)) {
                waiting(t, "The sell did not fill within " + ORDER_TIMEOUT_SEC / 60 + " minutes; asked Angel One to cancel the rest.", lease);
                return;
            }
            waiting(t, "Waiting for Angel One to fill the sell (" + o.status() + ").", lease);
            return;
        }
        if (t.getFills() == null || t.getFills().isEmpty()) seedFills(t);
        if (o.orderId().equals(t.getStopOrderId())) {
            // The bot was waiting for its fired stop-loss order to be cancelled, not for a sell of its own.
            bookStop(t, o);
            if (t.getQuantity() == 0) save(t, lease);
            else reopen(s, t, t.getNote(), lease);
            return;
        }
        int filled = Math.min(o.filled(), t.getQuantity());
        if (filled > 0) {
            boolean priced = o.averagePrice() > 0;
            bookSell(t, o.orderId(), Fill.SELL, filled, priced ? o.averagePrice() : t.getStopLoss(), !priced);
        }
        if (t.getQuantity() == 0) {
            closeTrade(t);
            save(t, lease);
            return;
        }
        t.setLastHeld(null);   // the account just changed by the bot's own sell; the next check sets it again
        reopen(s, t, filled > 0
            ? "Angel One sold " + filled + " of " + t.getSellRequestedQuantity() + " shares (" + o.status() + "); "
                + t.getQuantity() + " are still held and protected again."
            : "Angel One " + o.status() + " the sell" + (o.reason().isBlank() ? "." : ": " + o.reason()), lease);
    }

    /**
     * Cancels the GTT before the bot sells, so the same shares cannot be sold twice. When Angel One
     * says the rule has already fired and its own limit sell is sitting unfilled (the price gapped
     * below the limit), that order is cancelled instead so the bot can sell at today's price. No
     * other order is ever touched. Returns true when the bot may sell what is left; false when the
     * trade was closed, put back to OPEN, or is waiting for the cancel to finish.
     */
    private boolean cancelProtection(Session s, StockBotTrade t, Lease lease) {
        String why = "it has fired";
        if (t.getStopOrderId() == null) {   // a rule known to have fired is past cancelling: only its order matters
            lease.require();
            try {
                angel.cancelGtt(s, t.getGttRuleId(), t.getSymbolToken());
                retireRule(t);
                return true;
            } catch (AngelOneException e) {
                if (e.isSessionExpired()) { reopen(s, t, "Angel One session expired during the exit.", lease); throw e; }
                why = e.getMessage();
            }
        }
        try {
            GttRule rule = t.getStopOrderId() != null ? null : angel.gttRule(s, t.getGttRuleId());
            if (rule != null && rule.isCancelled()) { retireRule(t); return true; }
            List<OrderInfo> found = stopOrder(angel.orders(s), t, rule);
            if (found.size() == 1) {
                OrderInfo o = found.get(0);
                t.setStopOrderId(o.orderId());
                if (!o.isFinal()) {
                    lease.require();
                    angel.cancelOrder(s, o.variety(), o.orderId());
                    // Some of it may have filled before the cancel: only its final state says how much is left to sell.
                    OrderInfo after = byId(angel.orders(s), o.orderId());
                    if (after == null || !after.isFinal()) {
                        t.setSellOrderId(o.orderId());
                        t.setSellRequestedAt(clock.instant());
                        t.setSellRequestedQuantity(t.getQuantity());
                        waiting(t, "The stop-loss had fired but its sell was not filling; waiting for Angel One to cancel it before selling at today's price.", lease);
                        return false;
                    }
                    o = after;
                }
                String reason = t.getExitReason();
                bookStop(t, o);
                save(t, lease);
                if (t.getQuantity() == 0) return false;
                t.setExitReason(reason);
                return true;
            }
        } catch (AngelOneException e) {
            if (e.isSessionExpired()) { reopen(s, t, "Angel One session expired during the exit.", lease); throw e; }
            why = e.getMessage();
        }
        reopen(s, t, "The stop-loss at Angel One could not be cancelled (" + why + "); not selling until it is, so the shares cannot be sold twice.", lease);
        return false;
    }

    // ── Helpers ─────────────────────────────────────────────

    /**
     * An order tag for this trade: "TV", the kind of order, and the end of the trade id (under the
     * 20 characters SmartAPI allows). A sell carries its number so a cancelled earlier
     * sell is never mistaken for the current one.
     */
    static String tag(String kind, StockBotTrade t) {
        String id = t.getId() == null ? "" : t.getId().replaceAll("[^A-Za-z0-9]", "");
        String tag = "TV" + kind + id.substring(Math.max(0, id.length() - (19 - 2 - kind.length())));
        return tag.length() > 19 ? tag.substring(0, 19) : tag;
    }

    /** The orders carrying the tag the bot sent with this order: the only proof used when an order's id was lost. */
    private static List<OrderInfo> tagged(List<OrderInfo> book, String tag) {
        return blank(tag) ? List.of() : book.stream().filter(o -> tag.equals(o.orderTag())).toList();
    }

    /**
     * Whether the book has an untagged order just like the lost one: the user's own, or the bot's
     * if Angel One dropped the tag. Used only to stop and ask, never to adopt or cancel it.
     */
    private boolean hasLookalike(List<OrderInfo> book, StockBotTrade t, String side, int qty) {
        return book.stream().anyMatch(o -> blank(o.orderTag()) && t.getTradingSymbol().equalsIgnoreCase(o.tradingSymbol())
            && side.equals(o.side()) && "DELIVERY".equals(o.productType()) && o.quantity() == qty && !knownOrder(t, o.orderId()));
    }

    /** Whether an order is already part of this trade's record or linked to another trade. */
    private boolean knownOrder(StockBotTrade t, String orderId) {
        return t.getFills().stream().anyMatch(f -> orderId.equals(f.orderId()))
            || trades.existsByBuyOrderIdOrSellOrderId(orderId, orderId) || trades.existsByStopOrderId(orderId);
    }

    private static boolean blank(String x) { return x == null || x.isBlank(); }

    /** Two prices that are the same to the paisa. */
    private static boolean same(double a, double b) { return Math.abs(a - b) < 0.005; }

    /** The date part of Angel One's "2020-11-16T14:19:51Z", or null. NSE hours fall on one date in both IST and UTC. */
    private static String day(String stamp) {
        return stamp != null && stamp.matches("\\d{4}-\\d{2}-\\d{2}.*") ? stamp.substring(0, 10) : null;
    }

    private static OrderInfo byId(List<OrderInfo> book, String id) {
        return book.stream().filter(o -> id.equals(o.orderId())).findFirst().orElse(null);
    }

    private boolean withinGrace(Instant since) {
        return since != null && clock.instant().getEpochSecond() - since.getEpochSecond() < LOST_ORDER_GRACE_SEC;
    }

    private void waiting(StockBotTrade t, String note, Lease lease) {
        t.setNote(note);
        save(t, lease);
    }

    private void review(StockBotTrade t, String note, Lease lease) {
        t.setNeedsReview(true);
        t.setNote("Needs your check: " + note);
        save(t, lease);
        log.warn("[StockBot] trade {} ({}) needs review: {}", t.getId(), t.getSymbol(), note);
        if (alerts != null) alerts.needsCheck(t, note);
    }

    /** Back to OPEN after an exit that sold nothing (or not everything), with the stop-loss restored. */
    private void reopen(Session s, StockBotTrade t, String note, Lease lease) {
        t.setStatus(StockBotTrade.OPEN);
        t.setSellOrderId(null);
        t.setSellRequestedAt(null);
        t.setSellRequestedQuantity(0);
        t.setExitAttempts(t.getExitAttempts() + 1);
        t.setNote(note);
        save(t, lease);
        // Restore the stop-loss first: a trade flagged for review must still be protected.
        try {
            protect(s, t, lease);
        } catch (AngelOneException e) {
            log.info("[StockBot] stop-loss for {} not restored yet: {}", t.getSymbol(), e.getMessage());
        }
        if (t.getExitAttempts() >= MAX_EXIT_ATTEMPTS && !t.isNeedsReview()) {
            review(t, note + " (" + t.getExitAttempts() + " exit attempts in a row did not complete.)", lease);
        }
    }

    private void fail(StockBotTrade t, String note) {
        t.setStatus(StockBotTrade.FAILED);
        t.setClosedAt(clock.instant());
        t.setNote(note);
    }

    /** Books {@code shares} sold at {@code price}: P&L and the average exit add up across partial sells. */
    static void sold(StockBotTrade t, int shares, double price, boolean estimated) {
        t.setSoldQuantity(t.getSoldQuantity() + shares);
        t.setSoldValue(t.getSoldValue() + shares * price);
        t.setQuantity(t.getQuantity() - shares);
        t.setExitPrice(round2(t.getSoldValue() / t.getSoldQuantity()));
        t.setPnl(round2(t.getSoldValue() - t.getSoldQuantity() * t.getEntryPrice()));
        if (estimated) t.setExitPriceEstimated(true);
    }

    private void closeTrade(StockBotTrade t) {
        t.setStatus(StockBotTrade.CLOSED);
        t.setClosedAt(clock.instant());
        t.setSellRequestedAt(null);
        t.setSellRequestedQuantity(0);
        t.setExitAttempts(0);
        if (t.getNote() != null && t.getNote().startsWith("Sell sent")) t.setNote(null);
    }

    private static String appendNote(String note, String more) {
        return note == null || note.isBlank() ? more : note + " " + more;
    }

    static Scrip scrip(StockBotTrade t) { return new Scrip(t.getTradingSymbol(), t.getSymbolToken()); }

    static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
}
