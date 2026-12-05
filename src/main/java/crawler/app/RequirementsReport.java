package crawler.app;

import crawler.core.CrawlResult;
import crawler.core.CrawlStats;
import crawler.core.Crawler;
import crawler.core.CrawlerOptions;
import crawler.verify.FetchLogVerifier;
import crawler.web.FakeWeb;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.ref.Reference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Measures every functional and non-functional requirement on <b>this</b> machine and writes
 * {@code requirements-report.md}: the machine's processor / cores / architecture / RAM, then one table
 * row per requirement with its target, the measured value and PASS / FAIL.
 *
 * <p>Every correctness number comes from the {@link FakeWeb} server log (via {@link FetchLogVerifier}),
 * never from the crawler's own counters, so the crawler cannot grade its own homework.
 *
 * <pre>
 *   mvn -q compile exec:java -Dexec.mainClass=crawler.app.RequirementsReport
 * </pre>
 * Takes about 5 minutes: the fake network really waits 10-300 ms per page. Close other heavy programs
 * first. Optional argument: output file name (default {@code requirements-report.md}).
 */
public final class RequirementsReport {

    private record Row(String id, String category, String requirement, String target, String measured,
                       boolean pass) {
    }

    private record Machine(String cpu, String cores, String arch, String ram, String os, String java,
                           String maxHeap) {
    }

    private static final CrawlerOptions RULES = CrawlerOptions.defaults();
    /** Same rules (2 per host, 100 ms gap, 3 retries) with shorter retry waits, as in the unit tests. */
    private static final CrawlerOptions FAST = RULES.withFetchTimeoutMs(200).withRetryBaseDelayMs(50);
    private static final int STEPS = 13;

    private final List<Row> rows = new ArrayList<>();
    private final List<String> benchmark = new ArrayList<>();
    private final List<String> notes = new ArrayList<>();
    private int step;

    // totals over every crawl whose server log was checked
    private int crawlsChecked;
    private long requestsChecked;
    private int violations;
    private final List<String> violationExamples = new ArrayList<>();

    private double fullCrawlFinishLatencyMs;

    public static void main(String[] args) throws Exception {
        Path out = Path.of(args.length > 0 ? args[0] : "requirements-report.md");
        new RequirementsReport().run(out);
    }

    private void run(Path out) throws Exception {
        long t0 = System.nanoTime();
        Machine m = detectMachine();
        System.out.println("Web Crawler: requirements measurement");
        System.out.println("  Processor    : " + m.cpu());
        System.out.println("  Cores        : " + m.cores());
        System.out.println("  Architecture : " + m.arch());
        System.out.println("  RAM          : " + m.ram());
        System.out.println("  OS / Java    : " + m.os() + " / " + m.java());
        System.out.println("This takes about 5 minutes (the fake network really waits).\n");

        fullCrawl();
        sameResultAnyThreadCount();
        normalization();
        retryBackoff();
        exactStop();
        exactFinish();
        pauseResumeStop();
        fairness();
        naiveMode();
        slowHostIsolation();
        scalability();
        engineOverheadAndMemory();
        reliabilityTotals();

        double minutes = (System.nanoTime() - t0) / 60e9;
        rows.sort(Comparator.comparing((Row r) -> r.id().startsWith("NFR"))
                .thenComparingInt(r -> Integer.parseInt(r.id().substring(r.id().indexOf('-') + 1))));
        printConsole(minutes);
        Files.writeString(out, markdown(m, minutes), StandardCharsets.UTF_8);
        System.out.println("\nReport written to " + out.toAbsolutePath());
    }

    // ================================================================================== measurements

