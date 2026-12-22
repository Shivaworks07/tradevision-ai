package com.tradevision.model;

import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;

/**
 * "Tell me when RELIANCE goes above ₹1,500": a price level a user set on a stock or coin. The
 * server checks it whether or not the app is open, and it fires once; the user can set it again.
 */
@Data
@NoArgsConstructor
@Document(collection = "price_alerts")
@CompoundIndex(name = "user_created", def = "{'userId': 1, 'createdAt': -1}")
public class PriceAlert {
    public static final String STOCK = "STOCK", CRYPTO = "CRYPTO";
    public static final String ABOVE = "ABOVE", BELOW = "BELOW";

    @Id private String id;
    private String userId;
    /** STOCK (NSE, rupees) or CRYPTO (Binance USDT pair, US dollars). */
    private String market;
    /** NSE symbol ("RELIANCE", "^NSEI", "SMALLCO.BO") or Binance pair ("BTCUSDT"). */
    private String symbol;
    /** What the user sees, e.g. "Reliance Industries" or "BTC". */
    private String name;
    /** ABOVE: fires when the price reaches the level or more. BELOW: the level or less. */
    private String condition;
    private double price;
    private String note;
    /** The price when the alert was set, for showing how far away the level is. */
    private Double priceAtCreate;
    @Indexed private boolean active;
    private Instant createdAt;
    private Instant triggeredAt;
    private Double triggeredPrice;
}
