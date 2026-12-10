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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The single-global-lock baseline must be just as correct as our design; only
 * its speed may differ.
 */
class GlobalLockTest {

    @Test
    @DisplayName("single-global-lock version finds exactly the reachable set, each URL once, politely")
    void globalLockIsCorrect() throws InterruptedException {
        FakeWeb web = TestSupport.smallWeb(7);
        List<String> seeds = List.of(web.homePage(0), web.homePage(5));
        Map<String, Integer> truth = web.reachable(seeds, Integer.MAX_VALUE);
        CrawlerOptions o = TestSupport.fastRetries().withGlobalLock(true);

        CrawlResult r = TestSupport.crawl(new Crawler(web, o), seeds, 0, -1, 32, 60_000);

        FetchLogVerifier.Report report = TestSupport.verify(web, truth, o);
        assertTrue(report.ok(), report.toString());
        assertEquals(truth.keySet(), r.fetched());
        assertEquals(CrawlResult.Status.COMPLETED, r.status());
    }

    @Test
    @DisplayName("single-global-lock version stops at exactly maxPages")
    void globalLockExactStop() throws InterruptedException {
        FakeWeb web = TestSupport.smallWeb(9);
        CrawlerOptions o = TestSupport.fastRetries().withGlobalLock(true);
        CrawlResult r = TestSupport.crawl(new Crawler(web, o), List.of(web.homePage(0)), 50, -1, 32, 30_000);
        assertEquals(50, r.pagesFetched());
        assertEquals(50, web.requestsPerUrl().size());
    }
}