    /** FR-1, FR-2, FR-6, FR-8, FR-9, FR-15, NFR-11 and part of NFR-8: one realistic full crawl. */
    private void fullCrawl() {
        progress("full crawl of the default FakeWeb (3,000 pages, 40 hosts, 32 threads), about 1 minute");
        FakeWeb web = FakeWeb.config().seed(42).build();
        List<String> seeds = List.of(web.homePage(0), web.homePage(1), web.homePage(2));
        Map<String, Integer> truth = web.reachable(seeds, Integer.MAX_VALUE);
        int threads = 32;

        ThreadWatcher watcher = new ThreadWatcher("crawler-worker-");
        long start = System.nanoTime();
        CrawlResult r = new Crawler(web, RULES).crawl(seeds, 0, -1, threads);
        long returned = System.nanoTime();
        int peakWorkers = watcher.stop();
        int leftover = countThreads("crawler-worker-");

        FetchLogVerifier.Report rep = check(web, truth, RULES, "full crawl");
        List<FakeWeb.FetchRecord> log = web.fetchLog();
        long lastEnd = log.stream().mapToLong(FakeWeb.FetchRecord::endNanos).max().orElse(returned);
        fullCrawlFinishLatencyMs = (returned - lastEnd) / 1e6;

        Map<String, Integer> perUrl = web.requestsPerUrl();
        int exactAttempts = 0;
        int retried = 0;
        for (Map.Entry<String, Integer> e : perUrl.entrySet()) {
            if (e.getValue() == web.expectedAttempts(e.getKey(), RULES.maxRetries())) exactAttempts++;
            if (e.getValue() > 1) retried++;
        }
        CrawlStats s = r.stats();
        boolean statsMatch = s.requests() == log.size()
                && s.pagesSucceeded() + s.pagesFailed() == rep.distinctUrls()
                && s.queueLength() == 0 && s.inFlight() == 0;

        add("FR-1", "Completeness", "Visits every page reachable from the seed pages",
                "100 % of FakeWeb's true reachable set; 0 missing, 0 extra",
                f("%,d / %,d URLs; %d missing, %d extra", rep.distinctUrls() - rep.unexpected().size(),
                        truth.size(), rep.missing().size(), rep.unexpected().size()),
                rep.missing().isEmpty() && rep.unexpected().isEmpty());
        add("FR-2", "No duplicates", "Each URL is fetched exactly once (retries of failures aside)",
                "0 URLs requested more than 1 + needed retries",
                f("%d of %,d URLs (%,d requests checked)", rep.duplicateUrls().size(), rep.distinctUrls(),
                        rep.totalRequests()),
                rep.duplicateUrls().isEmpty());
        add("FR-6", "Retries", "Timeouts and 5xx errors are retried up to 3 times, then given up; 404 is never retried",
                "requests per URL = 1 + needed retries, for 100 % of URLs",
                f("%,d / %,d URLs exact (%d retried, %d given up)", exactAttempts, perUrl.size(), retried,
                        r.failed().size()),
                exactAttempts == perUrl.size());
        add("FR-8", "Politeness", "At most 2 requests at the same time to one host",
                "max 2 at any moment",
                f("max %d (server's live counter, %,d requests)", rep.maxConcurrentPerHost(), rep.totalRequests()),
                rep.maxConcurrentPerHost() <= RULES.maxPerHost());
        add("FR-9", "Politeness", "At least 100 ms between two requests to the same host",
                "every gap >= 100 ms",
                f("smallest gap %.1f ms", rep.minGapMs()),
                rep.minGapMs() >= RULES.politenessMs());
        add("FR-15", "Monitoring", "stats() reports pages/s, queue length, in-flight fetches, errors, retries",
                "final stats agree with the server log",
                f("requests %,d = log %,d; queue 0, in flight 0; %.1f pages/s, %,d errors, %,d retries",
                        s.requests(), log.size(), s.pagesPerSecond(), s.errors(), s.retries()),
                statsMatch);
        add("NFR-11", "Resources", "Uses exactly the requested number of threads and leaves none behind",
                f("%d worker threads; 0 alive after crawl() returns", threads),
                f("%d at peak; %d alive after return", peakWorkers, leftover),
                peakWorkers == threads && leftover == 0);
        notes.add(f("Full crawl (FR-1): %,d URLs on %d hosts in %.1f s with %d threads, %,d requests including retries. "
                        + "It is slower than the benchmark because of retry waits and because the biggest hosts can only be "
                        + "fetched at 10 pages/s each at the end.",
                rep.distinctUrls(), web.hosts().size(), (returned - start) / 1e9, threads, rep.totalRequests()));
    }

    /** FR-3, FR-4. */
    private void sameResultAnyThreadCount() throws InterruptedException {
        progress("same result with 1 and 32 threads, with and without maxDepth");
        FakeWeb web = smallWeb(7);
        List<String> seeds = List.of(web.homePage(0), web.homePage(5));
        Map<String, Integer> truth = web.reachable(seeds, Integer.MAX_VALUE);
        web.reset();
        long a = System.nanoTime();
        CrawlResult one = new Crawler(web, FAST).crawl(seeds, 0, -1, 1);
        double oneSec = (System.nanoTime() - a) / 1e9;
        boolean oneOk = check(web, truth, FAST, "1 thread").ok();
        web.reset();
        a = System.nanoTime();
        CrawlResult many = new Crawler(web, FAST).crawl(seeds, 0, -1, 32);
        double manySec = (System.nanoTime() - a) / 1e9;
        boolean manyOk = check(web, truth, FAST, "32 threads").ok();
        boolean same = one.fetched().equals(many.fetched()) && one.fetched().equals(truth.keySet());

        FakeWeb dweb = smallWeb(11);
        List<String> dseeds = List.of(dweb.homePage(0));
        Map<String, Integer> dtruth = dweb.reachable(dseeds, 3);
        dweb.reset();
        CrawlResult d1 = new Crawler(dweb, FAST).crawl(dseeds, 0, 3, 1);
        FetchLogVerifier.Report d1rep = check(dweb, dtruth, FAST, "depth 3, 1 thread");
        dweb.reset();
        CrawlResult d32 = new Crawler(dweb, FAST).crawl(dseeds, 0, 3, 32);
        FetchLogVerifier.Report d32rep = check(dweb, dtruth, FAST, "depth 3, 32 threads");
        boolean dsame = d1.fetched().equals(d32.fetched()) && d1.fetched().equals(dtruth.keySet());

        add("FR-3", "Determinism", "The same pages are found whatever the number of threads",
                "1 thread and 32 threads fetch identical URL sets",
                f("identical: %d URLs (1 thread %.1f s, 32 threads %.1f s); with maxDepth 3 identical: %d URLs",
                        many.pagesFetched(), oneSec, manySec, d32.pagesFetched()),
                same && dsame && oneOk && manyOk);
        add("FR-4", "Limits", "Links are followed at most maxDepth steps from a seed",
                "maxDepth 3: fetched set = true set within depth 3",
                f("%d / %d URLs, %d beyond the depth limit, %d missing", d32.pagesFetched(), dtruth.size(),
                        d32rep.unexpected().size() + d1rep.unexpected().size(),
                        d32rep.missing().size() + d1rep.missing().size()),
                d1rep.ok() && d32rep.ok() && dsame);
    }

