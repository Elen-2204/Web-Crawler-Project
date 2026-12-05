package crawler.web;

import java.util.function.LongConsumer;

/**
 * Something that can download a page. The crawler only talks to this interface,
 * so the same crawler works with {@link FakeWeb} (tests) or a real HTTP client (stretch goal).
 */
public interface Fetcher {

    /**
     * Downloads one URL. Blocks the calling thread for as long as the request takes.
     *
     * @param url       absolute URL to fetch
     * @param timeoutMs give up and throw a TIMEOUT {@link FetchException} after this many ms
     * @param onSend    called exactly once, at the moment the request actually goes out, with
     *                  {@link System#nanoTime()} of that moment. The crawler uses it to measure the
     *                  "100 ms between requests to the same host" rule from the real start time.
     *                  May be {@code null}.
     * @return the page and the links found on it (links may be relative or messy, as in real HTML)
     * @throws FetchException if the request failed; {@link FetchException#retryable()} tells
     *                        whether trying again could help
     */
    FetchResponse fetch(String url, long timeoutMs, LongConsumer onSend) throws FetchException;
}
