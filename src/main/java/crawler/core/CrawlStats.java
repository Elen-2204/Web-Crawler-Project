package crawler.core;

/**
 * A live snapshot of a crawl, returned by {@link Crawler#stats()}.
 *
 * @param state          IDLE, RUNNING, PAUSED, STOPPING, FINISHED or STOPPED
 * @param elapsedMs      time since the crawl started
 * @param pagesStarted   distinct URLs whose first fetch has begun (this is what maxPages limits)
 * @param pagesSucceeded pages downloaded successfully
 * @param pagesFailed    pages given up on (404, or still failing after all retries)
 * @param requests       total requests sent, retries included
 * @param errors         requests that failed
 * @param retries        retries scheduled
 * @param queueLength    URLs waiting: in host queues plus waiting for a retry
 * @param inFlight       fetches running right now
 * @param dropped        URLs discovered but never fetched because of maxPages or stop
 */
public record CrawlStats(String state,
                         long elapsedMs,
                         long pagesStarted,
                         long pagesSucceeded,
                         long pagesFailed,
                         long requests,
                         long errors,
                         long retries,
                         int queueLength,
                         int inFlight,
                         long dropped) {

    static CrawlStats idle() {
        return new CrawlStats("IDLE", 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    /** Finished pages (succeeded + failed) per second of crawl time. */
    public double pagesPerSecond() {
        return elapsedMs == 0 ? 0 : (pagesSucceeded + pagesFailed) * 1000.0 / elapsedMs;
    }

    @Override
    public String toString() {
        return String.format("[%-8s] %6.1fs | %5d ok %4d failed | %6.1f pages/s | queue %5d | in flight %3d | errors %4d | retries %4d",
                state, elapsedMs / 1000.0, pagesSucceeded, pagesFailed, pagesPerSecond(),
                queueLength, inFlight, errors, retries);
    }
}
