package crawler;

import crawler.core.CrawlResult;
import crawler.core.Crawler;
import crawler.core.CrawlerOptions;
import crawler.verify.FetchLogVerifier;
import crawler.web.FakeWeb;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Shared helpers for the tests. */
final class TestSupport {

    private TestSupport() {
    }

    /**
     * A small web with every kind of trouble (flaky, dead, 404, timeouts, messy links),
     * with faster responses than the default so tests stay quick. Politeness stays 100 ms.
     */
    static FakeWeb smallWeb(long seed) {
        return FakeWeb.config().seed(seed).hosts(12).pages(300).hostSizeSkew(0.3)
                .delayMs(5, 40).build();
    }

    /** Project rules (2 per host, 100 ms gap, 3 retries) with shorter waits for faster tests. */
    static CrawlerOptions fastRetries() {
        return CrawlerOptions.defaults().withFetchTimeoutMs(200).withRetryBaseDelayMs(50);
    }

    /** Server-log check against all the project rules. */
    static FetchLogVerifier.Report verify(FakeWeb web, Map<String, Integer> expected, CrawlerOptions o) {
        return FetchLogVerifier.verify(web, expected, o.maxRetries(), o.maxPerHost(), o.politenessMs());
    }

    /** A crawl running in a background thread, so the test can pause/stop it. */
    static final class Background {
        final Thread thread;
        final AtomicReference<CrawlResult> result = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();

        Background(Crawler crawler, Collection<String> seeds, int maxPages, int maxDepth, int threads) {
            thread = new Thread(() -> {
                try {
                    result.set(crawler.crawl(seeds, maxPages, maxDepth, threads));
                } catch (Throwable t) {
                    error.set(t);
                }
            }, "test-crawl");
            thread.setDaemon(true);
            thread.start();
        }

        /** Waits for the crawl to end; fails the test if it does not end in time (= it never terminates). */
        CrawlResult await(long timeoutMs) throws InterruptedException {
            thread.join(timeoutMs);
            if (thread.isAlive()) fail("crawl did not finish within " + timeoutMs + " ms");
            if (error.get() != null) throw new AssertionError("crawl threw", error.get());
            return result.get();
        }
    }

    /** Runs a crawl with a hard time limit. */
    static CrawlResult crawl(Crawler crawler, Collection<String> seeds, int maxPages, int maxDepth,
                             int threads, long timeoutMs) throws InterruptedException {
        return new Background(crawler, seeds, maxPages, maxDepth, threads).await(timeoutMs);
    }

    /** Polls until the condition holds. */
    static void waitUntil(BooleanSupplier condition, long timeoutMs, String what) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for: " + what);
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean());
    }
}
