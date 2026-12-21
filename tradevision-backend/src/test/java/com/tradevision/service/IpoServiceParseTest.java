package com.tradevision.service;

import com.tradevision.model.IpoItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class IpoServiceParseTest {

    private final IpoService svc = new IpoService();

    private static Map<String, String> row(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', nullValues = "NULL", value = {
        "&#8377;<b>25</b> (19.69%)<br>        | 25.0",
        "<b>&#8377;25</b> (19.69%)            | 25.0",
        "₹25 (19.69%)                         | 25.0",
        "<span class=\"text-success\">&#8377;1,200</span> | 1200.0",
        "&#8377;<b>-12.5</b> (-3.10%)         | -12.5",
        "40                                   | 40.0",
        "&#8377;<b>--</b> (0.00%)             | NULL",
        "--                                   | NULL",
        "(12.5%)                              | NULL",
        "''                                   | NULL",
    })
    @DisplayName("GMP is read from every form the source has used; '--' means none yet, never 0")
    void gmpForms(String cell, Double want) {
        assertThat(IpoService.gmpValue(cell)).isEqualTo(want);
    }

    @Test
    @DisplayName("a row gives price, GMP and its %, lot, size, subscription and every visible column")
    void parsesARow() {
        IpoItem ipo = svc.parseRecord(row(
            "~ipo_name", "Carlsberg India",
            "Name", "<a href=\"/ipo/carlsberg\">Carlsberg India</a> <span class=\"badge\">IPO</span>",
            "GMP", "<b>&#8377;60</b> (14.12%)",
            "Rating", "<img src=\"fire.png\"><img src=\"fire.png\">",
            "Sub", "12.34x",
            "GMP(L/H) (&#8377;)", "40 / 75",
            "Price (&#8377;)", "425",
            "IPO Size (&#8377; in cr)", "&#8377;3672.80",
            "Lot", "35",
            "BoA Dt", "22-Dec",
            "~Srt_Open", "2026-12-17", "~Srt_Close", "2026-12-21", "~Str_Listing", "2026-12-24",
            "~IPO_Category", "IPO", "~id", "1234"));

        assertThat(ipo.getCompany()).isEqualTo("Carlsberg India");
        assertThat(ipo.getPriceMin()).isEqualTo(425.0);
        assertThat(ipo.getGmp()).isEqualTo(60.0);          // not the 40/75 range column
        assertThat(ipo.getGmpPct()).isEqualTo(14.1);
        assertThat(ipo.getLotSize()).isEqualTo(35);
        assertThat(ipo.getIssueSize()).isEqualTo("₹3672.80");
        assertThat(ipo.getSubscription()).isEqualTo(12.34);
        assertThat(ipo.getExchange()).isEqualTo("Mainboard");
        assertThat(ipo.getDetails())
            .containsEntry("GMP(L/H) (₹)", "40 / 75")
            .containsEntry("BoA Dt", "22-Dec")
            .containsEntry("Sub", "12.34x")
            .doesNotContainKeys("~id", "Name", "Rating"); // internal ids, the name and image-only cells are left out
    }

    @Test
    @DisplayName("the fire rating is read as 1-5, and its column name is shown as an emoji, not &#128293;")
    void rating() {
        IpoItem ipo = svc.parseRecord(row("~ipo_name", "Harit Industries", "&#128293;Rating", "&#128293;&#128293;&#128293;",
            "Price (&#8377;)", "120"));
        assertThat(ipo.getRating()).isEqualTo(3);
        assertThat(ipo.getDetails()).containsEntry("\uD83D\uDD25Rating", "\uD83D\uDD25\uD83D\uDD25\uD83D\uDD25");
        assertThat(IpoService.plain("a &#x20B9; b &#999999999; c")).isEqualTo("a ₹ b &#999999999; c");
    }

    @Test
    @DisplayName("before bidding and before any grey market: no subscription and no GMP, not zeros")
    void emptyCells() {
        IpoItem ipo = svc.parseRecord(row("~ipo_name", "Neptune Holidays", "Name", "Neptune Holidays BSE SME",
            "GMP", "&#8377;<b>--</b> (0.00%)", "Sub", "-", "Price (&#8377;)", "72", "~IPO_Category", "SME"));
        assertThat(ipo.getGmp()).isNull();
        assertThat(ipo.getGmpPct()).isNull();
        assertThat(ipo.getSubscription()).isNull();
        assertThat(ipo.getExchange()).isEqualTo("BSE SME");
    }
}
