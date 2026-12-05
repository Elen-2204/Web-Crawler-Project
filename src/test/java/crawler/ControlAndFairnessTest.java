package crawler;

import crawler.core.CrawlResult;
import crawler.core.CrawlStats;
import crawler.core.Crawler;
import crawler.core.CrawlerOptions;
import crawler.web.FakeWeb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** pause() / resume() / stop() / stats(), and fairness between hosts. */
class ControlAndFairnessTest {

    @Test
    @DisplayName("pause stops new fetches, resume continues, stop ends the crawl early")
    void pauseResumeStop() throws InterruptedException {
        FakeWeb web = FakeWeb.config().seed(8).noFailures().build();     // no timeouts: fetches end within 300 ms
        Crawler crawler = new Crawler(web);
        TestSupport.Background run = new TestSupport.Background(crawler, web.homePages(), 0, -1, 16);

        TestSupport.waitUntil(() -> crawler.stats().pagesSucceeded() >= 50, 20_000, "50 pages");
        crawler.pause();
        TestSupport.waitUntil(() -> crawler.stats().inFlight() == 0, 2_000, "in-flight fetches to finish");
        int requestsWhenPaused = web.fetchLog().size();
        Thread.sleep(700);
        assertEquals(requestsWhenPaused, web.fetchLog().size(), "no request may start while paused");
        CrawlStats paused = crawler.stats();
        assertEquals("PAUSED", paused.state());
        assertTrue(paused.queueLength() > 0, "work should be waiting");

        crawler.resume();
        TestSupport.waitUntil(() -> web.fetchLog().size() > requestsWhenPaused + 20, 5_000, "crawl to continue");

        long stopNanos = System.nanoTime();
        crawler.stop();
        CrawlResult r = run.await(2_000);           // in-flight fetches (<= 300 ms) finish, then it returns
        assertEquals(CrawlResult.Status.STOPPED, r.status());
        assertEquals("STOPPED", crawler.stats().state());
        assertTrue(r.pagesFetched() < web.reachable(web.homePages(), Integer.MAX_VALUE).size());

        long lateStarts = web.fetchLog().stream()
                .filter(rec -> rec.startNanos() > stopNanos + 50_000_000L).count();
        assertEquals(0, lateStarts, "requests must not start after stop()");
        assertTrue(TestSupport.verify(web, null, CrawlerOptions.defaults()).ok());
    }

    @Test
    @DisplayName("stats() shows progress while running and a clean state at the end")
    void statsDuringAndAfter() throws InterruptedException {
        FakeWeb web = TestSupport.smallWeb(4);
        Crawler crawler = new Crawler(web, TestSupport.fastRetries());
        assertEquals("IDLE", crawler.stats().state());

        TestSupport.Background run = new TestSupport.Background(crawler, List.of(web.homePage(0)), 0, -1, 8);
        TestSupport.waitUntil(() -> crawler.stats().queueLength() > 0, 5_000, "queue to fill");
        CrawlStats mid = crawler.stats();
        assertEquals("RUNNING", mid.state());

        CrawlResult r = run.await(60_000);
        CrawlStats end = crawler.stats();
        assertEquals("FINISHED", end.state());
        assertEquals(0, end.queueLength());
        assertEquals(0, end.inFlight());
        assertEquals(r.pagesFetched(), end.pagesSucceeded() + end.pagesFailed());
        assertEquals(web.fetchLog().size(), end.requests());
        assertTrue(end.errors() > 0 && end.retries() > 0, "the test web has failures: " + end);
        assertTrue(end.pagesPerSecond() > 0);
    }

    @Test
    @DisplayName("fairness: small hosts are not starved by a host with many pages")
    void smallHostsNotStarved() throws InterruptedException {
        // site00 has 2000 pages and is discovered first. 15 small hosts have 10 pages each.
        int[] sizes = new int[16];
        sizes[0] = 2000;
        for (int i = 1; i < sizes.length; i++) sizes[i] = 10;
        FakeWeb web = FakeWeb.config().seed(6).hostSizes(sizes).crossHostLinkRate(0).noFailures()
                .delayMs(10, 60).build();
        Crawler crawler = new Crawler(web);
        List<String> seeds = web.homePages();               // giant host's home page comes first
        Map<String, Integer> truth = web.reachable(seeds, Integer.MAX_VALUE);
        long smallTotal = truth.keySet().stream().filter(u -> !u.contains("site00.test")).count();

        long start = System.nanoTime();
        TestSupport.Background run = new TestSupport.Background(crawler, seeds, 0, -1, 16);
        TestSupport.waitUntil(() -> web.requestsPerUrl().keySet().stream()
                .filter(u -> !u.contains("site00.test")).count() == smallTotal, 10_000, "all small hosts crawled");
        double smallDoneSec = (System.nanoTime() - start) / 1e9;
        crawler.stop();
        run.await(5_000);

        // first request time per host
        Map<String, Long> firstStart = new HashMap<>();
        for (FakeWeb.FetchRecord rec : web.fetchLog()) firstStart.putIfAbsent(rec.host(), rec.startNanos());
        List<Double> firstSec = new ArrayList<>();
        for (Long t : firstStart.values()) firstSec.add((t - start) / 1e9);
        double latestFirst = firstSec.stream().mapToDouble(Double::doubleValue).max().orElse(99);

        assertEquals(16, firstStart.size(), "every host must get requests");
        assertTrue(latestFirst < 1.0, "some host waited " + latestFirst + " s for its first request");
        // each small host needs ~1 s (10 pages at 10/s); a starving scheduler would take far longer
        assertTrue(smallDoneSec < 4.0, "small hosts finished only after " + smallDoneSec + " s");
        assertTrue(TestSupport.verify(web, null, CrawlerOptions.defaults()).ok());
    }
}
