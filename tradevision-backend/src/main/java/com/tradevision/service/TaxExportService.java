package com.tradevision.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradevision.model.BrokerCredential;
import com.tradevision.model.Position;
import com.tradevision.repository.PositionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * A CSV of one connection's closed trades in an Indian financial year (1 April to 31 March, IST),
 * laid out for the crypto tax rules: gains are taxed at 30% per trade, a loss is not set off
 * against any gain, and only the cost of buying counts against the sale (fees are not
 * deductible). 1% TDS applies to the sale value. Values are in USDT, the quote asset, and in INR
 * at the USD/INR reference rate of the sale date (USDT taken as one US dollar).
 *
 * The figures are estimates to help fill in a return, not tax advice: cess and surcharge are not
 * included, and TDS already withheld by an exchange is not known here.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaxExportService {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final BigDecimal TAX_RATE = new BigDecimal("0.30");
    static final BigDecimal TDS_RATE = new BigDecimal("0.01");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final PositionRepository positionRepo;
    private final BrokerCredentialService credentialService;
    private final RestTemplate http = new RestTemplate();
    private final ObjectMapper mapper = new ObjectMapper();

    public record Export(String fileName, String csv, boolean inrRatesAvailable) {}

    /** @param fyStartYear 2025 for FY 2025-26 (1 April 2025 to 31 March 2026) */
    public Export export(String userId, String credentialId, int fyStartYear) {
        BrokerCredential credential = credentialService.ownedCredentialForExit(userId, credentialId); // ownership check
        LocalDate from = LocalDate.of(fyStartYear, 4, 1);
        LocalDate to = from.plusYears(1); // exclusive
        LocalDateTime fromServer = toServerTime(from), toServer = toServerTime(to);
        List<Position> trades = positionRepo
            .findByUserIdAndCredentialIdAndStatusIn(userId, credentialId, TradingPerformanceService.CLOSED_STATUSES).stream()
            .filter(p -> p.getClosedAt() != null && !p.getClosedAt().isBefore(fromServer) && p.getClosedAt().isBefore(toServer))
            .sorted(Comparator.comparing(Position::getClosedAt))
            .toList();
        NavigableMap<LocalDate, BigDecimal> rates = trades.isEmpty() ? new TreeMap<>() : usdInrRates(from, to.minusDays(1));
        String name = String.format("tradevision-%s-FY%d-%02d.csv",
            credential.getMode().name().toLowerCase(), fyStartYear, (fyStartYear + 1) % 100);
        return new Export(name, csv(trades, rates), !rates.isEmpty());
    }

    static final String HEADER = String.join(",", "Trade", "Symbol", "Mode", "Opened (IST)", "Closed (IST)", "Quantity",
        "Buy price (USDT)", "Buy value (USDT)", "Sell price (USDT)", "Sale value (USDT)", "Fees (USDT)",
        "Gain for tax (USDT)", "Net P&L after fees (USDT)", "USD/INR on sale date", "Sale value (INR)", "Gain for tax (INR)",
        "Tax at 30% (INR)", "TDS 1% of sale (INR)", "Note");

    /** Package-private for tests: the rows, given the trades and the rates already fetched. */
    static String csv(List<Position> trades, NavigableMap<LocalDate, BigDecimal> rates) {
        StringBuilder out = new StringBuilder(HEADER).append("\r\n");
        BigDecimal saleUsdt = BigDecimal.ZERO, gainUsdt = BigDecimal.ZERO, netUsdt = BigDecimal.ZERO, fees = BigDecimal.ZERO;
        BigDecimal saleInr = BigDecimal.ZERO, gainInr = BigDecimal.ZERO, taxInr = BigDecimal.ZERO, tdsInr = BigDecimal.ZERO;
        boolean inrComplete = true;
        int n = 0;
        for (Position p : trades) {
            n++;
            BigDecimal qty = p.getClosedQuantity();
            BigDecimal buy = p.getAvgEntryPrice(), sell = p.getExitPrice();
            boolean priced = qty != null && qty.signum() > 0 && buy != null && sell != null;
            BigDecimal buyValue = priced ? buy.multiply(qty) : null;
            BigDecimal saleValue = priced ? sell.multiply(qty) : null;
            BigDecimal gain = priced ? saleValue.subtract(buyValue) : null;
            BigDecimal fee = add(p.getEntryFeeQuote(), p.getExitFeeQuote());
            LocalDate saleDate = p.getClosedAt().atZone(ZoneId.systemDefault()).withZoneSameInstant(IST).toLocalDate();
            BigDecimal rate = rateOn(rates, saleDate);

            BigDecimal rowSaleInr = null, rowGainInr = null, rowTax = null, rowTds = null;
            if (priced && rate != null) {
                rowSaleInr = saleValue.multiply(rate);
                rowGainInr = gain.multiply(rate);
                rowTax = rowGainInr.signum() > 0 ? rowGainInr.multiply(TAX_RATE) : BigDecimal.ZERO; // no loss set-off
                rowTds = rowSaleInr.multiply(TDS_RATE);
                saleInr = saleInr.add(rowSaleInr); gainInr = gainInr.add(rowGainInr);
                taxInr = taxInr.add(rowTax); tdsInr = tdsInr.add(rowTds);
            } else {
                inrComplete = false;
            }
            if (priced) { saleUsdt = saleUsdt.add(saleValue); gainUsdt = gainUsdt.add(gain); }
            if (p.getRealizedPnlQuote() != null) netUsdt = netUsdt.add(p.getRealizedPnlQuote());
            if (fee != null) fees = fees.add(fee);

            String note = !priced ? "Quantity or prices not recorded"
                : "CLOSED_UNVERIFIED_PNL".equals(p.getStatus()) ? "P&L not verified"
                : "NAKED_FLATTENED".equals(p.getStatus()) ? "Emergency close"
                : rate == null ? "No USD/INR rate" : "";
            out.append(String.join(",",
                String.valueOf(n), text(p.getSymbol()), text(p.getMode() == null ? "" : p.getMode().name()),
                p.getOpenedAt() == null ? "" : ist(p.getOpenedAt()), ist(p.getClosedAt()),
                num(qty, 8), num(buy, 8), num(buyValue, 2), num(sell, 8), num(saleValue, 2), num(fee, 4),
                num(gain, 2), num(p.getRealizedPnlQuote(), 2), num(rate, 4),
                num(rowSaleInr, 2), num(rowGainInr, 2), num(rowTax, 2), num(rowTds, 2), text(note))).append("\r\n");
        }
        out.append(String.join(",", "TOTAL", "", "", "", "", "", "", "", "", num(saleUsdt, 2), num(fees, 4),
            num(gainUsdt, 2), num(netUsdt, 2), "",
            inrComplete ? num(saleInr, 2) : "", inrComplete ? num(gainInr, 2) : "",
            inrComplete ? num(taxInr, 2) : "", inrComplete ? num(tdsInr, 2) : "",
            text(inrComplete ? "Tax excludes 4% cess and any surcharge" : "INR totals left out: some trades have no INR value")))
            .append("\r\n");
        return out.toString();
    }

    /** The rate on the sale date, or the last published before it (none on weekends and holidays). */
    static BigDecimal rateOn(NavigableMap<LocalDate, BigDecimal> rates, LocalDate date) {
        var e = rates.floorEntry(date);
        return e != null && !e.getKey().isBefore(date.minusDays(7)) ? e.getValue() : null;
    }

    /** USD/INR reference rates from Frankfurter (ECB data); empty when the service cannot be reached. */
    NavigableMap<LocalDate, BigDecimal> usdInrRates(LocalDate from, LocalDate to) {
        // A week earlier, so a sale on the first days of April still finds the previous rate.
        String url = "https://api.frankfurter.app/v1/" + from.minusDays(7) + ".." + to + "?from=USD&to=INR";
        try {
            return parseRates(http.getForObject(url, String.class));
        } catch (Exception e) {
            log.warn("USD/INR rates unavailable for {}..{}: {}", from, to, e.getMessage());
            return new TreeMap<>();
        }
    }

    NavigableMap<LocalDate, BigDecimal> parseRates(String json) throws Exception {
        NavigableMap<LocalDate, BigDecimal> rates = new TreeMap<>();
        JsonNode node = json == null ? null : mapper.readTree(json).get("rates");
        if (node == null) return rates;
        for (Map.Entry<String, JsonNode> day : node.properties()) {
            JsonNode inr = day.getValue().get("INR");
            if (inr != null && inr.isNumber() && inr.decimalValue().signum() > 0) {
                rates.put(LocalDate.parse(day.getKey()), inr.decimalValue());
            }
        }
        return rates;
    }

    private static LocalDateTime toServerTime(LocalDate istDate) {
        return istDate.atStartOfDay(IST).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
    }

    private static String ist(LocalDateTime serverTime) {
        return serverTime.atZone(ZoneId.systemDefault()).withZoneSameInstant(IST).format(WHEN);
    }

    private static BigDecimal add(BigDecimal a, BigDecimal b) {
        if (a == null) return b;
        return b == null ? a : a.add(b);
    }

    private static String num(BigDecimal v, int scale) {
        return v == null ? "" : v.setScale(scale, RoundingMode.HALF_UP).toPlainString();
    }

    /**
     * A text cell, quoted when needed. A leading =, +, -, @ or tab is neutralised so a value can
     * never run as a formula when the file is opened in a spreadsheet (CSV injection).
     */
    static String text(String v) {
        if (v == null || v.isEmpty()) return "";
        String s = "=+-@\t\r".indexOf(v.charAt(0)) >= 0 ? "'" + v : v;
        return s.matches(".*[\",\r\n].*") ? "\"" + s.replace("\"", "\"\"") + "\"" : s;
    }
}
