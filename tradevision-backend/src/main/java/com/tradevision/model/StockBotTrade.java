package com.tradevision.model;

import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A buy the stock bot made, paper or live, and how it ended. Long-only NSE delivery.
 *
 * <p>Live lifecycle, where every step is confirmed by Angel One before the next:
 * <pre>
 *   PENDING  saved before the buy is sent; stays PENDING until Angel One reports the order final
 *     │        (or, when the reply was lost, until the order book shows what happened)
 *     ├─ FAILED   Angel One refused it, or confirms nothing was bought
 *     └─ OPEN     shares bought: quantity is what actually filled, the GTT stop-loss covers that
 *          │
 *          └─ CLOSING  claimed atomically by one exit (see StockBotTradeRepository#transition);
 *               │        the sell is sent and stays CLOSING until Angel One reports it final
 *               ├─ OPEN    sell refused or nothing sold: the stop-loss is placed again
 *               └─ CLOSED  every bot share sold; pnl is from the real fill prices
 * </pre>
 * Paper trades go OPEN → CLOSED at quoted prices.
 */
@Data @NoArgsConstructor
@Document(collection = "stock_bot_trades")
@CompoundIndex(name = "user_status", def = "{'userId': 1, 'status': 1}")
public class StockBotTrade {
    public static final String PENDING = "PENDING";
    public static final String OPEN = "OPEN";
    public static final String CLOSING = "CLOSING";
    public static final String CLOSED = "CLOSED";
    public static final String FAILED = "FAILED";
    /** Held for days on daily candles (also every trade saved before styles existed). */
    public static final String SWING = "SWING";
    /** Bought on 5- or 15-minute candles and always sold the same day from 3:15 PM. */
    public static final String INTRADAY = "INTRADAY";
    /** One of the trained model's 20 best stocks, held until it leaves the best 40 at a pick about every month. Paper only. */
    public static final String MONTHLY = "MONTHLY";
    public static final String SOURCE_MODEL = "MODEL";
    /** Trades that hold, or may hold, shares: they count toward the open-trade limit. */
    public static final List<String> ACTIVE = List.of(PENDING, OPEN, CLOSING);

    @Id private String id;
    private String userId;
    private boolean live;

    /** SWING, INTRADAY or MONTHLY; null on trades saved before intraday existed, which are swing trades. */
    private String style;
    /** The candle size the call was made on: 1d for swing, 5m or 15m for intraday. */
    private String interval;

    public boolean isIntraday() { return INTRADAY.equals(style); }
    public boolean isMonthly() { return MONTHLY.equals(style); }
    /** Held for days until its stop-loss, target or a sell call. */
    public boolean isSwing() { return !isIntraday() && !isMonthly(); }
    /** Monthly trades only: the stock's ISIN, which stays the same when its symbol changes. */
    private String isin;
    /** Monthly trades only: the last picks let it go, and it is sold at the next chance. */
    private boolean leaving;
    /** Monthly trades only: the day (IST) the bot last checked for a share split. */
    private String splitCheckedOn;

    private String symbol;
    /** Angel One's names, live trades only. */
    private String tradingSymbol;
    private String symbolToken;

    /** Shares asked for in the buy order. */
    private int requestedQuantity;
    /** Shares the bot holds in this trade: what filled, less what it has sold. The stop-loss covers this. */
    private int quantity;
    private double entryPrice;
    /** False until Angel One reports the buy as filled (live). */
    private boolean entryConfirmed;
    private double stopLoss;
    /** The day's low when a paper swing trade was bought (0 on others): a later, lower low came after the buy. */
    private double dayLowAtBuy;
    private double target;
    private int confidence;
    private String signal;
    /** How an intraday trade was chosen: BREAKOUT, or SIGNAL (null on trades saved before breakouts existed). */
    private String setup;

    public boolean isBreakout() { return com.tradevision.model.StockBotAccount.ENTRY_BREAKOUT.equals(setup); }
    /** Why the bot looked at this stock: STARRED, NIFTY100 (found by the scan) or MODEL (monthly). */
    private String source;
    /** Shares of this stock held just before the bot bought: only used to tell whether a lost buy added any. */
    private int heldBefore;

    private String status = OPEN;
    /** When the status last changed through an atomic claim (see StockBotTradeRepository#transition). */
    private Instant statusChangedAt;
    /** TARGET, STOP, SIGNAL, MANUAL, SQUARE_OFF (intraday, sold before the close), REPICK (monthly, no longer among the best) or BROKER_STOP (the GTT at Angel One sold it). */
    private String exitReason;
    /** Average price of every share sold so far. */
    private double exitPrice;
    /** True when the exit price is the stop-loss price because Angel One's own fill price could not be found. */
    private boolean exitPriceEstimated;
    /** (exit - entry) x shares sold, from fill prices, before brokerage and taxes. */
    private double pnl;
    /** Shares sold so far and their total value, so partial sells add up correctly. */
    private int soldQuantity;
    private double soldValue;

    private String buyOrderId;
    /** The ordertag sent with the buy, saved before it is sent: finds the order if its reply is lost. */
    private String buyOrderTag;
    private Instant buyRequestedAt;
    private String sellOrderId;
    /** The ordertag sent with the latest sell attempt. */
    private String sellOrderTag;
    /** Sells sent so far; only goes up, so no two sells of a trade ever share a tag. */
    private int sellsSent;
    /** Shares asked for in the outstanding sell order. */
    private int sellRequestedQuantity;
    private Instant sellRequestedAt;
    private String gttRuleId;
    /**
     * Set just before a stop-loss is asked for, cleared once Angel One clearly said yes or no.
     * While it is set, a stop-loss may exist that the bot has no id for: Angel One's GTT list is
     * checked before another is placed or the shares are sold.
     */
    private Instant gttRequestedAt;
    /** The latest stop-loss rule exactly as it was asked for: how the bot recognises the rule and its order. */
    private int gttQuantity;
    private double gttTrigger;
    private double gttLimit;
    /** Earlier rules of this trade (cancelled or used up), so an old one is never taken for the current one. */
    private List<String> pastGttRuleIds = new ArrayList<>();
    /** When Angel One last reported the current rule as still waiting for its trigger. */
    private Instant gttSeenWaitingAt;
    /** The order the stop-loss rule sent when it fired. */
    private String stopOrderId;
    /** Every buy and sell of the bot's own shares in this trade. {@code quantity} is always bought less sold here. */
    private List<Fill> fills = new ArrayList<>();
    /** Shares of this stock in the whole account when the bot last checked and everything added up. */
    private Integer lastHeld;
    /** Since when Angel One's numbers have not matched the bot's record; null while they do. */
    private Instant mismatchSince;
    /** The day (IST) the user was last alerted that this flagged trade is below its stop-loss. */
    private String stopAlertOn;
    /** The run-lock generation that last saved this trade: a run that lost its lock can never save over a newer one. */
    private long fence;
    /** Goes up with every live save and every claim, so a save based on an out-of-date read is refused. */
    private long rev;
    /** Failed attempts to exit in a row; after a few the trade is flagged for review. */
    private int exitAttempts;
    /** Set when Angel One's state could not be worked out safely: a person must look before the bot acts on it again. */
    private boolean needsReview;
    private String note;

    private Instant openedAt = Instant.now();
    private Instant closedAt;

    /** One buy or sell of the bot's own shares. {@code kind}: BUY, SELL (the bot's order), STOP (its stop-loss) or HAND (sold by the user). */
    public record Fill(String orderId, String kind, int shares, double price, boolean estimated, Instant at) {
        public static final String BUY = "BUY";
        public static final String SELL = "SELL";
        public static final String STOP = "STOP";
        public static final String HAND = "HAND";
    }

    /** The bot's own shares by its record of fills: bought less sold. */
    public int ownedByFills() {
        return fills == null ? 0 : fills.stream().mapToInt(f -> Fill.BUY.equals(f.kind()) ? f.shares() : -f.shares()).sum();
    }
}
