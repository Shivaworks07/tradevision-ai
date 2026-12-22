package com.tradevision.repository;

import com.tradevision.model.StockBotTrade;

/** Atomic status changes for stock bot trades. */
public interface StockBotTradeRepositoryCustom {
    /**
     * Moves one trade from {@code from} to {@code to} in a single database operation, only if it
     * is still in {@code from}. Returns true for the one caller that made the change; any other
     * caller racing for the same trade gets false and must leave it alone. It also raises the
     * stored {@code rev} by one, so a copy read before the claim can no longer be saved.
     */
    boolean transition(String tradeId, String from, String to);

    /**
     * Saves an existing trade only if nobody has changed it since it was read ({@code rev}) and no
     * run with a newer lock generation has saved it ({@code fence}). Returns false, changing
     * nothing, otherwise: the caller's copy is out of date and must not be acted on.
     */
    boolean saveFenced(StockBotTrade trade);
}
