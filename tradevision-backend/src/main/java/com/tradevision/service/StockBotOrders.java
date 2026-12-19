package com.tradevision.service;

import com.tradevision.model.StockBotTrade;
import com.tradevision.repository.StockBotTradeRepository;
import com.tradevision.service.angelone.AngelOneClient;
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
import java.util.List;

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
 *   <li>When the state cannot be worked out safely (two candidate orders, shares that appeared
 *       with no order) the trade is flagged {@code needsReview} and the bot leaves it alone.</li>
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

    private final AngelOneClient angel;
    private final StockBotTradeRepository trades;
    private Clock clock = Clock.systemUTC();

    public StockBotOrders(AngelOneClient angel, StockBotTradeRepository trades) {
        this.angel = angel;
        this.trades = trades;
    }

    void setClock(Clock clock) { this.clock = clock; }

    // ── Buy ─────────────────────────────────────────────────

    /**
     * Sends a live delivery buy sized to {@code maxPerTradeInr} at Angel One's price. The trade is saved as PENDING
     * before anything is sent, so a crash or a lost reply can never leave an order without a
     * record. If that first save fails, no order is sent.
     * Returns why the buy was skipped before anything was saved or sent (Angel One's price
     * missing, too far from the quote, or outside the stop-loss and target), or null once the
     * trade is PENDING or settled.
     */
    String submitBuy(Session s, StockBotTrade t, double maxPerTradeInr) {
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
        trades.save(t);

        try {
            t.setBuyOrderId(angel.placeDeliveryLimitOrder(s, scrip, "BUY", t.getRequestedQuantity(), buyLimit(ltp), t.getBuyOrderTag()));
        } catch (AngelOneException e) {
            if (e.isOutcomeUnknown()) {
                t.setNote("No clear answer from Angel One about the buy (" + e.getMessage()
                    + "). It may have gone through: the bot checks Angel One's order book before doing anything else with "
                    + t.getSymbol() + ".");
                trades.save(t);
                return null;
            }
            fail(t, "Angel One refused the buy: " + e.getMessage());
            trades.save(t);
            if (e.isSessionExpired()) throw e;
            return null;
        }
        // If this save fails the order book still finds the order on the next run (by symbol, side and quantity).
        trades.save(t);
        resolveBuy(s, t);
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
    private boolean cancelIfStale(Session s, OrderInfo o, Instant sentAt) {
        if (sentAt == null || clock.instant().getEpochSecond() - sentAt.getEpochSecond() < ORDER_TIMEOUT_SEC) return false;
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
    void resolveBuy(Session s, StockBotTrade t) {
        List<OrderInfo> book = angel.orders(s);
        OrderInfo o;
        if (t.getBuyOrderId() != null) {
            o = byId(book, t.getBuyOrderId());
            if (o == null) {
                if (withinGrace(t.getBuyRequestedAt())) { waiting(t, "Waiting for the buy to show in Angel One's order book."); return; }
                review(t, "Angel One's order book does not show buy order " + t.getBuyOrderId() + ". Check it in the Angel One app.");
                return;
            }
        } else {
            List<OrderInfo> found = unclaimed(book, t, "BUY", t.getRequestedQuantity());
            if (found.size() > 1) {
                review(t, "Angel One shows " + found.size() + " matching buys of " + t.getSymbol()
                    + "; the bot cannot tell which is its own. Check them in the Angel One app.");
                return;
            }
            if (found.isEmpty()) {
                if (withinGrace(t.getBuyRequestedAt())) { waiting(t, "Checking Angel One's order book for the buy."); return; }
                int held = angel.heldQuantity(s, t.getTradingSymbol());
                if (held > t.getHeldBefore()) {
                    review(t, "Angel One shows more " + t.getSymbol() + " shares than before but no matching buy order. Check before the bot continues.");
                    return;
                }
                fail(t, "Angel One has no record of the buy and no shares were added, so nothing was bought.");
                trades.save(t);
                return;
            }
            o = found.get(0);
            t.setBuyOrderId(o.orderId());
        }

        if (!o.isFinal()) {
            if (cancelIfStale(s, o, t.getBuyRequestedAt())) {
                waiting(t, "The buy did not fill within " + ORDER_TIMEOUT_SEC / 60 + " minutes; asked Angel One to cancel the rest.");
                return;
            }
            waiting(t, "Waiting for Angel One to fill the buy (" + o.status() + ").");
            return;
        }
        int filled = Math.min(o.filled(), t.getRequestedQuantity());
        if (filled <= 0) {
            fail(t, "Angel One " + o.status() + " the buy" + (o.reason().isBlank() ? "." : ": " + o.reason()));
            trades.save(t);
            return;
        }
        t.setQuantity(filled);
        if (o.averagePrice() > 0) t.setEntryPrice(round2(o.averagePrice()));
        t.setEntryConfirmed(true);
        t.setStatus(StockBotTrade.OPEN);
        t.setNote(filled < t.getRequestedQuantity()
            ? "Partly filled: " + filled + " of " + t.getRequestedQuantity() + " shares. The stop-loss covers the " + filled + "."
            : null);
        trades.save(t);
        protect(s, t);
    }

    // ── Stop-loss ───────────────────────────────────────────

    /**
     * Places the GTT stop-loss for the shares the bot holds, if there isn't one. A refusal is
     * retried on later runs; an unclear answer is not (a second GTT could sell the same shares
     * twice), so the trade is flagged instead.
     */
    void protect(Session s, StockBotTrade t) {
        if (t.getGttRuleId() != null || t.getQuantity() <= 0 || t.isNeedsReview()) return;
        BigDecimal trigger = BigDecimal.valueOf(t.getStopLoss()).setScale(2, RoundingMode.HALF_UP);
        // The GTT places a limit sell 1% under the trigger so a fast fall still fills. A gap below
        // that is handled by exit(): it cancels the stuck order and sells with a fresh limit under Angel One's price.
        BigDecimal limit = trigger.multiply(BigDecimal.valueOf(0.99)).setScale(1, RoundingMode.DOWN);
        try {
            t.setGttRuleId(angel.createStopLossGtt(s, scrip(t), t.getQuantity(), trigger, limit));
        } catch (AngelOneException e) {
            if (e.isSessionExpired()) throw e;
            if (e.isOutcomeUnknown()) {
                review(t, "No clear answer from Angel One about the stop-loss. Check the GTT list in the Angel One app: there should be one SELL rule for "
                    + t.getQuantity() + " " + t.getSymbol() + ".");
                return;
            }
            t.setNote(appendNote(t.getNote(), "The stop-loss could not be placed at Angel One (" + e.getMessage()
                + "). The bot tries again on its next run and watches the stop itself while NSE is open."));
        }
        trades.save(t);
    }

    // ── Exit ────────────────────────────────────────────────

    /**
     * Sells the bot's shares of a trade the caller has already claimed (status CLOSING). The trade
     * is CLOSED only once Angel One confirms the sell; anything else returns it to OPEN.
     */
    void exit(Session s, StockBotTrade t, String reason) {
        t.setStatus(StockBotTrade.CLOSING);
        t.setExitReason(reason);
        int held = botHeld(s, t);
        if (held == 0) {
            brokerSold(s, t, t.getQuantity());
            return;
        }
        if (held < t.getQuantity()) brokerSold(s, t, t.getQuantity() - held);

        // The sell is a limit order priced off Angel One's own price; without one, nothing is sent.
        double ref = livePrice(s, t);
        if (ref <= 0) { reopen(s, t, "No price from Angel One to set the sell's limit; trying again on the next run."); return; }
        if (t.getGttRuleId() != null && !cancelProtection(s, t)) return;

        t.setSellRequestedQuantity(held);
        t.setSellRequestedAt(clock.instant());
        t.setSellOrderId(null);
        t.setSellOrderTag(tag("S" + (t.getExitAttempts() % 10), t));
        t.setNote("Sell sent to Angel One; waiting for it to fill.");
        trades.save(t);
        try {
            t.setSellOrderId(angel.placeDeliveryLimitOrder(s, scrip(t), "SELL", held, sellLimit(ref), t.getSellOrderTag()));
        } catch (AngelOneException e) {
            if (e.isOutcomeUnknown()) {
                t.setNote("No clear answer from Angel One about the sell (" + e.getMessage() + "). The bot checks its order book before doing anything else.");
                trades.save(t);
                return;
            }
            reopen(s, t, "Angel One refused the sell: " + e.getMessage());
            if (e.isSessionExpired()) throw e;
            return;
        }
        trades.save(t);
        resolveExit(s, t);
    }

    /** Works out what happened to a CLOSING trade's sell. */
    void resolveExit(Session s, StockBotTrade t) {
        if (t.getSellRequestedAt() == null) {
            if (t.getStatusChangedAt() != null
                    && clock.instant().getEpochSecond() - t.getStatusChangedAt().getEpochSecond() < STALE_CLAIM_SEC) {
                return;   // claimed moments ago: the runner that claimed it is sending the sell
            }
            // Claimed for an exit, but the app stopped before a sell was sent.
            reopen(s, t, "The exit did not get as far as a sell order; trying again.");
            return;
        }
        List<OrderInfo> book = angel.orders(s);
        OrderInfo o;
        if (t.getSellOrderId() != null) {
            o = byId(book, t.getSellOrderId());
            if (o == null) {
                if (withinGrace(t.getSellRequestedAt())) { waiting(t, "Waiting for the sell to show in Angel One's order book."); return; }
                review(t, "Angel One's order book does not show sell order " + t.getSellOrderId() + ". Check it in the Angel One app.");
                return;
            }
        } else {
            List<OrderInfo> found = unclaimed(book, t, "SELL", t.getSellRequestedQuantity());
            if (found.size() > 1) {
                review(t, "Angel One shows " + found.size() + " matching sells of " + t.getSymbol() + "; check them in the Angel One app.");
                return;
            }
            if (found.isEmpty()) {
                if (withinGrace(t.getSellRequestedAt())) { waiting(t, "Checking Angel One's order book for the sell."); return; }
                if (botHeld(s, t) >= t.getSellRequestedQuantity()) {
                    reopen(s, t, "Angel One has no record of the sell and the shares are still held; nothing was sold.");
                } else {
                    review(t, "Fewer " + t.getSymbol() + " shares are held but Angel One shows no matching sell. Check before the bot continues.");
                }
                return;
            }
            o = found.get(0);
            t.setSellOrderId(o.orderId());
        }

        if (!o.isFinal()) {
            if (cancelIfStale(s, o, t.getSellRequestedAt())) {
                waiting(t, "The sell did not fill within " + ORDER_TIMEOUT_SEC / 60 + " minutes; asked Angel One to cancel the rest.");
                return;
            }
            waiting(t, "Waiting for Angel One to fill the sell (" + o.status() + ").");
            return;
        }
        int filled = Math.min(o.filled(), t.getQuantity());
        if (filled > 0) {
            boolean priced = o.averagePrice() > 0;
            sold(t, filled, priced ? o.averagePrice() : t.getStopLoss(), !priced);
        }
        if (t.getQuantity() == 0) {
            closeTrade(t);
            trades.save(t);
            return;
        }
        reopen(s, t, filled > 0
            ? "Angel One sold " + filled + " of " + t.getSellRequestedQuantity() + " shares (" + o.status() + "); "
                + t.getQuantity() + " are still held and protected again."
            : "Angel One " + o.status() + " the sell" + (o.reason().isBlank() ? "." : ": " + o.reason()));
    }

    /**
     * Cancels the GTT before the bot sells, so the same shares cannot be sold twice. When the GTT
     * has already fired and its limit sell is sitting unfilled (the price gapped below the
     * limit), that order is cancelled instead so the bot can sell at today's price. Returns false, with
     * the trade back to OPEN, when neither worked.
     */
    private boolean cancelProtection(Session s, StockBotTrade t) {
        try {
            angel.cancelGtt(s, t.getGttRuleId(), t.getSymbolToken());
            t.setGttRuleId(null);
            return true;
        } catch (AngelOneException e) {
            if (e.isSessionExpired()) { reopen(s, t, "Angel One session expired during the exit."); throw e; }
            List<OrderInfo> stuck = angel.orders(s).stream()
                .filter(o -> !o.isFinal() && "SELL".equals(o.side()) && "DELIVERY".equals(o.productType())
                    && t.getTradingSymbol().equalsIgnoreCase(o.tradingSymbol()) && o.unfilledShares() <= t.getQuantity()
                    && !o.orderId().equals(t.getSellOrderId()))
                .toList();
            if (stuck.size() == 1) {
                try {
                    angel.cancelOrder(s, stuck.get(0).variety(), stuck.get(0).orderId());
                    t.setGttRuleId(null);
                    t.setNote("The stop-loss had fired but its limit sell was not filling; it was cancelled to sell at today's price.");
                    return true;
                } catch (AngelOneException e2) {
                    if (e2.isSessionExpired()) { reopen(s, t, "Angel One session expired during the exit."); throw e2; }
                    reopen(s, t, "The stop-loss order could not be cancelled (" + e2.getMessage() + "); not selling until it is.");
                    return false;
                }
            }
            reopen(s, t, "The stop-loss at Angel One could not be cancelled (" + e.getMessage() + "); not selling until it is, so the shares cannot be sold twice.");
            return false;
        }
    }

    /**
     * Some or all of the bot's shares were sold at Angel One without a bot sell order: the GTT
     * fired, or the user sold them. The price is Angel One's own when today's completed sells of
     * this stock add up to exactly those shares; otherwise it is the stop-loss price, marked as
     * an estimate.
     */
    void brokerSold(Session s, StockBotTrade t, int shares) {
        double price = t.getStopLoss();
        boolean estimated = true;
        try {
            List<OrderInfo> sells = angel.orders(s).stream()
                .filter(o -> "complete".equals(o.status()) && "SELL".equals(o.side()) && "DELIVERY".equals(o.productType())
                    && t.getTradingSymbol().equalsIgnoreCase(o.tradingSymbol()) && !o.orderId().equals(t.getSellOrderId())
                    && o.averagePrice() > 0)
                .toList();
            int total = sells.stream().mapToInt(OrderInfo::filled).sum();
            if (total == shares && total > 0) {
                price = sells.stream().mapToDouble(o -> o.filled() * o.averagePrice()).sum() / total;
                estimated = false;
            }
        } catch (AngelOneException e) {
            if (e.isSessionExpired()) throw e;
            log.info("[StockBot] no order book for the {} exit price: {}", t.getSymbol(), e.getMessage());
        }
        sold(t, shares, price, estimated);
        if (t.getQuantity() == 0) {
            t.setExitReason("BROKER_STOP");
            t.setGttRuleId(null);
            closeTrade(t);
            t.setNote("Sold at Angel One (GTT stop-loss or by hand)" + (estimated ? "; exit price taken as the stop, Angel One's fill was not found." : "."));
        } else {
            t.setNote(shares + " shares were sold at Angel One outside the bot; " + t.getQuantity() + " are still held.");
        }
        trades.save(t);
    }

    // ── Helpers ─────────────────────────────────────────────

    /** The bot's own shares still held: never more than it holds in this trade, never the user's earlier shares. */
    int botHeld(Session s, StockBotTrade t) {
        int held = angel.heldQuantity(s, t.getTradingSymbol());
        return Math.max(0, Math.min(t.getQuantity(), held - t.getHeldBefore()));
    }

    /**
     * Orders matching this trade (stock, side, delivery, market, quantity) that no other trade
     * already owns. Used only when the order id was lost. Because the bot never has two active
     * trades in one stock, the remaining risk is a matching order the user placed by hand; more
     * than one match is never guessed at.
     */
    /**
     * An order tag for this trade: "TV", the kind of order, and the end of the trade id (under the
     * 20 characters SmartAPI allows). A sell carries its attempt number so a cancelled earlier
     * sell is never mistaken for the current one.
     */
    static String tag(String kind, StockBotTrade t) {
        String id = t.getId() == null ? "" : t.getId().replaceAll("[^A-Za-z0-9]", "");
        String tag = "TV" + kind + id.substring(Math.max(0, id.length() - (19 - 2 - kind.length())));
        return tag.length() > 19 ? tag.substring(0, 19) : tag;
    }

    /**
     * The bot's own order in the book when its id was never saved: the order carrying this
     * trade's tag, or else (for orders sent before tags, or if Angel One dropped the tag) an
     * untagged order of the same symbol, side, product and quantity not linked to another trade.
     */
    private List<OrderInfo> unclaimed(List<OrderInfo> book, StockBotTrade t, String side, int qty) {
        String tag = "BUY".equals(side) ? t.getBuyOrderTag() : t.getSellOrderTag();
        if (tag != null) {
            List<OrderInfo> tagged = book.stream().filter(o -> tag.equals(o.orderTag())).toList();
            if (!tagged.isEmpty()) return tagged;
        }
        return book.stream()
            .filter(o -> o.orderTag() == null || o.orderTag().isBlank())
            .filter(o -> t.getTradingSymbol().equalsIgnoreCase(o.tradingSymbol()) && side.equals(o.side())
                && "DELIVERY".equals(o.productType()) && ("LIMIT".equals(o.orderType()) || "MARKET".equals(o.orderType()))
                && o.quantity() == qty
                && !o.orderId().isBlank() && !trades.existsByBuyOrderIdOrSellOrderId(o.orderId(), o.orderId()))
            .toList();
    }

    private static OrderInfo byId(List<OrderInfo> book, String id) {
        return book.stream().filter(o -> id.equals(o.orderId())).findFirst().orElse(null);
    }

    private boolean withinGrace(Instant since) {
        return since != null && clock.instant().getEpochSecond() - since.getEpochSecond() < LOST_ORDER_GRACE_SEC;
    }

    private void waiting(StockBotTrade t, String note) {
        t.setNote(note);
        trades.save(t);
    }

    private void review(StockBotTrade t, String note) {
        t.setNeedsReview(true);
        t.setNote("Needs your check: " + note);
        trades.save(t);
        log.warn("[StockBot] trade {} ({}) needs review: {}", t.getId(), t.getSymbol(), note);
    }

    /** Back to OPEN after an exit that sold nothing (or not everything), with the stop-loss restored. */
    private void reopen(Session s, StockBotTrade t, String note) {
        t.setStatus(StockBotTrade.OPEN);
        t.setSellOrderId(null);
        t.setSellRequestedAt(null);
        t.setSellRequestedQuantity(0);
        t.setExitAttempts(t.getExitAttempts() + 1);
        t.setNote(note);
        trades.save(t);
        // Restore the stop-loss first: a trade flagged for review must still be protected.
        try {
            protect(s, t);
        } catch (AngelOneException e) {
            log.info("[StockBot] stop-loss for {} not restored yet: {}", t.getSymbol(), e.getMessage());
        }
        if (t.getExitAttempts() >= MAX_EXIT_ATTEMPTS) {
            review(t, note + " (" + t.getExitAttempts() + " exit attempts in a row did not complete.)");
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
