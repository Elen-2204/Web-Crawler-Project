package crawler;

import crawler.core.CrawlResult;
import crawler.core.Crawler;
import crawler.core.CrawlerOptions;
import crawler.verify.FetchLogVerifier;
import crawler.web.FakeWeb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** "Exact stop" and "exact finish". */
class LimitsAndTerminationTest {

    @Test
    @DisplayName("maxPages = 1000 fetches exactly 1000 pages (64 threads)")
    void exactStopAtMaxPages() throws InterruptedException {
        FakeWeb web = FakeWeb.config().seed(42).build();            // the full default web: ~3000 pages
        CrawlerOptions o = CrawlerOptions.defaults();
        CrawlResult r = TestSupport.crawl(new Crawler(web, o), web.homePages(), 1000, -1, 64, 120_000);

        assertEquals(1000, r.pagesFetched(), "crawler result");
        assertEquals(1000, web.requestsPerUrl().size(), "distinct URLs in the server log");
        assertEquals(1000, r.stats().pagesStarted());
        assertTrue(r.maxPagesReached());
        assertEquals(CrawlResult.Status.COMPLETED, r.status());
        FetchLogVerifier.Report report = TestSupport.verify(web, null, o);
        assertTrue(report.ok(), report.toString());
    }

    @Test
    @DisplayName("maxPages is exact for small limits and any thread count")
    void exactStopSmallLimits() throws InterruptedException {
        FakeWeb web = TestSupport.smallWeb(9);
        for (int threads : new int[]{1, 4, 32}) {
            for (int max : new int[]{1, 7, 50}) {
                web.reset();
                CrawlResult r = TestSupport.crawl(new Crawler(web, TestSupport.fastRetries()),
                        List.of(web.homePage(0)), max, -1, threads, 30_000);
                assertEquals(max, r.pagesFetched(), "threads=" + threads + " maxPages=" + max);
                assertEquals(max, web.requestsPerUrl().size(), "threads=" + threads + " maxPages=" + max);
            }
        }
    }

    @Test
    @DisplayName("maxPages above the reachable count simply finds everything")
    void limitLargerThanWeb() throws InterruptedException {
        FakeWeb web = TestSupport.smallWeb(10);
        List<String> seeds = List.of(web.homePage(0));
        Map<String, Integer> truth = web.reachable(seeds, Integer.MAX_VALUE);
        CrawlResult r = TestSupport.crawl(new Crawler(web, TestSupport.fastRetries()), seeds,
                truth.size() + 100, -1, 16, 60_000);
        assertEquals(truth.keySet(), r.fetched());
        assertFalse(r.maxPagesReached());
    }

    @Test
    @DisplayName("termination stress: 300 tiny crawls, each ends exactly when all work is done")
    void terminationStress() throws InterruptedException {
        // Tiny, very fast webs with no politeness delay: workers finish pages at nearly the same instant,
        // which is exactly when a wrong "queue is empty -> done" check would end too early.
        Random rnd = new Random(123);
        CrawlerOptions o = CrawlerOptions.defaults().withPolitenessMs(0).withRetryBaseDelayMs(1).withFetchTimeoutMs(3);
        for (int run = 0; run < 300; run++) {
            FakeWeb web = FakeWeb.config().seed(run).hosts(1 + rnd.nextInt(5)).pages(5 + rnd.nextInt(60))
                    .delayMs(0, 2).build();
            List<String> seeds = List.of(web.homePage(0));
            int threads = 1 + rnd.nextInt(32);
            Map<String, Integer> truth = web.reachable(seeds, Integer.MAX_VALUE);

            CrawlResult r = TestSupport.crawl(new Crawler(web, o), seeds, 0, -1, threads, 10_000);  // never "never"

            assertEquals(truth.keySet(), r.fetched(), "run " + run + " with " + threads + " threads ended too early");
            assertEquals(0, r.stats().queueLength(), "run " + run);
            assertEquals(0, r.stats().inFlight(), "run " + run);
        }
    }

    @Test
    @DisplayName("edge cases: no seeds, invalid seed, 404 seed")
    void edgeCases() throws InterruptedException {
        FakeWeb web = TestSupport.smallWeb(1);
        Crawler crawler = new Crawler(web, TestSupport.fastRetries());

        CrawlResult empty = TestSupport.crawl(crawler, List.of(), 0, -1, 4, 5_000);
        assertEquals(0, empty.pagesFetched());

        CrawlResult invalid = TestSupport.crawl(crawler, List.of("not a url", "mailto:x@y.z"), 0, -1, 4, 5_000);
        assertEquals(0, invalid.pagesFetched());

        CrawlResult missing = TestSupport.crawl(crawler, List.of("http://site00.test/missing/page"), 0, -1, 4, 5_000);
        assertEquals(1, missing.pagesFetched());
        assertEquals(1, missing.failed().size());
        assertEquals(1, web.requestsPerUrl().get("http://site00.test/missing/page"), "404 is not retried");
    }
}
