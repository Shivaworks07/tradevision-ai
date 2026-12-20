package com.tradevision.service;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class NewsServiceTest {

    private final NewsService service = new NewsService();
    private final NewsService.FeedSource feed = new NewsService.FeedSource("https://example.com/rss", "Example", "GLOBAL");

    private static String rss(String prolog, String title) {
        return prolog + "<rss><channel><item><title>" + title + "</title><link>https://example.com/a</link>"
            + "<description>Desc</description><pubDate>Sun, 20 Dec 2026 14:00:00 GMT</pubDate></item></channel></rss>";
    }

    @Test
    void utf8Feed_withNoDeclaredEncoding_keepsCurlyQuotes() throws Exception {
        // The live bug: "Senate confirms Trump’s CFPB choice" showed as "Trumpâ€™s".
        byte[] body = rss("", "Senate confirms Trump’s CFPB choice — ₹ and é").getBytes(StandardCharsets.UTF_8);
        var items = service.parseFeed(body, feed);
        assertThat(items).hasSize(1);
        assertThat(items.get(0).getTitle()).isEqualTo("Senate confirms Trump’s CFPB choice — ₹ and é");
    }

    @Test
    void feedDeclaringAnotherEncoding_isReadInThatEncoding() throws Exception {
        byte[] body = rss("<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>", "Café prices").getBytes(StandardCharsets.ISO_8859_1);
        assertThat(service.parseFeed(body, feed).get(0).getTitle()).isEqualTo("Café prices");
    }

    @Test
    void leadingByteOrderMarkOrWhitespace_isSkipped() throws Exception {
        byte[] xml = rss("", "Gold rises").getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[xml.length + 5];
        body[0] = (byte) 0xEF; body[1] = (byte) 0xBB; body[2] = (byte) 0xBF; body[3] = '\n'; body[4] = ' ';
        System.arraycopy(xml, 0, body, 5, xml.length);
        assertThat(service.parseFeed(body, feed).get(0).getTitle()).isEqualTo("Gold rises");
    }

    @Test
    void emptyOrNonXmlBody_givesNoItems() throws Exception {
        assertThat(service.parseFeed(null, feed)).isEmpty();
        assertThat(service.parseFeed("not xml".getBytes(StandardCharsets.UTF_8), feed)).isEmpty();
    }
}
