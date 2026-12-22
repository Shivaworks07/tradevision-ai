package com.tradevision.service;

import com.tradevision.model.IpoItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.List;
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

    // ── IPOWatch GMP ─────────────────────────────────────────

    /** An IPOWatch-like page: the IPO list is JSON text split across two Next.js flight chunks. */
    private static final String IPOWATCH_PAGE = """
        <html><head><title>IPO Watch</title></head><body><div id="root"></div>
        <script>self.__next_f.push([1,"5:[\\"$\\",\\"$Ld\\",null,{\\"initialIpos\\":[{\\"id\\":2522,\\"name\\":\\"Sillverton Industries\\",\\"type\\":\\"Mainboard\\",\\"issuePrice\\":72,\\"gmp\\":6,\\"gmpDisplay\\":\\"₹6.00\\"},{\\"id\\":2,\\"name\\":\\"Ecofuel Systems\\",\\"type\\":\\"NSE Emerge\\",\\"gmp\\":0,"])</script>
        <script>self.__next_f.push([1,"\\"gmpDisplay\\":\\"₹0.00\\"},{\\"id\\":3,\\"name\\":\\"Maharaja Polyfab\\",\\"type\\":\\"BSE SME\\",\\"gmp\\":0,\\"gmpDisplay\\":\\"—\\"}],\\"initialGmpConfig\\":{\\"showGmp\\":true}}]\\n"])</script>
        </body></html>
        """;

    @Test
    @DisplayName("IPOWatch page: GMP per IPO from the joined flight data; a \"—\" GMP is left out, ₹0 kept")
    void parseIpoWatchGmp_readsTheEmbeddedList() throws Exception {
        Map<String, Double> gmps = IpoService.parseIpoWatchGmp(IPOWATCH_PAGE);
        assertThat(gmps).containsExactly(
            Map.entry("sillverton industries", 6.0),
            Map.entry("ecofuel systems", 0.0));
    }

    @Test
    @DisplayName("IPOWatch page without the list (layout changed, error page) gives no GMPs, not an error")
    void parseIpoWatchGmp_noList() throws Exception {
        assertThat(IpoService.parseIpoWatchGmp("<html><body>Not found</body></html>")).isEmpty();
        assertThat(IpoService.parseIpoWatchGmp(null)).isEmpty();
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
        "Sillverton Industries Ltd   | sillverton industries",
        "NDR InvIT Trust InvIT       | ndr",
        "NDR InvIT Trust             | ndr",
        "Hindustan Coca-Cola IPO     | hindustan coca cola",
        "Larsen & Toubro Limited     | larsen and toubro",
    })
    void nameKey_dropsPunctuationAndNoiseWords(String name, String key) {
        assertThat(IpoService.nameKey(name)).isEqualTo(key);
    }

    @Test
    @DisplayName("GMP is matched by name, also when one name has extra trailing words; ambiguous names get none")
    void fillGmp_matchesByName() {
        IpoItem silver = ipo("Sillverton Industries", 72);
        IpoItem eco = ipo("Ecofuel Systems India", 108);
        IpoItem unknown = ipo("Some Other Company", 100);
        IpoItem tata = ipo("Tata", 100);
        IpoItem known = ipo("Ujin Pharma", 153);
        known.setGmp(4.0);
        Map<String, Double> gmps = new LinkedHashMap<>();
        gmps.put("sillverton industries", 6.0);
        gmps.put("ecofuel systems", 0.0);
        gmps.put("tata capital", 10.0);
        gmps.put("tata motors", 20.0);
        gmps.put("ujin pharma", 5.0);

        int filled = IpoService.fillGmp(List.of(silver, eco, unknown, tata, known), gmps, "IPOWatch");

        assertThat(filled).isEqualTo(2);
        assertThat(silver.getGmp()).isEqualTo(6.0);
        assertThat(silver.getGmpPct()).isEqualTo(8.3);
        assertThat(silver.getGmpSource()).isEqualTo("IPOWatch");
        assertThat(eco.getGmp()).isEqualTo(0.0);
        assertThat(eco.getGmpPct()).isEqualTo(0.0);
        assertThat(unknown.getGmp()).isNull();
        assertThat(tata.getGmp()).as("two candidates: no guess").isNull();
        assertThat(known.getGmp()).as("the main source's own GMP is kept").isEqualTo(4.0);
        assertThat(known.getGmpSource()).isNull();
    }

    private static IpoItem ipo(String company, double price) {
        IpoItem i = new IpoItem();
        i.setCompany(company);
        i.setPriceMin(price);
        i.setPriceMax(price);
        return i;
    }
}
