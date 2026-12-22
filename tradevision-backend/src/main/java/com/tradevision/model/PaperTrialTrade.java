package com.tradevision.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * A finished simulated trade. The id is made from the rule, coin and entry candle, so reading the
 * same candles twice writes the same trade again rather than a second one.
 */
@Document(collection = "paper_trial_trades")
@Data @NoArgsConstructor @AllArgsConstructor
public class PaperTrialTrade {
    @Id private String id;
    private String rule;
    private String symbol;
    /** When the candles it was entered and left on closed (ms). */
    private long time;
    private long exitTime;
    private double entry;
    private double exit;
    /** STOP, TARGET or TIME. */
    private String reason;
    /** Percent of the money put in, after costs. */
    private double resultPct;
    private double confidence;
}
