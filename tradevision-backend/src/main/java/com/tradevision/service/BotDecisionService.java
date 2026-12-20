package com.tradevision.service;

import com.tradevision.model.ExecutionContext;
import com.tradevision.model.TradeCallRecord;
import com.tradevision.repository.ExecutionContextRepository;
import com.tradevision.repository.TradeCallRepository;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the crypto bot decided on each call it looked at, in plain words, for the screen: the
 * evaluations already recorded as {@link ExecutionContext}s, newest first, one per coin and
 * outcome, each marked BLOCK (a limit or safety check stopped it), SKIP (the call didn't qualify)
 * or TRADE (it went on to an order). Read only; it changes nothing the bot does.
 */
@Service
public class BotDecisionService {

    public static final String BLOCK = "BLOCK", SKIP = "SKIP", TRADE = "TRADE";

    /** The call itself didn't qualify; everything else that stopped a buy is a BLOCK. */
    // "Claimed entry price deviates 1.42% from live price (max allowed 1.0%)."
    private static final Pattern DEVIATION = Pattern.compile("deviates ([0-9.]+)% from live price \\(max allowed ([0-9.]+)%\\)");
    private static final Set<String> SKIP_CODES = Set.of(
        "REJECTED_MIN_CONFIDENCE", "REJECTED_CLIENT_MIN_CONFIDENCE", "REJECTED_NO_TRADE_FILTER",
        "REJECTED_SYMBOL_NOT_ENABLED", "REJECTED_NON_USDT_SYMBOL", "REJECTED_DIRECTION_NOT_SUPPORTED",
        "REJECTED_NON_LONG_DIRECTION", "REJECTED_SIGNAL_TOO_OLD", "REJECTED_CLIENT_PRICE_DEVIATION",
        "REJECTED_SERVER_PRICE_DEVIATION", "REJECTED_NON_FINITE_SIGNAL", "REJECTED_NON_POSITIVE_LEVELS",
        "REJECTED_LOSING_SETUP");

    private static final Pattern CONFIDENCE = Pattern.compile("confidence (\\d+(?:\\.\\d+)?)\\D+?(\\d+(?:\\.\\d+)?)%");
    private static final int MAX_TEXT = 240;

    private final ExecutionContextRepository contexts;
    private final TradeCallRepository calls;

    public BotDecisionService(ExecutionContextRepository contexts, TradeCallRepository calls) {
        this.contexts = contexts;
        this.calls = calls;
    }

    public record Decision(LocalDateTime at, String symbol, String level, String code, String text) {}

    /** Up to {@code limit} decisions on one of the user's credentials, newest first. */
    public List<Decision> recent(String userId, String credentialId, int limit) {
        List<ExecutionContext> recent = contexts.findTop200ByCredentialIdAndUserIdOrderByCreatedAtDesc(credentialId, userId);
        Set<String> signalIds = new HashSet<>();
        for (ExecutionContext c : recent) if (c.getSignalId() != null) signalIds.add(c.getSignalId());
        Map<String, String> symbols = new HashMap<>();
        for (TradeCallRecord r : calls.findAllById(signalIds)) symbols.put(r.getId(), r.getSymbol());

        List<Decision> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ExecutionContext c : recent) {
            String status = Objects.requireNonNullElse(c.getStatus(), "STARTED");
            // Still being evaluated: nothing decided yet.
            if ("STARTED".equals(status)) continue;
            String symbol = symbols.getOrDefault(c.getSignalId(), "?");
            // The scanner looks at the same coins every few minutes: show each outcome once.
            if (!seen.add(symbol + "|" + status)) continue;
            out.add(new Decision(c.getUpdatedAt() != null ? c.getUpdatedAt() : c.getCreatedAt(), symbol,
                level(status), status, text(status, c.getTerminalReason())));
            if (out.size() >= limit) break;
        }
        return out;
    }

    static String level(String status) {
        if (!status.startsWith("REJECTED") && !"FAILED".equals(status)) return TRADE;
        return SKIP_CODES.contains(status) ? SKIP : BLOCK;
    }

    /** The recorded reason, put the way a user reads it. */
    static String text(String status, String reason) {
        String r = reason == null ? "" : reason.trim();
        String plain = switch (status) {
            case "REJECTED_MIN_CONFIDENCE", "REJECTED_CLIENT_MIN_CONFIDENCE" -> {
                Matcher m = CONFIDENCE.matcher(r);
                yield m.find() ? "Confidence " + trim(m.group(1)) + "% is under your minimum " + trim(m.group(2)) + "%."
                    : "Confidence is under your minimum.";
            }
            case "REJECTED_SYMBOL_NOT_ENABLED" -> "This coin isn't in the bot's coin list.";
            case "REJECTED_NON_USDT_SYMBOL" -> "The bot only trades USDT pairs.";
            case "REJECTED_DIRECTION_NOT_SUPPORTED", "REJECTED_NON_LONG_DIRECTION" -> "A sell call: the bot only buys (spot).";
            case "REJECTED_SIGNAL_TOO_OLD" -> "The call was too old to trade on.";
            case "REJECTED_CLIENT_PRICE_DEVIATION", "REJECTED_SERVER_PRICE_DEVIATION" -> {
                Matcher m = DEVIATION.matcher(r);
                yield m.find() ? "The price had moved " + m.group(1) + "% from the call; your limit is " + trim(m.group(2)) + "%."
                    : "The price moved too far from the call.";
            }
            case "REJECTED_NON_FINITE_SIGNAL", "REJECTED_NON_POSITIVE_LEVELS" -> "The call's levels weren't valid.";
            case "REJECTED_NO_TRADE_FILTER" -> "No-trade filter: " + r;
            case "REJECTED_RISK_ENGINE" -> "Risk check: " + r;
            case "REJECTED_BTC_TREND", "REJECTED_EVENT_DAY", "REJECTED_LOSING_SETUP" -> r;
            case "REJECTED_SLOT_CAP_ACCOUNT" -> "At your limit of open trades.";
            case "REJECTED_SLOT_CAP_PLAN" -> "At this strategy plan's limit of open trades.";
            case "REJECTED_EXPOSURE_CAP" -> "Too much already invested: " + r;
            case "REJECTED_LIVE_NOT_AUTHORIZED" -> "Live trading isn't switched on for this account.";
            case "REJECTED_CREDENTIAL_RECONCILIATION_PENDING", "REJECTED_RECONCILIATION_IN_PROGRESS" ->
                "Paused while the bot checks that the exchange account matches its records.";
            case "REJECTED_CREDENTIAL_UNAVAILABLE" -> "The exchange connection was removed or turned off.";
            case "REJECTED_SIZING" -> "Couldn't size a trade: the balance is too low or a size check failed.";
            case "REJECTED_MIN_NOTIONAL" -> "The trade would be under Binance's minimum order size.";
            case "REJECTED_INSUFFICIENT_DEPTH" -> "Not enough buyers and sellers near the price.";
            case "REJECTED_LIVE_PRICE_FETCH_FAILED" -> "Couldn't get a live price to check the call.";
            case "REJECTED_PLAN_AUTHORIZATION", "REJECTED_PLAN_AUTHORIZATION_LOST" -> "Strategy plan: " + r;
            case "FILLED", "PROTECTED" -> "Bought; the stop-loss and target are set.";
            case "CLOSED" -> "Bought, and the trade has closed.";
            case "ORDER_SUBMITTED", "CLAIMED", "EXPOSURE_RESERVED", "SLOTS_RESERVED", "RISK_APPROVED" -> "Passed every check; buying.";
            default -> r.isEmpty() ? status.replace('_', ' ').toLowerCase(java.util.Locale.ROOT) : r;
        };
        return plain.length() > MAX_TEXT ? plain.substring(0, MAX_TEXT - 1) + "…" : plain;
    }

    private static String trim(String n) { return n.endsWith(".0") ? n.substring(0, n.length() - 2) : n; }
}
