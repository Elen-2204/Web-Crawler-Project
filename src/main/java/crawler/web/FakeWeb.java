package crawler.web;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;

/**
 * A pretend internet that lives in memory.
 *
 * <p>It generates thousands of pages spread over many hosts ("site00.test", "site01.test", ...).
 * Every page links to other pages. Fetching a page takes a random 10-300 ms (the thread really
 * sleeps), and some pages misbehave:
 * <ul>
 *   <li><b>flaky</b> pages fail 1-3 times (HTTP 503 or a timeout) and then work;</li>
 *   <li><b>dead</b> pages always fail, so the crawler must give up after its retries;</li>
 *   <li><b>missing</b> links point to pages that do not exist (404, never retried).</li>
 * </ul>
 * Links are written the messy way real HTML writes them: relative ("./5", "../page/5"),
 * with fragments ("#top"), upper-case hosts, explicit ":80" ports. A crawler that does not
 * normalize URLs will fetch the same page twice under different spellings, and the log will show it.
 *
 * <p>Everything is generated from a seed, so the same seed always gives the same web. That is what
 * makes tests possible: {@link #reachable} computes the true answer, and {@link #fetchLog()} is an
 * independent "server access log" used to check duplicates, concurrency and politeness gaps.
 */
public final class FakeWeb implements Fetcher {

    // ------------------------------------------------------------------ configuration

    /** Knobs for generating a web. Defaults follow the project description. */
    public static final class Config {
        long seed = 42;
        int hosts = 40;
        int pages = 3000;
        double hostSizeSkew = 0.5;
        int[] hostSizes;
        int minLinks = 3;
        int maxLinks = 8;
        double crossHostLinkRate = 0.25;
        double missingLinkRate = 0.02;
        double flakyPageRate = 0.08;
        double deadPageRate = 0.03;
        double timeoutShare = 0.4;
        int minDelayMs = 10;
        int maxDelayMs = 300;
        double messyLinkRate = 0.4;
        int slowHosts = 0;
        int slowMinDelayMs;
        int slowMaxDelayMs;

        /** Random seed; the same seed always produces the same web. */
        public Config seed(long v) { seed = v; return this; }
        /** Number of hosts (websites). */
        public Config hosts(int v) { hosts = v; return this; }
        /** Approximate total number of pages. */
        public Config pages(int v) { pages = v; return this; }
        /** 0 = all hosts the same size; larger = the first hosts get many more pages. */
        public Config hostSizeSkew(double v) { hostSizeSkew = v; return this; }
        /** Exact page count per host (overrides hosts/pages/skew). */
        public Config hostSizes(int... v) { hostSizes = v.clone(); return this; }
        /** Each page has between min and max links. */
        public Config links(int min, int max) { minLinks = min; maxLinks = max; return this; }
        /** Share of links that point to another host. */
        public Config crossHostLinkRate(double v) { crossHostLinkRate = v; return this; }
        /** Share of links that point to a page that does not exist (404). */
        public Config missingLinkRate(double v) { missingLinkRate = v; return this; }
        /** Share of pages that fail 1-3 times before working. */
        public Config flakyPageRate(double v) { flakyPageRate = v; return this; }
        /** Share of pages that always fail. */
        public Config deadPageRate(double v) { deadPageRate = v; return this; }
        /** Of the failing pages, which share fail by timing out (the rest return 503). */
        public Config timeoutShare(double v) { timeoutShare = v; return this; }
        /** Random response time range per request. */
        public Config delayMs(int min, int max) { minDelayMs = min; maxDelayMs = max; return this; }
        /** Share of links written in a non-canonical way. */
        public Config messyLinkRate(double v) { messyLinkRate = v; return this; }
        /** The first {@code count} hosts answer slowly, with this delay range instead. */
        public Config slowHosts(int count, int minMs, int maxMs) {
            slowHosts = count; slowMinDelayMs = minMs; slowMaxDelayMs = maxMs; return this;
        }
        /** A web where nothing ever fails. */
        public Config noFailures() { flakyPageRate = 0; deadPageRate = 0; missingLinkRate = 0; return this; }

        public FakeWeb build() { return new FakeWeb(this); }
    }

    public static Config config() {
        return new Config();
    }

    // ------------------------------------------------------------------ the generated web

