package crawler.app;

import crawler.core.CrawlResult;
import crawler.core.Crawler;
import crawler.core.CrawlerOptions;
import crawler.web.FakeWeb;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Pages per second versus number of threads, for a web with many hosts and one with few hosts.
 *
 * <p>What to expect:
 * <ul>
 *   <li><b>Many hosts:</b> each fetch takes ~155 ms on average, so one thread does ~6 pages/s and
 *       speed grows almost linearly with threads, until the per-host limits start to matter.</li>
 *   <li><b>Few hosts:</b> politeness allows one request start per 100 ms per host, i.e. at most
 *       10 pages/s per host. With 3 hosts the crawler can never exceed ~30 pages/s, no matter how
 *       many threads it has. Extra threads simply wait: the bottleneck is the rule, not the CPU.</li>
 * </ul>
 *
 * Usage: {@code Benchmark [pagesPerRun] [threads,threads,...]}  (defaults: 300 and 1,2,4,8,16,32,64).
 * Results are printed and written to {@code benchmark-results.csv}.
 */
public final class Benchmark {

    private record Scenario(String name, int hosts, int pages) {
    }

    public static void main(String[] args) throws IOException {
        int pagesPerRun = args.length > 0 ? Integer.parseInt(args[0]) : 300;
        int[] threadCounts = args.length > 1
                ? Arrays.stream(args[1].split(",")).mapToInt(Integer::parseInt).toArray()
                : new int[]{1, 2, 4, 8, 16, 32, 64};

        List<Scenario> scenarios = List.of(
                new Scenario("many hosts (100)", 100, 5000),
                new Scenario("few hosts (3)", 3, 3000));
        CrawlerOptions options = CrawlerOptions.defaults();

        System.out.printf("Benchmark: %d pages per run, fetch time 10-300 ms, politeness %d ms, max %d per host%n%n",
                pagesPerRun, options.politenessMs(), options.maxPerHost());
        List<String> csv = new ArrayList<>();
        csv.add("scenario,hosts,threads,pages,seconds,pages_per_second,politeness_cap");

        for (Scenario s : scenarios) {
            double cap = s.hosts() * 1000.0 / options.politenessMs();
            System.out.printf("%s  (politeness cap = %d hosts x 10/s = %.0f pages/s)%n", s.name(), s.hosts(), cap);
            System.out.println("  threads | pages/s | ");
            for (int threads : threadCounts) {
                // No failures here, so we measure pure scheduling speed rather than retry waits.
                FakeWeb web = FakeWeb.config().seed(99).hosts(s.hosts()).pages(s.pages()).hostSizeSkew(0)
                        .noFailures().build();
                CrawlResult r = new Crawler(web, options).crawl(web.homePages(), pagesPerRun, -1, threads);
                double pps = r.stats().pagesPerSecond();
                System.out.printf("  %7d | %7.1f | %s%n", threads, pps, bar(pps));
                csv.add(String.format(Locale.ROOT, "%s,%d,%d,%d,%.2f,%.1f,%.0f", s.name(), s.hosts(),
                        threads, r.pagesFetched(), r.stats().elapsedMs() / 1000.0, pps, cap));
            }
            System.out.println();
        }
        Path out = Path.of("benchmark-results.csv");
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(out))) {
            csv.forEach(w::println);
        }
        System.out.println("Saved " + out.toAbsolutePath());
    }

    private static String bar(double pps) {
        return "#".repeat((int) Math.round(pps / 5));
    }
}
