package crawler.core;

/**
 * Tuning knobs. {@link #defaults()} matches the project rules.
 *
 * @param maxPerHost at most this many requests at once to one host (rule: 2)
 * @param politenessMs at least this many ms between request starts on one host
 * (rule: 100)
 * @param maxRetries retries after a failed fetch before giving up (rule: 3)
 * @param retryBaseDelayMs first retry waits this long; each next retry waits
 * twice as long
 * @param fetchTimeoutMs a request that takes longer than this counts as a
 * timeout
 * @param shallowFirst stretch goal: within each host, fetch the shallowest
 * pages first
 * @param naiveVisitedCheck demo of the classic bug: "if
 * (!visited.contains(url)) visited.add(url)"
 * @param globalLock baseline for the benchmark: every piece of shared data is
 * protected by ONE global lock, instead of our design (frontier lock +
 * concurrent map + per-node locks + LongAdder counters)
 */
public record CrawlerOptions(int maxPerHost,
        long politenessMs,
        int maxRetries,
        long retryBaseDelayMs,
        long fetchTimeoutMs,
        boolean shallowFirst,
        boolean naiveVisitedCheck,
        boolean globalLock) {

    public CrawlerOptions {
        if (maxPerHost < 1) {
            throw new IllegalArgumentException("maxPerHost must be >= 1");
        }
        if (politenessMs < 0 || maxRetries < 0 || retryBaseDelayMs < 0 || fetchTimeoutMs < 1) {
            throw new IllegalArgumentException("negative option");
        }
    }

    public static CrawlerOptions defaults() {
        return new CrawlerOptions(2, 100, 3, 200, 1000, false, false, false);
    }

    /**
     * Wait before retry number {@code failedAttempts}: 200 ms, 400 ms, 800 ms,
     * ...
     */
    public long retryDelayMs(int failedAttempts) {
        return retryBaseDelayMs << Math.min(failedAttempts - 1, 20);
    }

    public CrawlerOptions withMaxPerHost(int v) {
        return new CrawlerOptions(v, politenessMs, maxRetries, retryBaseDelayMs, fetchTimeoutMs, shallowFirst, naiveVisitedCheck, globalLock);
    }

    public CrawlerOptions withPolitenessMs(long v) {
        return new CrawlerOptions(maxPerHost, v, maxRetries, retryBaseDelayMs, fetchTimeoutMs, shallowFirst, naiveVisitedCheck, globalLock);
    }

    public CrawlerOptions withMaxRetries(int v) {
        return new CrawlerOptions(maxPerHost, politenessMs, v, retryBaseDelayMs, fetchTimeoutMs, shallowFirst, naiveVisitedCheck, globalLock);
    }

    public CrawlerOptions withRetryBaseDelayMs(long v) {
        return new CrawlerOptions(maxPerHost, politenessMs, maxRetries, v, fetchTimeoutMs, shallowFirst, naiveVisitedCheck, globalLock);
    }

    public CrawlerOptions withFetchTimeoutMs(long v) {
        return new CrawlerOptions(maxPerHost, politenessMs, maxRetries, retryBaseDelayMs, v, shallowFirst, naiveVisitedCheck, globalLock);
    }

    public CrawlerOptions withShallowFirst(boolean v) {
        return new CrawlerOptions(maxPerHost, politenessMs, maxRetries, retryBaseDelayMs, fetchTimeoutMs, v, naiveVisitedCheck, globalLock);
    }

    public CrawlerOptions withNaiveVisitedCheck(boolean v) {
        return new CrawlerOptions(maxPerHost, politenessMs, maxRetries, retryBaseDelayMs, fetchTimeoutMs, shallowFirst, v, globalLock);
    }

    public CrawlerOptions withGlobalLock(boolean v) {
        return new CrawlerOptions(maxPerHost, politenessMs, maxRetries, retryBaseDelayMs, fetchTimeoutMs, shallowFirst, naiveVisitedCheck, v);
    }
}
