package com.github.catvod.spider;

/** External DEX links host HTML APIs directly; no network and no bundled jsoup. */
public final class FreedeskHtmlFixture {
    public static String parse() {
        org.jsoup.nodes.Document document = org.jsoup.Jsoup.parse(
            "<html><title>Owned HTML</title><body><a class='video' href='/watch/1'>自有视频</a></body></html>",
            "https://example.invalid/");
        org.jsoup.select.Elements links = document.select("a.video");
        org.jsoup.nodes.Element link = links.first();
        return document.title() + "|" + links.size() + "|" + link.text() + "|" + link.absUrl("href");
    }
}