    /** FR-5. */
    private void normalization() {
        progress("URL normalization with 100 % messy links");
        FakeWeb web = FakeWeb.config().seed(21).hosts(6).pages(150).delayMs(2, 15)
                .messyLinkRate(1.0).noFailures().build();
        List<String> seeds = List.of(web.homePage(0));
        Map<String, Integer> truth = web.reachable(seeds, Integer.MAX_VALUE);
        CrawlResult r = new Crawler(web, FAST).crawl(seeds, 0, -1, 16);
        FetchLogVerifier.Report rep = check(web, truth, FAST, "messy links");
        boolean clean = r.fetched().stream().noneMatch(u -> u.contains("#") || u.contains(":80") || u.contains(".."));
        add("FR-5", "URL normalization", "Different spellings of one page (./5, #top, UPPER case, :80, ..) are one URL",
                "0 duplicate fetches when every link is written in a messy way",
                f("%d duplicates over %d URLs; all stored URLs normalized", rep.duplicateUrls().size(), rep.distinctUrls()),
                rep.ok() && clean);
    }

    /** FR-7. */
    private void retryBackoff() {
        progress("retry back-off delays (200 / 400 / 800 ms)");
        FakeWeb web = FakeWeb.config().seed(5).hosts(4).pages(80).delayMs(5, 20)
                .deadPageRate(0.15).timeoutShare(0).build();
        List<String> seeds = List.of(web.homePage(0));
        new Crawler(web, RULES).crawl(seeds, 0, -1, 8);
        check(web, web.reachable(seeds, Integer.MAX_VALUE), RULES, "back-off");
        Map<String, List<FakeWeb.FetchRecord>> byUrl = new HashMap<>();
        for (FakeWeb.FetchRecord rec : web.fetchLog()) byUrl.computeIfAbsent(rec.url(), k -> new ArrayList<>()).add(rec);
        double[] minWait = {Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE};
        int pages = 0;
        for (List<FakeWeb.FetchRecord> tries : byUrl.values()) {
            if (tries.size() != 1 + RULES.maxRetries()) continue;
            pages++;
            for (int i = 1; i < tries.size(); i++) {
                double w = (tries.get(i).startNanos() - tries.get(i - 1).endNanos()) / 1e6;
                minWait[i - 1] = Math.min(minWait[i - 1], w);
            }
        }
        boolean ok = pages > 0;
        for (int i = 0; i < 3; i++) ok &= minWait[i] >= RULES.retryDelayMs(i + 1);
        add("FR-7", "Retries", "Each retry waits longer than the previous one (exponential back-off)",
                "waits >= 200, 400, 800 ms",
                pages == 0 ? "no page needed 3 retries" :
                        f("shortest waits %.1f / %.1f / %.1f ms (%d pages retried 3 times)",
                                minWait[0], minWait[1], minWait[2], pages),
                ok);
    }

    /** FR-11. */
    private void exactStop() {
        progress("exact stop at maxPages");
        FakeWeb web = FakeWeb.config().seed(42).build();
        CrawlResult r = new Crawler(web, RULES).crawl(web.homePages(), 1000, -1, 64);
        int serverDistinct = web.requestsPerUrl().size();
        check(web, null, RULES, "maxPages 1000");

        FakeWeb small = smallWeb(9);
        int exact = 0;
        int combos = 0;
        for (int threads : new int[]{1, 4, 32}) {
            for (int max : new int[]{1, 7, 50}) {
                small.reset();
                CrawlResult rr = new Crawler(small, FAST).crawl(List.of(small.homePage(0)), max, -1, threads);
                combos++;
                if (rr.pagesFetched() == max && small.requestsPerUrl().size() == max) exact++;
                check(small, null, FAST, "maxPages " + max);
            }
        }
        add("FR-11", "Limits", "With maxPages = N the crawler fetches exactly N pages",
                "maxPages 1,000 with 64 threads -> exactly 1,000 distinct URLs",
                f("%,d (server log: %,d); small limits 1 / 7 / 50 x 1 / 4 / 32 threads: %d / %d exact",
                        r.pagesFetched(), serverDistinct, exact, combos),
                r.pagesFetched() == 1000 && serverDistinct == 1000 && exact == combos);
    }

    /** FR-12, NFR-8. */
    private void exactFinish() throws InterruptedException {
        progress("exact finish: 300 tiny crawls with random sizes and thread counts");
        Random rnd = new Random(123);
        CrawlerOptions o = RULES.withPolitenessMs(0).withRetryBaseDelayMs(1).withFetchTimeoutMs(3);
        int correct = 0;
        int early = 0;
        int hung = 0;
        double worstLatencyMs = 0;
        int runs = 300;
        for (int run = 0; run < runs; run++) {
            FakeWeb web = FakeWeb.config().seed(run).hosts(1 + rnd.nextInt(5)).pages(5 + rnd.nextInt(60))
                    .delayMs(0, 2).build();
            List<String> seeds = List.of(web.homePage(0));
            int threads = 1 + rnd.nextInt(32);
            Map<String, Integer> truth = web.reachable(seeds, Integer.MAX_VALUE);
            Crawler c = new Crawler(web, o);
            Background bg = new Background(c, seeds, 0, -1, threads);
            CrawlResult r = bg.await(10_000);
            if (r == null) {
                hung++;
                c.stop();
                bg.await(5_000);
                continue;
            }
            check(web, truth, o, "termination run " + run);
            boolean ok = r.fetched().equals(truth.keySet()) && r.stats().queueLength() == 0 && r.stats().inFlight() == 0;
            if (ok) correct++;
            else early++;
            long lastEnd = web.fetchLog().stream().mapToLong(FakeWeb.FetchRecord::endNanos).max().orElse(bg.returnedNanos);
            worstLatencyMs = Math.max(worstLatencyMs, (bg.returnedNanos - lastEnd) / 1e6);
        }
        add("FR-12", "Termination", "The crawl ends exactly when the queue is empty and no fetch is in progress",
                f("%d / %d random crawls end with every reachable page fetched; none hangs (10 s limit)", runs, runs),
                f("%d / %d correct, %d ended too early, %d hung", correct, runs, early, hung),
                correct == runs);
        add("NFR-8", "Responsiveness", "The end of the crawl is detected immediately",
                "crawl() returns <= 50 ms after the last fetch ends",
                f("%.1f ms (full crawl); worst of %d small crawls %.1f ms", fullCrawlFinishLatencyMs, runs, worstLatencyMs),
                fullCrawlFinishLatencyMs <= 50 && worstLatencyMs <= 50);
    }

