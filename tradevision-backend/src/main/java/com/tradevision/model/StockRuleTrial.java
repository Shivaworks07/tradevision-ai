package com.tradevision.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.ArrayList;
import java.util.List;

/**
 * The whole paper trial of the two monthly stock rules, in one document so that prices, holdings
 * and results are always saved together. Dates are ISO days.
 */
@Document(collection = "stock_rule_trial")
@Data @NoArgsConstructor
public class StockRuleTrial {
    public static final String ID = "v1";

    @Id private String id = ID;
    /** The close the first picks were made on, and the last day played. */
    private String startedOn;
    private String lastDay;
    private int daysSincePick;
    private List<Portfolio> portfolios = new ArrayList<>();
    /** The most traded stocks held equally and re-picked with the rules, at no cost: what "the average stock" did. */
    private double averageValue;
    private List<Holding> average = new ArrayList<>();
    private List<Pick> averageNext = new ArrayList<>();
    /** One NIFTY 50 fund, bought with the rules' first stocks. */
    private Holding fund;
    private List<Point> history = new ArrayList<>();

    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Pick {
        private String symbol;
        private String isin;
        /** The close it was picked at; 0 for picks saved before this was kept. */
        private double close;
    }

    @Data @NoArgsConstructor
    public static class Portfolio {
        private String rule;
        private double cash;
        private double charges;
        private List<Holding> holdings = new ArrayList<>();
        private List<Pick> toBuy = new ArrayList<>();
        private List<Closed> closed = new ArrayList<>();
    }

    @Data @NoArgsConstructor
    public static class Holding {
        private String symbol;
        private String isin;
        private String boughtOn;
        /** Shares and prices move together when a split or bonus is issued. */
        private double shares;
        private double entry;
        private double lastPrice;
        /** Rupees paid, charges included. */
        private double paid;
        /** To be sold at the next open. */
        private boolean leaving;
    }

    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Closed {
        private String symbol;
        private String boughtOn;
        private String soldOn;
        private double entry;
        private double exit;
        /** Rupees and percent after charges. */
        private double profit;
        private double resultPct;
    }

    /** What each would be worth at the day's close. */
    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Point {
        private String day;
        private double winners;
        private double model;
        private double average;
        private double fund;
    }
}
