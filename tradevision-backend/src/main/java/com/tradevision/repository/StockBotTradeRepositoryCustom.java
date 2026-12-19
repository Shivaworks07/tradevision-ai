package com.tradevision.repository;

/** Atomic status changes for stock bot trades. */
public interface StockBotTradeRepositoryCustom {
    /**
     * Moves one trade from {@code from} to {@code to} in a single database operation, only if it
     * is still in {@code from}. Returns true for the one caller that made the change; any other
     * caller racing for the same trade gets false and must leave it alone.
     */
    boolean transition(String tradeId, String from, String to);
}
