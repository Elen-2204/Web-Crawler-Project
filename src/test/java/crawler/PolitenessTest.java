package crawler;

import crawler.core.CrawlResult;
import crawler.core.Crawler;
import crawler.core.CrawlerOptions;
import crawler.verify.FetchLogVerifier;
import crawler.web.FakeWeb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** "No moment with 3 requests to one host; gaps >= 100 ms; a slow host must not freeze the workers." */
class PolitenessTest {

    @Test
    @DisplayName("never more than 2 requests at once to one host, and >= 100 ms between request starts")
    void perHostLimits() throws InterruptedException {
        // Few hosts, slow pages and many threads: the crawler is tempted to hammer each host.
        FakeWeb web = FakeWeb.config().seed(1).hosts(3).pages(300).delayMs(150, 300).build();
        CrawlerOptions o = CrawlerOptions.defaults();
        CrawlResult r = TestSupport.crawl(new Crawler(web, o), web.homePages(), 120, -1, 32, 60_000);

        FetchLogVerifier.Report report = TestSupport.verify(web, null, o);
        assertTrue(report.ok(), report.toString());
        assertEquals(120, r.pagesFetched());
        assertTrue(report.maxConcurrentPerHost() <= 2);
        assertTrue(report.minGapMs() >= 100.0, "min gap " + report.minGapMs());
        // With 150-300 ms responses and 100 ms gaps, 2 parallel requests per host really happen:
        // the limit is being used, not just accidentally respected.
        assertEquals(2, report.maxConcurrentPerHost());
    }

    @Test
    @DisplayName("a slow host does not freeze the other hosts")
    void slowHostDoesNotBlockOthers() throws InterruptedException {
        // site00 answers in ~0.8 s, the 4 other hosts in 5-20 ms. Hosts don't link to each other.
        FakeWeb web = FakeWeb.config().seed(2).hostSizes(15, 30, 30, 30, 30)
                .crossHostLinkRate(0).noFailures().delayMs(5, 20).slowHosts(1, 750, 850).build();
        CrawlerOptions o = CrawlerOptions.defaults();
        long start = System.nanoTime();
        TestSupport.crawl(new Crawler(web, o), web.homePages(), 0, -1, 8, 60_000);

        long lastFastEnd = 0;
        long lastSlowEnd = 0;
        Set<String> fastPages = new HashSet<>();
        for (FakeWeb.FetchRecord rec : web.fetchLog()) {
            if (rec.host().equals("site00.test")) lastSlowEnd = Math.max(lastSlowEnd, rec.endNanos());
            else {
                lastFastEnd = Math.max(lastFastEnd, rec.endNanos());
                fastPages.add(rec.url());
            }
        }
        double fastDoneSec = (lastFastEnd - start) / 1e9;
        double slowDoneSec = (lastSlowEnd - start) / 1e9;
        // Fast hosts need ~3 s (30 pages each at 10 per second, in parallel).
        // If workers got stuck behind the slow host, they would finish together with it (~6 s).
        assertTrue(fastDoneSec < 4.5, "fast hosts finished only after " + fastDoneSec + " s");
        assertTrue(slowDoneSec > fastDoneSec + 1, "slow host should still be working: " + slowDoneSec + " s");
        assertTrue(web.maxConcurrentRequests("site00.test") <= 2, "slow host may take at most 2 workers");
        assertTrue(fastPages.size() >= 100);
        assertTrue(TestSupport.verify(web, null, o).ok());
    }

    @Test
    @DisplayName("with few hosts, politeness caps the speed: ~10 pages/s per host, whatever the thread count")
    void politenessCapsThroughput() throws InterruptedException {
        FakeWeb web = FakeWeb.config().seed(4).hosts(2).pages(400).noFailures().delayMs(10, 50).build();
        CrawlerOptions o = CrawlerOptions.defaults();
        CrawlResult r = TestSupport.crawl(new Crawler(web, o), List.of(web.homePage(0), web.homePage(1)),
                100, -1, 64, 60_000);
        double pagesPerSec = r.stats().pagesPerSecond();
        // 2 hosts x (1 request per 100 ms) = 20 pages/s at most, even with 64 threads.
        assertTrue(pagesPerSec <= 21.0, "pages/s " + pagesPerSec + " exceeds the politeness cap of 20");
        assertTrue(pagesPerSec >= 12.0, "pages/s " + pagesPerSec + " is far below the cap: workers are idling");
    }
}
