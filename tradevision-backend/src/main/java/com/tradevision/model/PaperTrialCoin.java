package com.tradevision.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.ArrayList;
import java.util.List;

/**
 * Where the paper trial has got to on one coin. The open trades live in the same document as the
 * last candle read, so the two can never disagree after a crash. Times are candle open times (ms).
 */
@Document(collection = "paper_trial_coins")
@Data @NoArgsConstructor
public class PaperTrialCoin {
    @Id private String symbol;
    private long startedAt;
    private double startPrice;
    private long lastCandle;
    private double lastPrice;
    private List<Open> open = new ArrayList<>();

    /** A simulated trade still running. {@code target} is 0 when the rule has none. */
    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Open {
        private String rule;
        private long time;
        private double entry;
        private double stop;
        private double target;
        /** Highest close since entry; the trailing stop follows it. */
        private double highest;
        private int bars;
        private double confidence;
    }
}
