package com.tradevision.model;

import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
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
    /** Trades that hold, or may hold, shares: they count toward the open-trade limit. */
    public static final List<String> ACTIVE = List.of(PENDING, OPEN, CLOSING);

    @Id private String id;
    private String userId;
    private boolean live;

    /** SWING or INTRADAY; null on trades saved before intraday existed, which are swing trades. */
    private String style;
    /** The candle size the call was made on: 1d for swing, 5m or 15m for intraday. */
    private String interval;

    public boolean isIntraday() { return INTRADAY.equals(style); }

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
    private double target;
    private int confidence;
    private String signal;
    /** How an intraday trade was chosen: BREAKOUT, or SIGNAL (null on trades saved before breakouts existed). */
    private String setup;

    public boolean isBreakout() { return com.tradevision.model.StockBotAccount.ENTRY_BREAKOUT.equals(setup); }
    /** Why the bot looked at this stock: STARRED or NIFTY100 (found by the scan). */
    private String source;
    /** Shares of this stock already held before the bot bought: never sold by the bot. */
    private int heldBefore;

    private String status = OPEN;
    /** When the status last changed through an atomic claim (see StockBotTradeRepository#transition). */
    private Instant statusChangedAt;
    /** TARGET, STOP, SIGNAL, MANUAL, SQUARE_OFF (intraday, sold before the close) or BROKER_STOP (the GTT at Angel One sold it). */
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
    /** Shares asked for in the outstanding sell order. */
    private int sellRequestedQuantity;
    private Instant sellRequestedAt;
    private String gttRuleId;
    /** Failed attempts to exit in a row; after a few the trade is flagged for review. */
    private int exitAttempts;
    /** Set when Angel One's state could not be worked out safely: a person must look before the bot acts on it again. */
    private boolean needsReview;
    private String note;

    private Instant openedAt = Instant.now();
    private Instant closedAt;
}
