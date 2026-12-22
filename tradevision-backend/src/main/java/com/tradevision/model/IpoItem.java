package com.tradevision.model;

import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;

@Data @NoArgsConstructor @AllArgsConstructor
public class IpoItem {
    private String company;
    private String symbol;
    private String openDate;      // ISO yyyy-MM-dd if known, else raw text
    private String closeDate;
    private String listingDate;
    private double priceMin;
    private double priceMax;
    private int    lotSize;
    private Double gmp;           // nullable — unofficial grey market premium
    private Double gmpPct;
    private String gmpSource;     // who published the GMP, when it is not the main source
    private String status;        // OPEN | UPCOMING | CLOSED | LISTED — computed from dates
    private String category;
    private String issueSize;
    private String exchange;      // NSE | BSE | NSE SME | BSE SME
    private Integer rating;       // the source's 1-5 fire rating, null when it gives none
    private Double subscription;  // times subscribed so far, null before bidding starts
    /** Every column the source shows for this IPO, as plain text (column name → value). */
    private java.util.Map<String, String> details = new java.util.LinkedHashMap<>();
    private String source;        // where this record came from, for transparency
    private long   fetchedAtMs;
}
