package com.tradevision.service;

import com.tradevision.service.GoldRateService.GoldRate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.*;

class GoldRateServiceTest {

    /** Goodreturns' own markup of 27 December 2026, shortened to the two tables. */
    private static String page(String tenGrams, String day) {
        return """
            <section title="Today Gold Price Per Gram in India (INR)"> <h2 class="gr-section-title"> Today Gold Price Per Gram in India (INR)</h2>
            <table class="gr-table"> <thead> <tr> <th>Gram</th> <th>24K</th> <th>22K</th> <th>18K</th> </tr> </thead> <tbody>
            <tr> <td>1</td> <td> &#x20b9;12,726 </td> <td> &#x20b9;11,665 </td> <td> &#x20b9;9,544 </td> </tr> %s
            <tr> <td>100</td> <td> &#x20b9;12,72,600 </td> <td> &#x20b9;11,66,500 </td> <td> &#x20b9;9,54,400 </td> </tr> </tbody> </table>
            <h2> Indian Major Cities Gold Rates Today (1 gram)</h2> <table> <tr> <td>Chennai</td> <td> &#x20b9;1 </td> <td> &#x20b9;1 </td> </tr> </table>
            <h2> Gold Rate in India for Last 10 Days (1 gram)</h2> <table> <tr> <th>Date</th> <th>24K</th> <th>22K</th> </tr> %s
            <tr> <td>Dec 23, 2026</td> <td> &#x20b9;12,611 <span> (+22) </span> </td> <td> &#x20b9;11,560 <span> (+20) </span> </td> </tr> </table>
            """.formatted(tenGrams, day);
    }
    private static final String TEN = "<tr> <td>10</td> <td> &#x20b9;1,27,260 </td> <td> &#x20b9;1,16,650 </td> <td> &#x20b9;95,440 </td> </tr>";
    private static String day(String date, String k24, String change) {
        return "<tr> <td>" + date + "</td> <td> &#x20b9;" + k24 + " <span class=\"green-span gr-delta-up\"> (" + change
            + ") </span> </td> <td> &#x20b9;11,665 <span> (+25) </span> </td> </tr>";
    }

    @Test @DisplayName("Reads the price of 10 grams, its date and the day's change")
    void parse_readsBothTables() {
        GoldRate r = GoldRateService.parse(page(TEN, day("Dec 25, 2026", "12,726", "+28")));

        assertThat(r.date()).isEqualTo(LocalDate.of(2026, 12, 25));
        assertThat(r.k24()).isEqualTo(127260);
        assertThat(r.k22()).isEqualTo(116650);
        assertThat(r.k18()).isEqualTo(95440);
        assertThat(r.changePct()).isCloseTo(0.2205, within(0.0001));   // 28 on 12,698
        assertThat(GoldRateService.parse(page(TEN, day("Dec 27, 2026", "12,726", "0"))).changePct()).isZero();
        assertThat(GoldRateService.parse(page(TEN, day("Dec 5, 2026", "12,726", "-115"))).changePct()).isCloseTo(-0.8956, within(0.0001));
    }

    @Test @DisplayName("On a day the price moved, the change beside each price isn't read as part of it")
    void parse_priceMoved() {
        String span = " <span class=\"red-span gr-delta-down\"> (%s) </span> </td> ";
        String ten = "<tr> <td>10</td> <td> &#x20b9;1,25,950" + span.formatted("-1,310") + "<td> &#x20b9;1,15,450" + span.formatted("-1,200")
            + "<td> &#x20b9;94,460" + span.formatted("-980") + "</tr>";

        for (String page : new String[] { page(ten, day("Dec 28, 2026", "12,595", "-131")), page(ten.replace("-", "+"), day("Dec 28, 2026", "12,595", "+131")) }) {
            GoldRate r = GoldRateService.parse(page);
            assertThat(new double[] { r.k24(), r.k22(), r.k18() }).containsExactly(125950, 115450, 94460);
        }
        assertThat(GoldRateService.parse(page(ten, day("Dec 28, 2026", "12,595", "-131"))).changePct()).isCloseTo(-1.0294, within(0.0001));
    }

    @Test @DisplayName("A page that has changed gives no price rather than a wrong one")
    void parse_changedPage_throws() {
        String ok = day("Dec 27, 2026", "12,726", "0");
        assertThatThrownBy(() -> GoldRateService.parse(null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> GoldRateService.parse("<html>Just a moment...</html>")).isInstanceOf(IllegalStateException.class);
        // The columns swapped round, and a daily rate that isn't the same price.
        assertThatThrownBy(() -> GoldRateService.parse(page("<tr> <td>10</td> <td>&#x20b9;1,16,650</td> <td>&#x20b9;1,27,260</td> <td>&#x20b9;95,440</td> </tr>", ok)))
            .hasMessageContaining("don't fit together");
        assertThatThrownBy(() -> GoldRateService.parse(page(TEN, day("Dec 27, 2026", "11,788", "0")))).hasMessageContaining("don't fit together");
    }

    @Test @DisplayName("A rate more than five days old isn't shown")
    void fresh_dropsAnOldRate() {
        GoldRate r = GoldRateService.parse(page(TEN, day("Dec 27, 2026", "12,726", "0")));
        assertThat(GoldRateService.fresh(r, LocalDate.of(2027, 1, 1))).isEqualTo(r);
        assertThat(GoldRateService.fresh(r, LocalDate.of(2027, 1, 2))).isNull();
        assertThat(GoldRateService.fresh(null, LocalDate.of(2027, 1, 2))).isNull();
    }
}
