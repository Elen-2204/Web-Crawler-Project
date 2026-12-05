package crawler;

import crawler.core.UrlNormalizer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class UrlNormalizerTest {

    private static final String BASE = "http://site01.test/page/3";

    @Test
    @DisplayName("different spellings of the same page become one URL")
    void sameUrlManySpellings() {
        String expected = "http://site01.test/page/5";
        assertEquals(expected, UrlNormalizer.normalize("http://site01.test/page/5"));
        assertEquals(expected, UrlNormalizer.normalize("HTTP://SITE01.Test/page/5"));
        assertEquals(expected, UrlNormalizer.normalize("http://site01.test:80/page/5"));
        assertEquals(expected, UrlNormalizer.normalize("http://site01.test/page/5#section-2"));
        assertEquals(expected, UrlNormalizer.normalize("http://site01.test/page/../page/./5"));
        assertEquals(expected, UrlNormalizer.normalize("  http://site01.test/page/5  "));
    }

    @Test
    @DisplayName("relative links are resolved against the page they were found on")
    void relativeLinks() {
        assertEquals("http://site01.test/page/5", UrlNormalizer.normalize(BASE, "./5"));
        assertEquals("http://site01.test/page/5", UrlNormalizer.normalize(BASE, "5"));
        assertEquals("http://site01.test/page/5", UrlNormalizer.normalize(BASE, "../page/5"));
        assertEquals("http://site01.test/page/5", UrlNormalizer.normalize(BASE, "/page/5"));
        assertEquals("http://site01.test/", UrlNormalizer.normalize(BASE, "/"));
        assertEquals("http://site02.test/page/1", UrlNormalizer.normalize(BASE, "//site02.test/page/1"));
        assertEquals("http://site01.test/page/3", UrlNormalizer.normalize(BASE, "#top"));
    }

    @Test
    @DisplayName("empty path becomes / and the query string is kept")
    void pathAndQuery() {
        assertEquals("http://site01.test/", UrlNormalizer.normalize("http://site01.test"));
        assertEquals("http://site01.test/?q=1", UrlNormalizer.normalize("http://site01.test?q=1"));
        assertEquals("http://site01.test/a?x=1&y=2", UrlNormalizer.normalize("http://site01.test/a?x=1&y=2#f"));
        assertEquals("http://site01.test/", UrlNormalizer.normalize("http://site01.test/../.."));
    }

    @Test
    @DisplayName("only default ports are dropped")
    void ports() {
        assertEquals("https://site01.test/", UrlNormalizer.normalize("https://site01.test:443/"));
        assertEquals("http://site01.test:8080/", UrlNormalizer.normalize("http://site01.test:8080/"));
        assertEquals("https://site01.test:80/", UrlNormalizer.normalize("https://site01.test:80/"));
    }

    @Test
    @DisplayName("non-web and broken links are rejected")
    void rejected() {
        assertNull(UrlNormalizer.normalize(BASE, "mailto:someone@site01.test"));
        assertNull(UrlNormalizer.normalize(BASE, "javascript:void(0)"));
        assertNull(UrlNormalizer.normalize("ftp://site01.test/file"));
        assertNull(UrlNormalizer.normalize("not a url"));
        assertNull(UrlNormalizer.normalize("/page/5"));          // relative with no base
        assertNull(UrlNormalizer.normalize(BASE, ""));
        assertNull(UrlNormalizer.normalize(BASE, null));
    }

    @Test
    @DisplayName("hostOf extracts the host")
    void hostOf() {
        assertEquals("site01.test", UrlNormalizer.hostOf("http://site01.test/page/5"));
        assertEquals("site01.test", UrlNormalizer.hostOf("http://site01.test:8080/"));
        assertEquals("site01.test", UrlNormalizer.hostOf("http://site01.test/"));
    }
}
