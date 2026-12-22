package com.tradevision.service;

/**
 * An estimate of what an NSE equity delivery trade costs at Angel One, used for the daily loss
 * limit (SB-08) and the "after charges" figures on the screen; a trade's stored P&L is before charges. It
 * errs on the high side so the limit trips no later than it should:
 * <ul>
 *   <li>brokerage: ₹20 or 0.1% of the order value per executed order, whichever is lower;</li>
 *   <li>STT: 0.1% of the buy and of the sell value;</li>
 *   <li>NSE transaction charge: 0.00307% per side; SEBI fee: ₹10 per crore per side;</li>
 *   <li>stamp duty: 0.015% of the buy value;</li>
 *   <li>GST: 18% of brokerage, transaction charge and SEBI fee;</li>
 *   <li>DP charge: ₹20 plus GST per stock sold in a day.</li>
 * </ul>
 * Intraday trades cost less: STT is 0.025% of the sell value only, stamp duty 0.003% of the buy
 * value, and no DP charge; brokerage is ₹20 or 0.1% per order, whichever is lower, but at least ₹5
 * (angelone.in/exchange-transaction-charges, read December 2026).
 * Rates change; Angel One's contract note is the real figure.
 */
final class StockBotCharges {

    private StockBotCharges() {}

    static double buy(double value) {
        if (!(value > 0)) return 0;
        double brokerage = Math.min(20, value * 0.001);
        double exchange = value * 0.0000307;
        double sebi = value * 0.000001;
        return brokerage + value * 0.001 + exchange + sebi + value * 0.00015 + 0.18 * (brokerage + exchange + sebi);
    }

    static double sell(double value) {
        if (!(value > 0)) return 0;
        double brokerage = Math.min(20, value * 0.001);
        double exchange = value * 0.0000307;
        double sebi = value * 0.000001;
        return brokerage + value * 0.001 + exchange + sebi + 0.18 * (brokerage + exchange + sebi) + 20 * 1.18;
    }

    static double intradayBuy(double value) {
        if (!(value > 0)) return 0;
        double brokerage = Math.min(20, Math.max(5, value * 0.001));
        double exchange = value * 0.0000307;
        double sebi = value * 0.000001;
        return brokerage + exchange + sebi + value * 0.00003 + 0.18 * (brokerage + exchange + sebi);
    }

    static double intradaySell(double value) {
        if (!(value > 0)) return 0;
        double brokerage = Math.min(20, Math.max(5, value * 0.001));
        double exchange = value * 0.0000307;
        double sebi = value * 0.000001;
        return brokerage + value * 0.00025 + exchange + sebi + 0.18 * (brokerage + exchange + sebi);
    }

    /** Charges on buying a trade's shares, by its style. */
    static double buy(com.tradevision.model.StockBotTrade t, double value) {
        return t.isIntraday() ? intradayBuy(value) : buy(value);
    }

    static double sell(com.tradevision.model.StockBotTrade t, double value) {
        return t.isIntraday() ? intradaySell(value) : sell(value);
    }
}
