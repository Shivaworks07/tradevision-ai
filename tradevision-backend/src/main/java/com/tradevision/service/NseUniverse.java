package com.tradevision.service;

import java.util.List;

/**
 * Large, liquid NSE stocks the stock bot may scan beyond the user's starred list: the Nifty 100
 * (Nifty 50 plus Nifty Next 50), with current NSE symbols. Index membership changes twice a year;
 * a symbol that stops trading just returns no quote and is skipped, so a stale entry is harmless.
 */
public final class NseUniverse {

    private NseUniverse() {}

    public static final List<String> NIFTY_100 = List.of(
        // Nifty 50
        "ADANIENT", "ADANIPORTS", "APOLLOHOSP", "ASIANPAINT", "AXISBANK", "BAJAJ-AUTO", "BAJFINANCE",
        "BAJAJFINSV", "BEL", "BHARTIARTL", "CIPLA", "COALINDIA", "DRREDDY", "EICHERMOT", "ETERNAL",
        "GRASIM", "HCLTECH", "HDFCBANK", "HDFCLIFE", "HINDALCO", "HINDUNILVR", "ICICIBANK", "INDIGO",
        "INFY", "ITC", "JIOFIN", "JSWSTEEL", "KOTAKBANK", "LT", "M&M", "MARUTI", "MAXHEALTH",
        "NESTLEIND", "NTPC", "ONGC", "POWERGRID", "RELIANCE", "SBILIFE", "SBIN", "SHRIRAMFIN",
        "SUNPHARMA", "TATACONSUM", "TATASTEEL", "TCS", "TECHM", "TITAN", "TMPV", "TRENT",
        "ULTRACEMCO", "WIPRO",
        // Nifty Next 50
        "ABB", "ADANIENSOL", "ADANIGREEN", "ADANIPOWER", "AMBUJACEM", "BAJAJHLDNG", "BANKBARODA",
        "BOSCHLTD", "BPCL", "BRITANNIA", "CANBK", "CGPOWER", "CHOLAFIN", "DABUR", "DIVISLAB", "DLF",
        "DMART", "GAIL", "GODREJCP", "HAL", "HAVELLS", "HINDZINC", "HYUNDAI", "ICICIGI", "ICICIPRULI",
        "INDHOTEL", "IOC", "IRFC", "JINDALSTEL", "JSWENERGY", "LICI", "LODHA", "LTIM", "MOTHERSON",
        "NAUKRI", "PFC", "PIDILITIND", "PNB", "RECLTD", "SHREECEM", "SIEMENS", "SOLARINDS", "TATAPOWER",
        "TMCV", "TORNTPHARM", "TVSMOTOR", "UNITDSPR", "VBL", "VEDL", "ZYDUSLIFE");
}
