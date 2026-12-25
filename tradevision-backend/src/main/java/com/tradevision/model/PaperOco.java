package com.tradevision.model;

import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * The durable record a simulated OCO (one-cancels-the-other take-profit/stop-loss pair) needs.
 * Since PAPER mode never actually places a real OCO on any exchange, this is the only place its
 * trigger prices and state exist at all. Deliberately as minimal as this codebase's real
 * OrphanedOco model, since the simulation only needs to answer one question on every check: has
 * the live market price crossed either trigger yet.
 */
@Data @NoArgsConstructor
@Document(collection = "paper_ocos")
public class PaperOco {
    @Id
    private String id;
    private String userId;
    private String credentialId;
    private String symbol;
    private String side; // the ORIGINAL position's side (LONG/SHORT) -- determines which direction counts as "triggered" for each leg
    private BigDecimal quantity;
    private BigDecimal takeProfitPrice;
    private BigDecimal stopLossPrice;
    /** Set for a trailing stop: stopLossPrice is raised to stay this far below the highest price seen. */
    private Integer trailingDeltaBips;
    /**
     * Kept purely for interface-contract consistency with BinanceBrokerAdapter's
     * getOcoStatusByClientOrderId -- PAPER mode has no real exchange divergence to recover from
     * (its own database record is the ground truth), but every BrokerAdapter implementation
     * should honor the same interface contract uniformly.
     */
    private String listClientOrderId;
    /** NEW (still active, neither trigger crossed yet), TP_FILLED, SL_FILLED, or CANCELLED. */
    private String status = "NEW";
    private LocalDateTime createdAt = LocalDateTime.now();
    private LocalDateTime resolvedAt;
    /**
     * The price this OCO filled at -- null until resolved, exactly like resolvedAt above. For a
     * stop-loss it is the market price observed at that moment, not the stored trigger price, so
     * the simulated fill reflects gap/slippage past the trigger, the way a real stop-loss can gap
     * past it in a fast-moving market. For a target it is the target itself: a resting limit
     * order fills at its own price.
     */
    private java.math.BigDecimal resolvedPrice;
}