    /**
     * One page.
     * failuresBeforeSuccess: 0 = always works, 1..3 = flaky, -1 = always fails.
     */
    private record Page(String url, String host, List<String> rawLinks, List<String> links,
                        int failuresBeforeSuccess, FetchException.Kind failureKind) {
        boolean alwaysFails() {
            return failuresBeforeSuccess < 0;
        }
    }

    /** One line of the server access log. Times are {@link System#nanoTime()} values. */
    public record FetchRecord(String url, String host, int attempt, long startNanos, long endNanos,
                              String outcome, String thread) {
        public double durationMs() {
            return (endNanos - startNanos) / 1e6;
        }
    }

    private final Config config;
    private final Map<String, Page> pages = new HashMap<>();
    private final List<String> hostNames = new ArrayList<>();
    private final Map<String, Integer> hostSize = new HashMap<>();
    private final Set<String> slowHostNames = new HashSet<>();

    // live server-side bookkeeping
    private final ConcurrentHashMap<String, AtomicInteger> attempts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> activeByHost = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> maxActiveByHost = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<FetchRecord> log = new ConcurrentLinkedQueue<>();

    private FakeWeb(Config config) {
        this.config = config;
        generate();
    }

    private void generate() {
        Random rnd = new Random(config.seed);
        int[] sizes = config.hostSizes != null ? config.hostSizes : computeHostSizes();
        for (int i = 0; i < sizes.length; i++) {
            String host = String.format("site%02d.test", i);
            hostNames.add(host);
            hostSize.put(host, sizes[i]);
            if (i < config.slowHosts) slowHostNames.add(host);
        }
        for (int h = 0; h < sizes.length; h++) {
            for (int p = 0; p < sizes[h]; p++) {
                createPage(rnd, h, p);
            }
        }
    }

    private int[] computeHostSizes() {
        double[] w = new double[config.hosts];
        double sum = 0;
        for (int i = 0; i < config.hosts; i++) {
            w[i] = 1.0 / Math.pow(i + 1, config.hostSizeSkew);
            sum += w[i];
        }
        int[] sizes = new int[config.hosts];
        for (int i = 0; i < config.hosts; i++) {
            sizes[i] = Math.max(1, (int) Math.round(config.pages * w[i] / sum));
        }
        return sizes;
    }

    private static String path(int pageIndex) {
        return pageIndex == 0 ? "/" : "/page/" + pageIndex;
    }

    private void createPage(Random rnd, int hostIndex, int pageIndex) {
        String host = hostNames.get(hostIndex);
        int size = hostSize.get(host);
        String srcPath = path(pageIndex);
        String url = "http://" + host + srcPath;

        int n = config.minLinks + rnd.nextInt(config.maxLinks - config.minLinks + 1);
        List<String> raw = new ArrayList<>();
        Set<String> canonical = new LinkedHashSet<>();
        for (int k = 0; k < n; k++) {
            double r = rnd.nextDouble();
            String targetHost;
            String targetPath;
            if (r < config.missingLinkRate) {
                targetHost = host;
                targetPath = "/missing/" + rnd.nextInt(300);
            } else if (r < config.missingLinkRate + config.crossHostLinkRate && hostNames.size() > 1) {
                int other = rnd.nextInt(hostNames.size() - 1);
                if (other >= hostIndex) other++;
                targetHost = hostNames.get(other);
                int otherSize = hostSize.get(targetHost);
                targetPath = path(rnd.nextDouble() < 0.5 ? 0 : rnd.nextInt(otherSize));
            } else {
                targetHost = host;
                double s = rnd.nextDouble();
                int target;
                if (s < 0.15) {
                    target = 0;                                        // back to the home page
                } else if (s < 0.70) {
                    target = pageIndex + 1 + rnd.nextInt(6);           // "next" pages: builds depth
                    if (target >= size) target = rnd.nextInt(size);
                } else {
                    target = rnd.nextInt(size);                        // anywhere on the site
                }
                targetPath = path(target);
            }
            raw.add(render(rnd, host, srcPath, targetHost, targetPath));
            canonical.add("http://" + targetHost + targetPath);
        }

        int failures = 0;
        FetchException.Kind kind = FetchException.Kind.SERVER_ERROR;
        if (pageIndex != 0) {                       // home pages always work, so seeds are safe
            double f = rnd.nextDouble();
            if (f < config.deadPageRate) {
                failures = -1;
            } else if (f < config.deadPageRate + config.flakyPageRate) {
                failures = 1 + rnd.nextInt(3);
            }
            if (rnd.nextDouble() < config.timeoutShare) kind = FetchException.Kind.TIMEOUT;
        }
        pages.put(url, new Page(url, host, List.copyOf(raw), List.copyOf(canonical), failures, kind));
    }