    /** FR-13, FR-14, NFR-7. */
    private void pauseResumeStop() throws InterruptedException {
        progress("pause(), resume(), stop()");
        FakeWeb web = FakeWeb.config().seed(8).noFailures().build();   // no timeouts: a fetch lasts <= 300 ms
        Crawler c = new Crawler(web, RULES);
        Background bg = new Background(c, web.homePages(), 0, -1, 16);
        boolean ok = waitUntil(() -> c.stats().pagesSucceeded() >= 50, 20_000);

        long p0 = System.nanoTime();
        c.pause();
        ok &= waitUntil(() -> c.stats().inFlight() == 0, 2_000);
        double pauseMs = (System.nanoTime() - p0) / 1e6;
        int before = web.fetchLog().size();
        Thread.sleep(700);
        int duringPause = web.fetchLog().size() - before;
        CrawlStats paused = c.stats();

        c.resume();
        Thread.sleep(1_000);
        int afterResume = web.fetchLog().size() - before - duringPause;

        long s0 = System.nanoTime();
        c.stop();
        CrawlResult r = bg.await(5_000);
        double stopMs = r == null ? Double.NaN : (bg.returnedNanos - s0) / 1e6;
        long lateStarts = web.fetchLog().stream().filter(rec -> rec.startNanos() > s0 + 50_000_000L).count();
        check(web, null, RULES, "pause/stop");
        int reachable = web.reachable(web.homePages(), Integer.MAX_VALUE).size();

        add("FR-13", "Control", "pause() stops new fetches; resume() continues the crawl",
                "0 requests start while paused; requests continue after resume()",
                f("0 expected, %d started during a 700 ms pause (state %s, %d URLs waiting); +%d requests in 1 s after resume",
                        duringPause, paused.state(), paused.queueLength(), afterResume),
                ok && duringPause == 0 && "PAUSED".equals(paused.state()) && afterResume > 0);
        add("FR-14", "Control", "stop() ends the crawl early",
                "crawl() returns with status STOPPED; no new requests after stop()",
                r == null ? "crawl did not return" :
                        f("status %s after %,d of %,d pages; %d requests started after stop()",
                                r.status(), r.pagesFetched(), reachable, lateStarts),
                r != null && r.status() == CrawlResult.Status.STOPPED && lateStarts == 0);
        add("NFR-7", "Responsiveness", "pause() and stop() take effect within one fetch",
                "pause: 0 in flight within 300 ms; stop: crawl() returns within 350 ms",
                f("pause %.0f ms; stop %.0f ms", pauseMs, stopMs),
                ok && pauseMs <= 300 && stopMs <= 350);
    }

    /** FR-10, NFR-6. */
    private void fairness() throws InterruptedException {
        progress("fairness: one host with 2,000 pages and 15 hosts with 10 pages");
        int[] sizes = new int[16];
        sizes[0] = 2000;
        for (int i = 1; i < sizes.length; i++) sizes[i] = 10;
        FakeWeb web = FakeWeb.config().seed(6).hostSizes(sizes).crossHostLinkRate(0).noFailures()
                .delayMs(10, 60).build();
        List<String> seeds = web.homePages();               // the big host's home page comes first
        Map<String, Integer> truth = web.reachable(seeds, Integer.MAX_VALUE);
        long smallTotal = truth.keySet().stream().filter(u -> !u.contains("site00.test")).count();
        long bigTotal = truth.size() - smallTotal;
        Crawler c = new Crawler(web, RULES);
        long start = System.nanoTime();
        Background bg = new Background(c, seeds, 0, -1, 16);
        boolean done = waitUntil(() -> web.requestsPerUrl().keySet().stream()
                .filter(u -> !u.contains("site00.test")).count() == smallTotal, 15_000);
        double smallSec = (System.nanoTime() - start) / 1e9;
        long bigDone = web.requestsPerUrl().keySet().stream().filter(u -> u.contains("site00.test")).count();
        c.stop();
        bg.await(5_000);
        check(web, null, RULES, "fairness");

        Map<String, Long> firstStart = new HashMap<>();
        for (FakeWeb.FetchRecord rec : web.fetchLog()) firstStart.putIfAbsent(rec.host(), rec.startNanos());
        double latestFirst = firstStart.values().stream().mapToDouble(t -> (t - start) / 1e9).max().orElse(99);

        add("FR-10", "Fairness", "No host is starved: hosts take turns (round-robin)",
                "all 16 hosts get requests, the last one within 1 s, next to a 2,000-page host",
                f("%d / 16 hosts; the last host's first request after %.2f s", firstStart.size(), latestFirst),
                firstStart.size() == 16 && latestFirst <= 1.0);
        add("NFR-6", "Fairness", "Small hosts are not slowed down by a huge host",
                f("all %d small-host pages requested within 3 s (ideal ~1 s at 10 pages/s per host)", smallTotal),
                done ? f("%.1f s; by then the big host had been sent only %,d of its %,d pages", smallSec, bigDone, bigTotal)
                        : "timed out",
                done && smallSec <= 3.0);
    }

