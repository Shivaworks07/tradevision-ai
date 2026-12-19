package com.tradevision.service;

import com.tradevision.model.BrokerCredential;
import com.tradevision.model.BrokerMode;
import com.tradevision.model.Position;
import com.tradevision.repository.PositionRepository;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class TaxExportServiceTest {

    /** A server-local time for an IST wall-clock time, so the tests pass in any JVM time zone. */
    private static LocalDateTime ist(int y, int m, int d, int h, int min) {
        return LocalDateTime.of(y, m, d, h, min).atZone(TaxExportService.IST)
            .withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
    }

    private static Position trade(LocalDateTime closed, String qty, String buy, String sell, String pnl, String entryFee, String exitFee) {
        Position p = new Position();
        p.setSymbol("BTCUSDT");
        p.setMode(BrokerMode.LIVE);
        p.setStatus("CLOSED");
        p.setOpenedAt(closed.minusHours(3));
        p.setClosedAt(closed);
        p.setClosedQuantity(qty == null ? null : new BigDecimal(qty));
        p.setAvgEntryPrice(buy == null ? null : new BigDecimal(buy));
        p.setExitPrice(sell == null ? null : new BigDecimal(sell));
        p.setRealizedPnlQuote(new BigDecimal(pnl));
        p.setEntryFeeQuote(entryFee == null ? null : new BigDecimal(entryFee));
        p.setExitFeeQuote(exitFee == null ? null : new BigDecimal(exitFee));
        return p;
    }

    private static NavigableMap<LocalDate, BigDecimal> rates(Object... dayRate) {
        NavigableMap<LocalDate, BigDecimal> m = new TreeMap<>();
        for (int i = 0; i < dayRate.length; i += 2) m.put(LocalDate.parse((String) dayRate[i]), new BigDecimal((String) dayRate[i + 1]));
        return m;
    }

    @Test
    void gainIsTaxedAt30PercentPerTrade_lossesAreNotSetOff_andTdsIsOnTheSaleValue() {
        var win = trade(ist(2025, 6, 2, 15, 0), "0.5", "60000", "62000", "980", "30", "31");   // gain 1000 USDT
        var loss = trade(ist(2025, 6, 3, 15, 0), "0.5", "62000", "61000", "-530", "15", "15"); // gain -500 USDT
        String csv = TaxExportService.csv(List.of(win, loss), rates("2025-06-02", "85", "2025-06-03", "86"));
        String[] lines = csv.split("\r\n");

        assertThat(lines[0]).isEqualTo(TaxExportService.HEADER);
        // Win: sale 31000 USDT = 2,635,000 INR; gain 1000 USDT = 85,000 INR; tax 25,500; TDS 26,350.
        assertThat(lines[1]).isEqualTo("1,BTCUSDT,LIVE,2025-06-02 12:00,2025-06-02 15:00,0.50000000,60000.00000000,30000.00,"
            + "62000.00000000,31000.00,61.0000,1000.00,980.00,85.0000,2635000.00,85000.00,25500.00,26350.00,");
        // Loss: no tax, still TDS on the sale (30500 USDT * 86 = 2,623,000 INR).
        assertThat(lines[2]).contains(",-500.00,-530.00,86.0000,2623000.00,-43000.00,0.00,26230.00,");
        // Totals: tax stays 25,500 (the loss does not reduce it).
        assertThat(lines[3]).startsWith("TOTAL,").contains(",61500.00,91.0000,500.00,450.00,,5258000.00,42000.00,25500.00,52580.00,");
    }

    @Test
    void weekendSaleUsesTheLastPublishedRate_andMissingRateLeavesInrBlank() {
        var saturday = trade(ist(2025, 6, 7, 10, 0), "1", "100", "110", "9.8", null, null);
        String csv = TaxExportService.csv(List.of(saturday), rates("2025-06-06", "85.5"));
        assertThat(csv.split("\r\n")[1]).contains(",85.5000,9405.00,855.00,256.50,94.05,");

        String noRate = TaxExportService.csv(List.of(saturday), rates());
        assertThat(noRate.split("\r\n")[1]).endsWith(",10.00,9.80,,,,,,No USD/INR rate");
        assertThat(noRate.split("\r\n")[2]).contains("INR totals left out");
    }

    @Test
    void tradeWithoutQuantityOrPricesIsListedButMarked() {
        var p = trade(ist(2025, 7, 1, 9, 0), null, null, "100", "-5", null, null);
        String row = TaxExportService.csv(List.of(p), rates("2025-07-01", "85")).split("\r\n")[1];
        assertThat(row).endsWith("Quantity or prices not recorded");
    }

    @Test
    void textCellsCannotRunAsSpreadsheetFormulas() {
        assertThat(TaxExportService.text("=HYPERLINK(\"http://x\")")).isEqualTo("\"'=HYPERLINK(\"\"http://x\"\")\"");
        assertThat(TaxExportService.text("+1")).isEqualTo("'+1");
        assertThat(TaxExportService.text("@SUM(A1)")).isEqualTo("'@SUM(A1)");
        assertThat(TaxExportService.text("a,b")).isEqualTo("\"a,b\"");
        assertThat(TaxExportService.text("BTCUSDT")).isEqualTo("BTCUSDT");
    }

    @Test
    void parsesFrankfurterRates() throws Exception {
        var svc = new TaxExportService(mock(PositionRepository.class), mock(BrokerCredentialService.class));
        var r = svc.parseRates("{\"amount\":1.0,\"base\":\"USD\",\"rates\":{\"2025-04-01\":{\"INR\":85.47},\"2025-04-02\":{\"INR\":85.6}}}");
        assertThat(r).hasSize(2);
        assertThat(r.get(LocalDate.of(2025, 4, 2))).isEqualByComparingTo("85.6");
        assertThat(svc.parseRates("{}")).isEmpty();
    }

    @Test
    void exportKeepsOnlyTheFinancialYear_inIst_andNamesTheFile() {
        var repo = mock(PositionRepository.class);
        var creds = mock(BrokerCredentialService.class);
        var credential = new BrokerCredential();
        credential.setMode(BrokerMode.LIVE);
        when(creds.ownedCredentialForExit("u1", "c1")).thenReturn(credential);
        var before = trade(ist(2025, 3, 31, 23, 59), "1", "100", "110", "10", null, null); // FY 2024-25
        var first = trade(ist(2025, 4, 1, 0, 0), "1", "100", "110", "10", null, null);     // FY 2025-26
        var last = trade(ist(2026, 3, 31, 23, 59), "1", "100", "90", "-10", null, null);   // FY 2025-26
        var after = trade(ist(2026, 4, 1, 0, 0), "1", "100", "110", "10", null, null);     // FY 2026-27
        when(repo.findByUserIdAndCredentialIdAndStatusIn(eq("u1"), eq("c1"), any())).thenReturn(List.of(after, last, before, first));

        var svc = spy(new TaxExportService(repo, creds));
        doReturn(rates("2025-03-25", "85")).when(svc).usdInrRates(any(), any());
        var export = svc.export("u1", "c1", 2025);

        assertThat(export.fileName()).isEqualTo("tradevision-live-FY2025-26.csv");
        assertThat(export.inrRatesAvailable()).isTrue();
        String[] lines = export.csv().split("\r\n");
        assertThat(lines).hasSize(4); // header, two trades, total
        assertThat(lines[1]).contains(",2025-04-01 00:00,");
        assertThat(lines[2]).contains(",2026-03-31 23:59,");

        when(creds.ownedCredentialForExit("u2", "c1")).thenThrow(new IllegalArgumentException("No broker credential"));
        assertThatThrownBy(() -> svc.export("u2", "c1", 2025)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void usdInrRates_askFrankfurterAtItsCurrentAddress() throws Exception {
        var svc = new TaxExportService(mock(PositionRepository.class), mock(BrokerCredentialService.class));
        var http = mock(org.springframework.web.client.RestTemplate.class);
        var field = TaxExportService.class.getDeclaredField("http");
        field.setAccessible(true);
        field.set(svc, http);
        var url = org.mockito.ArgumentCaptor.forClass(String.class);
        when(http.getForObject(url.capture(), eq(String.class))).thenReturn("{\"rates\":{\"2026-04-01\":{\"INR\":85.1}}}");

        var r = svc.usdInrRates(LocalDate.of(2026, 4, 1), LocalDate.of(2026, 4, 2));

        assertThat(url.getValue()).isEqualTo("https://api.frankfurter.dev/v1/2026-03-25..2026-04-02?from=USD&to=INR");
        assertThat(r.get(LocalDate.of(2026, 4, 1))).isEqualByComparingTo("85.1");
    }
}