    /** Writes a link the way messy real-world HTML might. */
    private String render(Random rnd, String srcHost, String srcPath, String host, String path) {
        String canonical = "http://" + host + path;
        if (rnd.nextDouble() >= config.messyLinkRate) return canonical;
        boolean sameHost = host.equals(srcHost);
        boolean pageToPage = srcPath.startsWith("/page/") && path.startsWith("/page/");
        String last = path.substring(path.lastIndexOf('/') + 1);
        switch (rnd.nextInt(sameHost ? 8 : 4)) {
            case 0: return "HTTP://" + host.toUpperCase(Locale.ROOT) + path;
            case 1: return "http://" + host + ":80" + path;
            case 2: return canonical + "#section-" + rnd.nextInt(5);
            case 3: return path.equals("/") ? "http://" + host : canonical;   // no trailing slash
            case 4: return path;                                                // root-relative
            case 5: return pageToPage ? "./" + last : path;
            case 6: return pageToPage ? "../page/" + last : path;
            default: return path.startsWith("/page/") ? "/page/../page/" + last + "#x" : path;
        }
    }

    // ------------------------------------------------------------------ the "server"

    @Override
    public FetchResponse fetch(String url, long timeoutMs, LongConsumer onSend) throws FetchException {
        final String canon;
        try {
            canon = canonicalize(url);
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new FetchException(FetchException.Kind.BAD_REQUEST, url, "malformed URL");
        }
        String host = hostOf(canon);
        int attempt = attempts.computeIfAbsent(canon, k -> new AtomicInteger()).incrementAndGet();
        AtomicInteger active = activeByHost.computeIfAbsent(host, k -> new AtomicInteger());

        long start = System.nanoTime();
        int nowActive = active.incrementAndGet();
        maxActiveByHost.computeIfAbsent(host, k -> new AtomicInteger()).accumulateAndGet(nowActive, Math::max);
        String outcome = "error";
        try {
            if (onSend != null) onSend.accept(start);
            Page page = pages.get(canon);
            if (page == null) {
                sleep(randomDelay(host), url);
                outcome = "404";
                throw new FetchException(FetchException.Kind.NOT_FOUND, url, "404");
            }
            boolean fail = page.alwaysFails() || attempt <= page.failuresBeforeSuccess();
            if (fail && page.failureKind() == FetchException.Kind.TIMEOUT) {
                sleep(Math.min(timeoutMs, 5_000), url);          // hangs until the client gives up
                outcome = "timeout";
                throw new FetchException(FetchException.Kind.TIMEOUT, url, "no answer in " + timeoutMs + " ms");
            }
            sleep(randomDelay(host), url);
            if (fail) {
                outcome = "503";
                throw new FetchException(FetchException.Kind.SERVER_ERROR, url, "503");
            }
            outcome = "200";
            return new FetchResponse(url, 200, page.rawLinks());
        } finally {
            active.decrementAndGet();
            log.add(new FetchRecord(canon, host, attempt, start, System.nanoTime(), outcome,
                    Thread.currentThread().getName()));
        }
    }

    private long randomDelay(String host) {
        if (slowHostNames.contains(host)) {
            return ThreadLocalRandom.current().nextLong(config.slowMinDelayMs, config.slowMaxDelayMs + 1L);
        }
        return ThreadLocalRandom.current().nextLong(config.minDelayMs, config.maxDelayMs + 1L);
    }

