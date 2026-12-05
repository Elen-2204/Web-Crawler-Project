package crawler;

import crawler.core.Crawler;
import crawler.core.CrawlerOptions;
import crawler.verify.FetchLogVerifier;
import crawler.web.FakeWeb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** "Naive mode: plain if (!visited.contains(url)) visited.add(url) -> duplicates." */
class NaiveModeTest {

    /** Many threads finishing pages at the same moment, with lots of links in common. */
    private static FakeWeb crowdedWeb(long seed) {
        return FakeWeb.config().seed(seed).hosts(4).pages(400).links(6, 12).noFailures()
                .delayMs(1, 5).build();
    }

    private static FetchLogVerifier.Report run(FakeWeb web, CrawlerOptions o) throws InterruptedException {
        web.reset();
        TestSupport.crawl(new Crawler(web, o), web.homePages(), 0, -1, 32, 60_000);
        return TestSupport.verify(web, null, o);
    }

    @Test
    @DisplayName("naive contains-then-add fetches some pages twice; putIfAbsent never does")
    void naiveCheckProducesDuplicates() throws InterruptedException {
        CrawlerOptions safe = CrawlerOptions.defaults().withPolitenessMs(0).withMaxPerHost(32);
        CrawlerOptions naive = safe.withNaiveVisitedCheck(true);

        int naiveDuplicates = 0;
        for (long seed = 1; seed <= 3 && naiveDuplicates == 0; seed++) {   // a race: retry a couple of times
            FakeWeb web = crowdedWeb(seed);
            FetchLogVerifier.Report safeReport = run(web, safe);
            assertTrue(safeReport.duplicateUrls().isEmpty(), "safe mode fetched duplicates: " + safeReport);
            naiveDuplicates = run(web, naive).duplicateUrls().size();
        }
        System.out.println("naive mode: " + naiveDuplicates + " URL(s) fetched more than once");
        assertTrue(naiveDuplicates > 0, "expected the naive check to produce duplicate fetches");
    }
}
