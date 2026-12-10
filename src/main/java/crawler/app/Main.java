package crawler.app;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import crawler.core.CrawlResult;
import crawler.core.Crawler;
import crawler.core.CrawlerOptions;
import crawler.verify.FetchLogVerifier;
import crawler.web.FakeWeb;

/**
 * Demo: crawls a generated FakeWeb, prints live stats every second, then checks
 * the server log.
 *
 * <pre>
 * Options (all optional):
 *   --threads N        worker threads                    (default 32)
 *   --max-pages N      stop after N distinct pages       (default: no limit)
 *   --max-depth N      follow links at most N deep       (default: no limit)
 *   --hosts N          hosts in the fake web             (default 40)
 *   --pages N          pages in the fake web             (default 3000)
 *   --seed N           random seed of the fake web       (default 42)
 *   --naive            use the buggy contains-then-add visited check
 *   --shallow-first    fetch shallow pages first within each host
 *   --demo-pause       pause for 2 s after 3 s, to show pause/resume
 *   --race-demo        a small, crowded web with fast pages and politeness OFF, so many workers
 *                      find the same links at the same moment. Use with --naive to show the
 *                      checker catching duplicate fetches; without --naive it shows 0 duplicates.
 * </pre>
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        int threads = 32;
        int maxPages = 0;
        int maxDepth = -1;
        int hosts = 40;
        int pages = 3000;
        long seed = 42;
        boolean naive = false;
        boolean shallowFirst = false;
        boolean demoPause = false;
        boolean raceDemo = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--threads" ->
                    threads = Integer.parseInt(args[++i]);
                case "--max-pages" ->
                    maxPages = Integer.parseInt(args[++i]);
                case "--max-depth" ->
                    maxDepth = Integer.parseInt(args[++i]);
                case "--hosts" ->
                    hosts = Integer.parseInt(args[++i]);
                case "--pages" ->
                    pages = Integer.parseInt(args[++i]);
                case "--seed" ->
                    seed = Long.parseLong(args[++i]);
                case "--naive" ->
                    naive = true;
                case "--shallow-first" ->
                    shallowFirst = true;
                case "--demo-pause" ->
                    demoPause = true;
                case "--race-demo" ->
                    raceDemo = true;
                default -> {
                    System.err.println("Unknown option: " + args[i]);
                    System.exit(2);
                }
            }
        }

        FakeWeb web;
        List<String> seeds;
        CrawlerOptions options = CrawlerOptions.defaults()
                .withNaiveVisitedCheck(naive)
                .withShallowFirst(shallowFirst);
        if (raceDemo) {
            // Same setup as NaiveModeTest: 4 hosts, many shared links, 1-5 ms pages, no politeness.
            // With politeness on, workers finish pages ~18 ms apart and almost never collide,
            // so the visited-set race would stay invisible.
            web = FakeWeb.config().seed(seed).hosts(4).pages(400).links(6, 12).noFailures().delayMs(1, 5).build();
            seeds = web.homePages();
            options = options.withPolitenessMs(0).withMaxPerHost(Math.max(2, threads));
            System.out.println("RACE DEMO: crowded web, politeness OFF" + (naive ? ", NAIVE visited check" : ", atomic visited check"));
        } else {
            web = FakeWeb.config().seed(seed).hosts(hosts).pages(pages).build();
            seeds = List.of(web.homePage(0), web.homePage(1), web.homePage(2));
        }
        Crawler crawler = new Crawler(web, options);

        System.out.printf("FakeWeb: %d pages on %d hosts. Crawling from %s with %d threads%s%s%n%n",
                web.pageCount(), web.hosts().size(), seeds, threads,
                maxPages > 0 ? ", maxPages=" + maxPages : "",
                maxDepth >= 0 ? ", maxDepth=" + maxDepth : "");

        // run the crawl in the background so this thread can print stats and drive pause/resume
        AtomicReference<CrawlResult> result = new AtomicReference<>();
        int t = threads, mp = maxPages, md = maxDepth;
        Thread crawl = new Thread(() -> result.set(crawler.crawl(seeds, mp, md, t)), "crawl");
        crawl.start();

        long start = System.currentTimeMillis();
        boolean paused = false;
        boolean resumed = false;
        while (crawl.isAlive()) {
            crawl.join(1000);
            long secs = (System.currentTimeMillis() - start) / 1000;
            if (demoPause && !paused && secs >= 3) {
                crawler.pause();
                paused = true;
                System.out.println("  >>> pause()");
            } else if (demoPause && paused && !resumed && secs >= 5) {
                crawler.resume();
                resumed = true;
                System.out.println("  >>> resume()");
            }
            System.out.println(crawler.stats());
        }

        CrawlResult r = result.get();
        System.out.printf("%nCrawl %s: %d pages fetched (%d ok, %d failed)%s%n", r.status(), r.pagesFetched(),
                r.succeeded().size(), r.failed().size(), r.maxPagesReached() ? ", maxPages reached" : "");
        System.out.println(r.stats());

        // Check the crawl against the server's own log.
        Map<String, Integer> truth = maxPages > 0 ? null : web.reachable(seeds, md < 0 ? Integer.MAX_VALUE : md);
        if (truth != null) {
            System.out.printf("%nFakeWeb says %d URLs are reachable from the seeds.%n", truth.size());
        }
        System.out.println("\nServer log check:");
        System.out.println(FetchLogVerifier.verify(web, truth, options.maxRetries(), options.maxPerHost(),
                options.politenessMs()));
    }
}