    /** FR-16. */
    private void naiveMode() {
        progress("naive visited check (contains, then add)");
        CrawlerOptions safe = RULES.withPolitenessMs(0).withMaxPerHost(32);
        CrawlerOptions naive = safe.withNaiveVisitedCheck(true);
        int naiveDup = 0;
        int safeDup = 0;
        for (long seed = 1; seed <= 3 && naiveDup == 0; seed++) {
            FakeWeb web = FakeWeb.config().seed(seed).hosts(4).pages(400).links(6, 12).noFailures().delayMs(1, 5).build();
            new Crawler(web, safe).crawl(web.homePages(), 0, -1, 32);
            safeDup += check(web, null, safe, "safe mode").duplicateUrls().size();
            web.reset();
            new Crawler(web, naive).crawl(web.homePages(), 0, -1, 32);
            naiveDup = FetchLogVerifier.verify(web, null, naive.maxRetries(), naive.maxPerHost(), 0)
                    .duplicateUrls().size();
        }
        add("FR-16", "Demonstration", "Naive mode shows the visited-set race (check, then insert)",
                "naive mode fetches some URLs twice; the atomic putIfAbsent fetches none twice",
                f("naive: %d URLs fetched twice; atomic: %d", naiveDup, safeDup),
                naiveDup > 0 && safeDup == 0);
    }

    /** NFR-5. */
    private void slowHostIsolation() {
        progress("slow-host isolation");
        double[] base = fastHostsFinish(false);
        double[] slow = fastHostsFinish(true);
        double ratio = slow[0] / base[0];
        add("NFR-5", "Robustness", "A slow host does not freeze the other hosts",
                "other hosts finish at most 25 % later when one host is ~60x slower (800 ms per page)",
                f("other hosts done in %.2f s without the slow host, %.2f s with it (x%.2f); slow host used <= %.0f workers",
                        base[0], slow[0], ratio, slow[1]),
                ratio <= 1.25 && slow[1] <= RULES.maxPerHost());
    }

    /** Returns {seconds until the 4 fast hosts are done, max concurrent requests on site00}. */
    private double[] fastHostsFinish(boolean withSlowHost) {
        FakeWeb.Config cfg = FakeWeb.config().seed(2).hostSizes(15, 30, 30, 30, 30)
                .crossHostLinkRate(0).noFailures().delayMs(5, 20);
        if (withSlowHost) cfg.slowHosts(1, 750, 850);
        FakeWeb web = cfg.build();
        long start = System.nanoTime();
        new Crawler(web, RULES).crawl(web.homePages(), 0, -1, 8);
        check(web, null, RULES, withSlowHost ? "slow host" : "no slow host");
        long lastFast = web.fetchLog().stream().filter(r -> !r.host().equals("site00.test"))
                .mapToLong(FakeWeb.FetchRecord::endNanos).max().orElse(start);
        return new double[]{(lastFast - start) / 1e9, web.maxConcurrentRequests("site00.test")};
    }

    /** NFR-1, NFR-2, NFR-3, NFR-9 and the benchmark table. */
    private void scalability() throws InterruptedException {
        progress("benchmark: pages/s vs threads, 8 s per run, about 2 minutes");
        int[] threadCounts = {1, 2, 4, 8, 16, 32, 64};
        double[] many = new double[threadCounts.length];
        double[] few = new double[threadCounts.length];
        double cpuPercent = Double.NaN;
        for (int i = 0; i < threadCounts.length; i++) {
            FakeWeb web = FakeWeb.config().seed(99).hosts(100).pages(5000).hostSizeSkew(0).noFailures().build();
            many[i] = timedRun(web, threadCounts[i], 8_000);
            System.out.printf(Locale.ROOT, "      100 hosts, %2d threads: %6.1f pages/s%n", threadCounts[i], many[i]);
        }
        for (int i = 0; i < threadCounts.length; i++) {
            FakeWeb web = FakeWeb.config().seed(99).hosts(3).pages(3000).hostSizeSkew(0).noFailures().build();
            long cpu0 = processCpuNanos();
            long wall0 = System.nanoTime();
            few[i] = timedRun(web, threadCounts[i], 8_000);
            if (threadCounts[i] == 64 && cpu0 >= 0) {
                cpuPercent = (processCpuNanos() - cpu0) * 100.0 / (System.nanoTime() - wall0);
            }
            System.out.printf(Locale.ROOT, "        3 hosts, %2d threads: %6.1f pages/s%n", threadCounts[i], few[i]);
        }

        for (int i = 0; i < threadCounts.length; i++) {
            benchmark.add(f("| %d | %.1f | %.1fx | %.1f |", threadCounts[i], many[i], many[i] / many[0], few[i]));
        }
        int i8 = 3;
        int i32 = 5;
        int i64 = 6;
        double speed8 = many[i8] / many[0];
        double speed32 = many[i32] / many[0];
        double fewMin = Double.MAX_VALUE;
        double fewMax = 0;
        for (int i = i8; i < threadCounts.length; i++) {
            fewMin = Math.min(fewMin, few[i]);
            fewMax = Math.max(fewMax, few[i]);
        }
        double cap = 3 * 1000.0 / RULES.politenessMs();

        add("NFR-1", "Performance", "Throughput with many hosts",
                ">= 150 pages/s with 32 threads on 100 hosts",
                f("%.1f pages/s (64 threads: %.1f)", many[i32], many[i64]),
                many[i32] >= 150);
        add("NFR-2", "Scalability", "Speed grows with the number of threads (when hosts are not the limit)",
                ">= 6x faster with 8 threads and >= 24x with 32 threads than with 1 (75 % of linear)",
                f("%.1fx with 8 threads, %.1fx with 32 threads (1 thread: %.1f pages/s)", speed8, speed32, many[0]),
                speed8 >= 6 && speed32 >= 24);
        add("NFR-3", "Performance", "With few hosts, politeness is the limit and the crawler uses it fully",
                f("3 hosts: never above %.0f pages/s (3 x 10/s), and >= 85 %% of it (%.1f) with 8-64 threads", cap, cap * 0.85),
                f("%.1f - %.1f pages/s with 8-64 threads", fewMin, fewMax),
                fewMax <= cap && fewMin >= cap * 0.85);
        add("NFR-9", "Efficiency", "Waiting workers sleep instead of spinning",
                "<= 10 % of one CPU core with 64 threads on 3 hosts",
                Double.isNaN(cpuPercent) ? "CPU time not available on this JVM" : f("%.1f %% of one core", cpuPercent),
                !Double.isNaN(cpuPercent) && cpuPercent <= 10);
    }

