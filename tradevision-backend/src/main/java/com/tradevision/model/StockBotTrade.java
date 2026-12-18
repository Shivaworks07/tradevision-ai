package com.tradevision.model;

import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/** A buy the stock bot made, paper or live, and how it ended. Long-only NSE delivery. */
@Data @NoArgsConstructor
@Document(collection = "stock_bot_trades")
@CompoundIndex(name = "user_status", def = "{'userId': 1, 'status': 1}")
public class StockBotTrade {
    public static final String OPEN = "OPEN";
    public static final String CLOSED = "CLOSED";
    public static final String FAILED = "FAILED";

    @Id private String id;
    private String userId;
    private boolean live;

    private String symbol;
    /** Angel One's names, live trades only. */
    private String tradingSymbol;
    private String symbolToken;

    private int quantity;
    private double entryPrice;
    /** False until Angel One reports the buy as filled (live). */
    private boolean entryConfirmed;
    private double stopLoss;
    private double target;
    private int confidence;
    private String signal;
    /** Why the bot looked at this stock: STARRED or NIFTY100 (found by the scan). */
    private String source;
    /** Shares of this stock already held before the bot bought: never sold by the bot. */
    private int heldBefore;

    private String status = OPEN;
    /** TARGET, STOP, SIGNAL, MANUAL or BROKER_STOP (the GTT at Angel One sold it). */
    private String exitReason;
    private double exitPrice;
    /** (exit - entry) x quantity, before brokerage and taxes. */
    private double pnl;

    private String buyOrderId;
    private String sellOrderId;
    private String gttRuleId;
    private String note;

    private Instant openedAt = Instant.now();
    private Instant closedAt;
}
