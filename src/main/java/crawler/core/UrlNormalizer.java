package crawler.core;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * Turns every spelling of a URL into one canonical string, so "visited" checks compare like with like.
 *
 * <pre>
 *   HTTP://Site01.TEST:80/page/../page/5#top   ->  http://site01.test/page/5
 *   ./5   (found on http://site01.test/page/3) ->  http://site01.test/page/5
 *   http://site01.test                         ->  http://site01.test/
 * </pre>
 *
 * Rules: resolve relative links against the page they were found on; lower-case scheme and host;
 * drop default ports (80 for http, 443 for https); remove "." and ".." path segments; empty path
 * becomes "/"; drop the "#fragment" (it never reaches the server); keep the query string.
 * Non-web links (mailto:, javascript:, ftp:) are rejected.
 */
public final class UrlNormalizer {

    private UrlNormalizer() {
    }

    /** Normalizes an absolute URL. Returns {@code null} if it is not a crawlable http(s) URL. */
    public static String normalize(String url) {
        return normalize(null, url);
    }

    /**
     * Resolves {@code link} against {@code baseUrl} (the page it was found on) and normalizes it.
     * Returns {@code null} if the result is not a crawlable http(s) URL.
     */
    public static String normalize(String baseUrl, String link) {
        if (link == null) return null;
        String s = link.strip();
        if (s.isEmpty()) return null;
        try {
            URI uri = new URI(s);
            if (baseUrl != null) uri = new URI(baseUrl).resolve(uri);

            String scheme = uri.getScheme();
            if (scheme == null) return null;
            scheme = scheme.toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return null;

            String host = uri.getHost();
            if (host == null || host.isEmpty()) return null;
            host = host.toLowerCase(Locale.ROOT);
            if (host.endsWith(".")) host = host.substring(0, host.length() - 1);

            int port = uri.getPort();
            boolean defaultPort = port == -1
                    || (port == 80 && scheme.equals("http"))
                    || (port == 443 && scheme.equals("https"));

            String path = uri.normalize().getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            while (path.startsWith("/../")) path = path.substring(3);     // can't go above the root
            if (path.equals("/..")) path = "/";

            String query = uri.getRawQuery();

            StringBuilder sb = new StringBuilder(scheme).append("://").append(host);
            if (!defaultPort) sb.append(':').append(port);
            sb.append(path);
            if (query != null && !query.isEmpty()) sb.append('?').append(query);
            return sb.toString();
        } catch (URISyntaxException | IllegalArgumentException e) {
            return null;
        }
    }

    /** The host of an already-normalized URL ("http://site01.test/page/5" -> "site01.test"). */
    public static String hostOf(String normalizedUrl) {
        int start = normalizedUrl.indexOf("://") + 3;
        int end = start;
        while (end < normalizedUrl.length()) {
            char c = normalizedUrl.charAt(end);
            if (c == '/' || c == ':') break;
            end++;
        }
        return normalizedUrl.substring(start, end);
    }
}