    /** Crawls for a fixed time, stops, and returns pages/s. */
    private double timedRun(FakeWeb web, int threads, long ms) throws InterruptedException {
        Crawler c = new Crawler(web, RULES);
        Background bg = new Background(c, web.homePages(), 0, -1, threads);
        Thread.sleep(ms);
        c.stop();
        CrawlResult r = bg.await(10_000);
        check(web, null, RULES, "benchmark " + web.hosts().size() + " hosts " + threads + " threads");
        return r == null ? 0 : r.stats().pagesPerSecond();
    }

    /** NFR-4, NFR-10. */
    private void engineOverheadAndMemory() throws InterruptedException {
        progress("crawler overhead and memory: 50,000 pages with a 0 ms network");
        CrawlerOptions engine = RULES.withPolitenessMs(0).withMaxPerHost(1_000);
        int threads = Math.max(4, Runtime.getRuntime().availableProcessors());

        FakeWeb warm = FakeWeb.config().seed(76).hosts(50).pages(10_000).hostSizeSkew(0).noFailures().delayMs(0, 0).build();
        new Crawler(warm, engine).crawl(warm.homePages(), 0, -1, threads);     // JIT warm-up, not measured
        warm.reset();

        FakeWeb web = FakeWeb.config().seed(77).hosts(100).pages(50_000).hostSizeSkew(0).noFailures().delayMs(0, 0).build();
        List<String> seeds = web.homePages();
        Map<String, Integer> truth = web.reachable(seeds, Integer.MAX_VALUE);
        long base = usedHeapAfterGc();

        Crawler crawler = new Crawler(web, engine);
        CrawlResult r = crawler.crawl(seeds, 0, -1, threads);
        double pps = r.stats().pagesPerSecond();
        boolean ok = check(web, truth, engine, "0 ms network").ok();
        web.reset();                                    // drop the server log so only the crawler is measured
        long after = usedHeapAfterGc();
        double bytesPerUrl = (after - base) / (double) r.pagesFetched();
        Reference.reachabilityFence(crawler);
        Reference.reachabilityFence(r);
        Reference.reachabilityFence(web);
        Reference.reachabilityFence(truth);

        add("NFR-4", "Performance", "The crawler's own work (locking, queues, URL parsing) is not the bottleneck",
                ">= 10,000 pages/s when the network takes 0 ms (<= 0.1 ms per page)",
                f("%,.0f pages/s with %d threads (%,d URLs)", pps, threads, r.pagesFetched()),
                ok && pps >= 10_000);
        add("NFR-10", "Memory", "Memory grows only with the number of URLs discovered",
                "<= 2 KB per URL (1 million URLs fit in a 2 GB heap)",
                f("%,.0f bytes per URL (%,d URLs: +%.1f MB)", bytesPerUrl, r.pagesFetched(), (after - base) / 1048576.0),
                bytesPerUrl <= 2048);
    }

    /** NFR-12: every crawl above was checked against the server log. */
    private void reliabilityTotals() {
        progress("reliability: 6 random webs with 2 to 64 threads");
        int[] threadCounts = {2, 4, 8, 16, 32, 64};
        int good = 0;
        for (int i = 0; i < threadCounts.length; i++) {
            FakeWeb web = smallWeb(1000 + i);
            List<String> seeds = List.of(web.homePage(0));
            Map<String, Integer> truth = web.reachable(seeds, Integer.MAX_VALUE);
            CrawlResult r = new Crawler(web, FAST).crawl(seeds, 0, -1, threadCounts[i]);
            if (check(web, truth, FAST, "random web " + i).ok() && r.fetched().equals(truth.keySet())) good++;
        }
        add("NFR-12", "Reliability", "Every rule holds in every run, not just on average",
                "0 duplicate fetches, 0 missed pages, 0 politeness violations in every crawl",
                f("%d crawls, %,d requests checked against the server log: %d violations (6 / 6 random webs correct)",
                        crawlsChecked, requestsChecked, violations),
                violations == 0 && good == threadCounts.length);
        notes.addAll(violationExamples);
    }

