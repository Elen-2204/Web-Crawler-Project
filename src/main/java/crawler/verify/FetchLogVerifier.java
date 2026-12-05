package crawler.verify;

import crawler.web.FakeWeb;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Checks a finished crawl using only the server's side of the story (the {@link FakeWeb} access log),
 * so the crawler cannot "grade its own homework".
 */
public final class FetchLogVerifier {

    private FetchLogVerifier() {
    }

    /** What the log says about the crawl. {@link #problems()} is empty when every rule held. */
    public record Report(int distinctUrls,
                         int totalRequests,
                         List<String> duplicateUrls,
                         Set<String> missing,
                         Set<String> unexpected,
                         int maxConcurrentPerHost,
                         double minGapMs,
                         String minGapHost,
                         List<String> problems) {

        public boolean ok() {
            return problems.isEmpty();
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append(String.format("  distinct URLs fetched        : %d%n", distinctUrls));
            sb.append(String.format("  total requests (incl. retry) : %d%n", totalRequests));
            sb.append(String.format("  URLs fetched too many times  : %d%n", duplicateUrls.size()));
            if (missing != null) {
                sb.append(String.format("  reachable pages missed       : %d%n", missing.size()));
                sb.append(String.format("  pages that should not be hit : %d%n", unexpected.size()));
            }
            sb.append(String.format("  max requests at once per host: %d%n", maxConcurrentPerHost));
            sb.append(String.format("  smallest gap on one host     : %s%n",
                    minGapHost == null ? "n/a" : String.format("%.1f ms (%s)", minGapMs, minGapHost)));
            sb.append(problems.isEmpty() ? "  RESULT: all checks passed" : "  RESULT: FAILED");
            for (String p : problems) sb.append(String.format("%n    - %s", p));
            return sb.toString();
        }
    }

    /**
     * @param web          the web that was crawled
     * @param expected     the URLs that should have been fetched (e.g. {@link FakeWeb#reachable}),
     *                     or {@code null} to skip the completeness check (e.g. with maxPages)
     * @param maxRetries   retries the crawler was allowed
     * @param maxPerHost   allowed concurrent requests to one host
     * @param politenessMs required gap between request starts on one host
     */
    public static Report verify(FakeWeb web, Map<String, Integer> expected, int maxRetries,
                                int maxPerHost, long politenessMs) {
        List<String> problems = new ArrayList<>();
        List<FakeWeb.FetchRecord> log = web.fetchLog();

        // 1. No URL fetched more often than "first try + its needed retries".
        Map<String, Integer> requests = web.requestsPerUrl();
        List<String> duplicates = new ArrayList<>();
        for (Map.Entry<String, Integer> e : requests.entrySet()) {
            if (e.getValue() > web.expectedAttempts(e.getKey(), maxRetries)) duplicates.add(e.getKey());
        }
        duplicates.sort(null);
        if (!duplicates.isEmpty()) {
            problems.add(duplicates.size() + " URL(s) fetched more times than allowed, e.g. " + duplicates.get(0));
        }

        // 2. Found everything reachable, and nothing else.
        Set<String> missing = null;
        Set<String> unexpected = null;
        if (expected != null) {
            missing = new TreeSet<>(expected.keySet());
            missing.removeAll(requests.keySet());
            unexpected = new TreeSet<>(requests.keySet());
            unexpected.removeAll(expected.keySet());
            if (!missing.isEmpty()) problems.add(missing.size() + " reachable page(s) never fetched, e.g. " + missing.iterator().next());
            if (!unexpected.isEmpty()) problems.add(unexpected.size() + " page(s) fetched that are out of limits, e.g. " + unexpected.iterator().next());
        }

        // 3. Never more than maxPerHost requests at once to one host (measured live by the server).
        int maxConcurrent = web.maxConcurrentRequestsAnyHost();
        if (maxConcurrent > maxPerHost) {
            problems.add("a host received " + maxConcurrent + " requests at once (limit " + maxPerHost + ")");
        }

        // 4. Request starts on the same host are at least politenessMs apart.
        Map<String, Long> lastStart = new HashMap<>();
        long minGap = Long.MAX_VALUE;
        String minGapHost = null;
        for (FakeWeb.FetchRecord r : log) {           // log is sorted by start time
            Long prev = lastStart.put(r.host(), r.startNanos());
            if (prev != null && r.startNanos() - prev < minGap) {
                minGap = r.startNanos() - prev;
                minGapHost = r.host();
            }
        }
        double minGapMs = minGapHost == null ? Double.NaN : minGap / 1e6;
        if (minGapHost != null && minGap < politenessMs * 1_000_000L) {
            problems.add(String.format("only %.2f ms between two requests to %s (need %d ms)", minGapMs, minGapHost, politenessMs));
        }

        return new Report(requests.size(), log.size(), duplicates, missing, unexpected,
                maxConcurrent, minGapMs, minGapHost, problems);
    }
}