    private static void sleep(long ms, String url) throws FetchException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FetchException(FetchException.Kind.INTERRUPTED, url, "interrupted");
        }
    }

    /**
     * How the server understands a URL: host is case-insensitive, ":80" is the default port,
     * "/a/../b" is "/b", and "#fragment" is never sent to a server at all.
     * Deliberately separate from the crawler's normalizer, so crawler bugs cannot hide here.
     */
    static String canonicalize(String url) throws URISyntaxException {
        URI u = new URI(url.strip());
        if (u.getScheme() == null || u.getHost() == null) {
            throw new URISyntaxException(url, "not an absolute URL");
        }
        String scheme = u.getScheme().toLowerCase(Locale.ROOT);
        String host = u.getHost().toLowerCase(Locale.ROOT);
        int port = u.getPort();
        boolean defaultPort = port == -1 || (port == 80 && scheme.equals("http"))
                || (port == 443 && scheme.equals("https"));
        String path = u.normalize().getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        while (path.startsWith("/../")) path = path.substring(3);
        if (path.equals("/..")) path = "/";
        String query = u.getRawQuery();
        return scheme + "://" + host + (defaultPort ? "" : ":" + port) + path
                + (query == null || query.isEmpty() ? "" : "?" + query);
    }

    /** Host part of a canonical URL. */
    public static String hostOf(String canonicalUrl) {
        int start = canonicalUrl.indexOf("://") + 3;
        int end = start;
        while (end < canonicalUrl.length() && canonicalUrl.charAt(end) != '/' && canonicalUrl.charAt(end) != ':') {
            end++;
        }
        return canonicalUrl.substring(start, end);
    }

    // ------------------------------------------------------------------ ground truth for tests

    /** Every URL a correct crawler must try, with its shortest link distance from the seeds. */
    public Map<String, Integer> reachable(Collection<String> seeds, int maxDepth) {
        return reachable(seeds, maxDepth, 3);
    }

    /**
     * Breadth-first search over the generated link graph.
     * Links are followed only from pages that eventually load within {@code maxRetries} retries.
     * 404 and dead pages are included (the crawler must try them) but have no outgoing links.
     */
    public Map<String, Integer> reachable(Collection<String> seeds, int maxDepth, int maxRetries) {
        Map<String, Integer> depth = new LinkedHashMap<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        for (String s : seeds) {
            try {
                String c = canonicalize(s);
                if (depth.putIfAbsent(c, 0) == null) queue.add(c);
            } catch (URISyntaxException ignored) {
                // invalid seed: a crawler ignores it too
            }
        }
        while (!queue.isEmpty()) {
            String url = queue.poll();
            int d = depth.get(url);
            Page p = pages.get(url);
            if (p == null || p.alwaysFails() || p.failuresBeforeSuccess() > maxRetries || d >= maxDepth) continue;
            for (String link : p.links()) {
                if (depth.putIfAbsent(link, d + 1) == null) queue.add(link);
            }
        }
        return depth;
    }

    /** How many requests a correct crawler sends for this URL (first try + retries). */
    public int expectedAttempts(String url, int maxRetries) {
        String c;
        try {
            c = canonicalize(url);
        } catch (URISyntaxException e) {
            return 0;
        }
        Page p = pages.get(c);
        if (p == null) return 1;                                   // 404: never retried
        if (p.alwaysFails()) return 1 + maxRetries;                // tried, retried, given up
        return Math.min(p.failuresBeforeSuccess(), maxRetries) + 1;
    }

    // ------------------------------------------------------------------ inspection

    /** The server access log, ordered by start time. */
    public List<FetchRecord> fetchLog() {
        List<FetchRecord> list = new ArrayList<>(log);
        list.sort(Comparator.comparingLong(FetchRecord::startNanos));
        return list;
    }

    /** Number of requests received per (canonical) URL. */
    public Map<String, Integer> requestsPerUrl() {
        Map<String, Integer> m = new HashMap<>();
        attempts.forEach((k, v) -> m.put(k, v.get()));
        return m;
    }

    /** Most requests that were ever running at the same moment against one host. */
    public int maxConcurrentRequests(String host) {
        AtomicInteger a = maxActiveByHost.get(host);
        return a == null ? 0 : a.get();
    }

    /** {@link #maxConcurrentRequests(String)} over all hosts. */
    public int maxConcurrentRequestsAnyHost() {
        return maxActiveByHost.values().stream().mapToInt(AtomicInteger::get).max().orElse(0);
    }

    /** Clears the log and counters, so the same web can be crawled again. */
    public void reset() {
        log.clear();
        attempts.clear();
        activeByHost.clear();
        maxActiveByHost.clear();
    }

    public List<String> hosts() {
        return Collections.unmodifiableList(hostNames);
    }

    public int pagesOnHost(String host) {
        return hostSize.getOrDefault(host, 0);
    }

    public int pageCount() {
        return pages.size();
    }

    public String homePage(int hostIndex) {
        return "http://" + hostNames.get(hostIndex) + "/";
    }

    public List<String> homePages() {
        List<String> list = new ArrayList<>();
        for (int i = 0; i < hostNames.size(); i++) list.add(homePage(i));
        return list;
    }
}
