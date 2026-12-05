package crawler;

import crawler.core.CrawlResult;
import crawler.core.Crawler;
import crawler.core.CrawlerOptions;
import crawler.verify.FetchLogVerifier;
import crawler.web.FakeWeb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** "FakeWeb knows the true set of reachable pages: the crawler must find all of them." */
class CompletenessTest {

    private static final int NO_LIMIT = -1;

    private CrawlResult crawlAndCheck(FakeWeb web, List<String> seeds, int maxDepth, int threads,
                                      CrawlerOptions options) throws InterruptedException {
        web.reset();
        Map<String, Integer> truth = web.reachable(seeds, maxDepth < 0 ? Integer.MAX_VALUE : maxDepth);
        CrawlResult result = TestSupport.crawl(new Crawler(web, options), seeds, 0, maxDepth, threads, 60_000);

        FetchLogVerifier.Report report = TestSupport.verify(web, truth, options);
        assertTrue(report.ok(), "server log check failed with " + threads + " thread(s):\n" + report);
        assertEquals(CrawlResult.Status.COMPLETED, result.status());
        assertEquals(truth.keySet(), result.fetched(), "crawler's own result differs from the truth");
        return result;
    }

    @Test
    @DisplayName("1 thread and 32 threads find exactly the reachable set, each URL once")
    void sameSetWithOneAndManyThreads() throws InterruptedException {
        FakeWeb web = TestSupport.smallWeb(7);
        List<String> seeds = List.of(web.homePage(0), web.homePage(5));
        CrawlerOptions o = TestSupport.fastRetries();

        CrawlResult one = crawlAndCheck(web, seeds, NO_LIMIT, 1, o);
        CrawlResult many = crawlAndCheck(web, seeds, NO_LIMIT, 32, o);

        assertEquals(one.succeeded(), many.succeeded());
        assertEquals(one.failed().keySet(), many.failed().keySet());
        assertTrue(one.pagesFetched() > 200, "the test web should be reasonably big");
    }

    @Test
    @DisplayName("with a depth limit, 1 thread and 32 threads still find the same set")
    void depthLimitGivesSameSet() throws InterruptedException {
        FakeWeb web = TestSupport.smallWeb(11);
        List<String> seeds = List.of(web.homePage(0));
        CrawlerOptions o = TestSupport.fastRetries();

        for (int depth : new int[]{0, 1, 3}) {
            CrawlResult one = crawlAndCheck(web, seeds, depth, 1, o);
            CrawlResult many = crawlAndCheck(web, seeds, depth, 32, o);
            assertEquals(one.fetched(), many.fetched(), "maxDepth=" + depth);
        }
    }

    @Test
    @DisplayName("shallow-first mode (stretch goal) finds the same set")
    void shallowFirstSameSet() throws InterruptedException {
        FakeWeb web = TestSupport.smallWeb(13);
        crawlAndCheck(web, List.of(web.homePage(0)), NO_LIMIT, 16, TestSupport.fastRetries().withShallowFirst(true));
    }

    @Test
    @DisplayName("failed fetches are retried exactly as needed, then given up")
    void retriesExactly() throws InterruptedException {
        FakeWeb web = FakeWeb.config().seed(3).hosts(8).pages(200).delayMs(5, 30)
                .flakyPageRate(0.2).deadPageRate(0.1).missingLinkRate(0.05).build();
        List<String> seeds = List.of(web.homePage(0));
        CrawlerOptions o = TestSupport.fastRetries();
        CrawlResult result = crawlAndCheck(web, seeds, NO_LIMIT, 16, o);

        int flakyRecovered = 0;
        int gaveUp = 0;
        for (Map.Entry<String, Integer> e : web.requestsPerUrl().entrySet()) {
            int expected = web.expectedAttempts(e.getKey(), o.maxRetries());
            assertEquals(expected, e.getValue(), "requests for " + e.getKey());
            if (expected > 1 && result.succeeded().contains(e.getKey())) flakyRecovered++;
            if (expected == 1 + o.maxRetries() && result.failed().containsKey(e.getKey())) gaveUp++;
        }
        assertTrue(flakyRecovered > 0, "some flaky pages should have recovered after retrying");
        assertTrue(gaveUp > 0, "some dead pages should have been given up after 3 retries");
    }

    @Test
    @DisplayName("retries wait longer each time (growing back-off)")
    void retryDelaysGrow() throws InterruptedException {
        FakeWeb web = FakeWeb.config().seed(5).hosts(4).pages(80).delayMs(5, 20)
                .deadPageRate(0.15).timeoutShare(0).build();
        CrawlerOptions o = TestSupport.fastRetries();      // 50, 100, 200 ms
        crawlAndCheck(web, List.of(web.homePage(0)), NO_LIMIT, 8, o);

        // group the log by URL and look at pages that were tried 4 times
        Map<String, List<FakeWeb.FetchRecord>> byUrl = new HashMap<>();
        for (FakeWeb.FetchRecord r : web.fetchLog()) byUrl.computeIfAbsent(r.url(), k -> new ArrayList<>()).add(r);
        int checked = 0;
        for (List<FakeWeb.FetchRecord> tries : byUrl.values()) {
            if (tries.size() != 4) continue;
            for (int i = 1; i < tries.size(); i++) {
                double waitMs = (tries.get(i).startNanos() - tries.get(i - 1).endNanos()) / 1e6;
                long required = o.retryDelayMs(i);
                assertTrue(waitMs >= required - 1, "retry " + i + " waited only " + waitMs + " ms, need " + required);
            }
            checked++;
        }
        assertTrue(checked > 0, "expected some pages that needed all retries");
    }

    @Test
    @DisplayName("messy links (relative, #fragment, upper case, :80) never cause double fetches")
    void normalizationPreventsDuplicates() throws InterruptedException {
        FakeWeb web = FakeWeb.config().seed(21).hosts(6).pages(150).delayMs(2, 15)
                .messyLinkRate(1.0).noFailures().build();
        CrawlResult r = crawlAndCheck(web, List.of(web.homePage(0)), NO_LIMIT, 16, TestSupport.fastRetries());
        assertTrue(r.failed().isEmpty());
        Set<String> fetched = r.fetched();
        assertFalse(fetched.stream().anyMatch(u -> u.contains("#") || u.contains(":80") || u.contains("..")),
                "only normalized URLs should be recorded");
    }
}
