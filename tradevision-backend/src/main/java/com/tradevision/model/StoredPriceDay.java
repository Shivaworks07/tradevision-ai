package com.tradevision.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

/** One day of NSE's end-of-day prices, packed small, so a year of them isn't downloaded again every evening. */
@Document(collection = "nse_price_days")
@Data @NoArgsConstructor @AllArgsConstructor
public class StoredPriceDay {
    /** ISO day. */
    @Id private String day;
    private byte[] data;
}
