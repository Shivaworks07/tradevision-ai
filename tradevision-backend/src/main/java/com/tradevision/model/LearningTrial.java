package com.tradevision.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.ArrayList;
import java.util.List;

/** The paper trial of the learning model on swing calls, in one document so that it is always saved as a whole. */
@Document(collection = "learning_trial")
@Data @NoArgsConstructor
public class LearningTrial {
    public static final String ID = "v1";

    @Id private String id = ID;
    private String startedOn;
    private String lastDay;
    /** Buys the way the stock bot chooses today, and buys only what the model likes. */
    private Account today;
    private Account model;
    private Holding fund;
    private List<Point> history = new ArrayList<>();
    private Version inUse;
    /** Trained later than {@link #inUse}; takes over only after doing at least as well on calls neither had seen. */
    private Version challenger;
    private int daysSinceCheck;
    /** The model's score a call must beat. */
    private double bar;
    private int lastCalls;
    private int lastLiked;
    private List<Check> checks = new ArrayList<>();

    @Data @NoArgsConstructor
    public static class Account {
        private double cash;
        private double charges;
        private List<Holding> holdings = new ArrayList<>();
        private List<Order> toBuy = new ArrayList<>();
        private List<Closed> closed = new ArrayList<>();
    }

    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Order {
        private String symbol;
        private String isin;
        private double risk;
        private double confidence;
        /** The close it was called at; 0 for orders saved before this was kept. */
        private double close;
    }

    @Data @NoArgsConstructor
    public static class Holding {
        private String symbol;
        private String isin;
        private String boughtOn;
        private double shares;
        private double entry;
        private double stop;
        private double target;
        private double lastPrice;
        /** Rupees paid, charges included. */
        private double paid;
        private double confidence;
        private int days;
    }

    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Closed {
        private String symbol;
        private String boughtOn;
        private String soldOn;
        private double entry;
        private double exit;
        /** TARGET, STOP or TIME. */
        private String reason;
        private double profit;
        private double resultPct;
    }

    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Point {
        private String day;
        private double today;
        private double model;
        private double fund;
    }

    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Version {
        private String trainedOn;
        private int examples;
        private double base;
        private int[] columns;
        private int[] above;
        private double[] leaves;
    }

    /** One comparison of a new version with the one in use, on calls neither had learned from. */
    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Check {
        private String day;
        private int calls;
        private double inUsePct;
        private double challengerPct;
        private boolean adopted;
    }
}