    // ================================================================================== helpers

    private static FakeWeb smallWeb(long seed) {
        return FakeWeb.config().seed(seed).hosts(12).pages(300).hostSizeSkew(0.3).delayMs(5, 40).build();
    }

    private FetchLogVerifier.Report check(FakeWeb web, Map<String, Integer> truth, CrawlerOptions o, String label) {
        FetchLogVerifier.Report rep = FetchLogVerifier.verify(web, truth, o.maxRetries(), o.maxPerHost(), o.politenessMs());
        crawlsChecked++;
        requestsChecked += rep.totalRequests();
        violations += rep.problems().size();
        for (String p : rep.problems()) {
            if (violationExamples.size() < 5) violationExamples.add("Violation in " + label + ": " + p);
        }
        return rep;
    }

    private void add(String id, String category, String requirement, String target, String measured, boolean pass) {
        rows.add(new Row(id, category, requirement, target, measured, pass));
        System.out.printf("      %s %s: %s%n", pass ? "PASS" : "FAIL", id, measured);
    }

    private void progress(String what) {
        step++;
        System.out.printf("[%d/%d] %s%n", step, STEPS, what);
    }

    private static String f(String format, Object... args) {
        return String.format(Locale.ROOT, format, args);
    }

    private static boolean waitUntil(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) return false;
            Thread.sleep(5);
        }
        return true;
    }

    private static long usedHeapAfterGc() throws InterruptedException {
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(150);
        }
        return mem.getHeapMemoryUsage().getUsed();
    }

    private static long processCpuNanos() {
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            return os.getProcessCpuTime();
        }
        return -1;
    }

    private static int countThreads(String prefix) {
        int n = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && t.getName().startsWith(prefix)) n++;
        }
        return n;
    }

    /** A crawl in a background thread, so it can be paused, stopped or timed out. */
    private static final class Background {
        private final Thread thread;
        private volatile CrawlResult result;
        private volatile long returnedNanos;

        Background(Crawler crawler, Collection<String> seeds, int maxPages, int maxDepth, int threads) {
            thread = new Thread(() -> {
                result = crawler.crawl(seeds, maxPages, maxDepth, threads);
                returnedNanos = System.nanoTime();
            }, "report-crawl");
            thread.setDaemon(true);
            thread.start();
        }

        /** The result, or {@code null} if the crawl did not end in time. */
        CrawlResult await(long timeoutMs) throws InterruptedException {
            thread.join(timeoutMs);
            return thread.isAlive() ? null : result;
        }
    }

    /** Samples how many threads with a given name prefix are alive, and remembers the peak. */
    private static final class ThreadWatcher {
        private final Thread sampler;
        private volatile boolean running = true;
        private volatile int peak;

        ThreadWatcher(String prefix) {
            sampler = new Thread(() -> {
                while (running) {
                    peak = Math.max(peak, countThreads(prefix));
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }, "report-thread-watcher");
            sampler.setDaemon(true);
            sampler.start();
        }

        int stop() {
            running = false;
            try {
                sampler.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return peak;
        }
    }

    // ================================================================================== machine

    private static Machine detectMachine() {
        String osName = System.getProperty("os.name", "unknown");
        String os = osName.toLowerCase(Locale.ROOT);
        String jvmArch = System.getProperty("os.arch", "unknown");
        int logical = Runtime.getRuntime().availableProcessors();
        String cpu = null;
        String physical = null;
        String arch = friendlyArch(jvmArch);
        String note = "";

        if (os.contains("mac")) {
            cpu = cmd("sysctl", "-n", "machdep.cpu.brand_string");
            String phys = cmd("sysctl", "-n", "hw.physicalcpu");
            String perf = cmd("sysctl", "-n", "hw.perflevel0.physicalcpu");
            String eff = cmd("sysctl", "-n", "hw.perflevel1.physicalcpu");
            if (phys != null) {
                physical = phys + (perf != null && eff != null ? " (" + perf + " performance + " + eff + " efficiency)" : "");
            }
            if ("1".equals(cmd("sysctl", "-n", "hw.optional.arm64")) && !arch.startsWith("ARM64")) {
                arch = "ARM64 (Apple Silicon); NOTE: this Java runs as x86-64 under Rosetta, install an ARM64 JDK";
            }
        } else if (os.contains("win")) {
            cpu = cmd("powershell", "-NoProfile", "-Command", "(Get-CimInstance Win32_Processor | Select-Object -First 1).Name");
            physical = cmd("powershell", "-NoProfile", "-Command",
                    "(Get-CimInstance Win32_Processor | Measure-Object -Property NumberOfCores -Sum).Sum");
            if (cpu == null) cpu = System.getenv("PROCESSOR_IDENTIFIER");
        } else {
            try {
                Set<String> cores = new HashSet<>();
                String physId = "0";
                boolean vm = false;
                for (String line : Files.readAllLines(Path.of("/proc/cpuinfo"))) {
                    int colon = line.indexOf(':');
                    if (colon < 0) continue;
                    String key = line.substring(0, colon).trim();
                    String value = line.substring(colon + 1).trim();
                    if (cpu == null && (key.equals("model name") || key.equals("Model"))) cpu = value;
                    if (key.equals("physical id")) physId = value;
                    if (key.equals("core id")) cores.add(physId + ":" + value);
                    if (key.equals("flags") && (" " + value + " ").contains(" hypervisor ")) vm = true;
                }
                if (!cores.isEmpty()) physical = String.valueOf(cores.size());
                if (vm) note = " (virtual machine: these are virtual CPUs)";
            } catch (IOException | RuntimeException ignored) {
                // not Linux, or no /proc
            }
            if (cpu == null) {
                String lscpu = cmd("lscpu");
                if (lscpu != null) {
                    for (String line : lscpu.split("\n")) {
                        if (line.startsWith("Model name:")) cpu = line.substring(11).trim();
                    }
                }
            }
        }

        String cores = physical != null
                ? f("%s physical cores, %d logical processors%s", physical, logical, note)
                : f("%d logical processors (physical core count not detected)%s", logical, note);
        String ram = "unknown";
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean bean) {
            ram = f("%.1f GB", bean.getTotalMemorySize() / (1024.0 * 1024 * 1024));
        }
        return new Machine(cpu == null ? "unknown (look it up in your system settings)" : cpu, cores, arch, ram,
                osName + " " + System.getProperty("os.version", ""),
                System.getProperty("java.vm.name", "Java") + " " + System.getProperty("java.version", ""),
                f("%.0f MB", Runtime.getRuntime().maxMemory() / (1024.0 * 1024)));
    }

    private static String friendlyArch(String a) {
        String s = a.toLowerCase(Locale.ROOT);
        if (s.equals("amd64") || s.equals("x86_64")) return "x86-64 (" + a + ")";
        if (s.equals("aarch64") || s.equals("arm64")) return "ARM64 (" + a + ")";
        return a;
    }

    /** Runs a small system command and returns its trimmed output, or null if anything goes wrong. */
    private static String cmd(String... command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return p.exitValue() == 0 && !out.isEmpty() ? out : null;
        } catch (IOException | RuntimeException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    // ================================================================================== output

    private void printConsole(double minutes) {
        long passed = rows.stream().filter(Row::pass).count();
        System.out.printf("%n==================== RESULTS: %d / %d requirements met (%.1f min) ====================%n",
                passed, rows.size(), minutes);
        for (Row r : rows) {
            System.out.printf("%s  %-6s %s%n        target  : %s%n        measured: %s%n",
                    r.pass() ? "PASS" : "FAIL", r.id(), r.requirement(), r.target(), r.measured());
        }
    }

    private String markdown(Machine m, double minutes) {
        long passed = rows.stream().filter(Row::pass).count();
        StringBuilder sb = new StringBuilder();
        sb.append("# Web Crawler: requirements and measured results\n\n");
        sb.append(f("Generated by `crawler.app.RequirementsReport` on %s (run time %.1f min). **%d of %d requirements met.**%n%n",
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")), minutes, passed, rows.size()));
        sb.append("Correctness numbers come from FakeWeb's own server log (an independent access log), not from the crawler's counters.\n\n");

        sb.append("## Tested on\n\n| | |\n|---|---|\n");
        sb.append("| Processor | ").append(m.cpu()).append(" |\n");
        sb.append("| Cores | ").append(m.cores()).append(" |\n");
        sb.append("| Architecture | ").append(m.arch()).append(" |\n");
        sb.append("| RAM | ").append(m.ram()).append(" |\n");
        sb.append("| Operating system | ").append(m.os()).append(" |\n");
        sb.append("| Java | ").append(m.java()).append(" (max heap ").append(m.maxHeap()).append(") |\n\n");

        sb.append("## Functional requirements (what the system does)\n\n");
        sb.append("| ID | Requirement | Target | Measured | Result |\n|---|---|---|---|---|\n");
        for (Row r : rows) {
            if (r.id().startsWith("FR")) {
                sb.append(f("| %s | %s | %s | %s | %s |%n", r.id(), r.requirement(), r.target(), r.measured(),
                        r.pass() ? "PASS" : "**FAIL**"));
            }
        }
        sb.append("\n## Non-functional requirements (how well it does it)\n\n");
        sb.append("| ID | Quality | Requirement | Target | Measured | Result |\n|---|---|---|---|---|---|\n");
        for (Row r : rows) {
            if (r.id().startsWith("NFR")) {
                sb.append(f("| %s | %s | %s | %s | %s | %s |%n", r.id(), r.category(), r.requirement(), r.target(),
                        r.measured(), r.pass() ? "PASS" : "**FAIL**"));
            }
        }
        sb.append("\n## Benchmark: pages per second vs threads\n\n");
        sb.append("Each run crawls for 8 s, then stop(); pages/s = finished pages / elapsed time. No failures, default rules ")
                .append("(2 per host, 100 ms gap). Average fetch time 155 ms, so 1 thread can do at most ~6.5 pages/s. ")
                .append("With 3 hosts the politeness rule allows at most 3 x 10 = 30 pages/s.\n\n");
        sb.append("| Threads | 100 hosts (pages/s) | Speed-up vs 1 thread | 3 hosts (pages/s) |\n|---:|---:|---:|---:|\n");
        benchmark.forEach(line -> sb.append(line).append('\n'));
        if (!notes.isEmpty()) {
            sb.append("\n## Notes\n\n");
            notes.forEach(n -> sb.append("- ").append(n).append('\n'));
        }
        return sb.toString();
    }
}
