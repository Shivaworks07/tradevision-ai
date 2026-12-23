package com.tradevision.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.ArrayList;
import java.util.List;

/** The app's buy calls at one day's close, kept so the learning model can learn from how they ended. */
@Document(collection = "stock_call_days")
@Data @NoArgsConstructor @AllArgsConstructor
public class StockCallDay {
    /** ISO day. */
    @Id private String day;
    private List<Call> calls = new ArrayList<>();

    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Call {
        private String symbol;
        private String isin;
        private double confidence;
        /** The stop's distance as a fraction of the price. */
        private double risk;
        private double price;
        /** The facts the model judges it by, as bin numbers. */
        private byte[] facts;
        /** Percent after charges; null until it has ended. */
        private Double resultPct;
        /** Never tradable (the stock didn't trade the next day): not an example. */
        private boolean unusable;
    }
}
