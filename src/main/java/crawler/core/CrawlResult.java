package crawler.core;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * What a finished crawl produced.
 *
 * @param status          COMPLETED (ran out of work) or STOPPED (stop() was called)
 * @param succeeded       URLs downloaded successfully
 * @param failed          URLs given up on, with the reason
 * @param stats           final statistics
 * @param maxPagesReached true if the crawl ended because it hit maxPages
 */
public record CrawlResult(Status status,
                          Set<String> succeeded,
                          Map<String, String> failed,
                          CrawlStats stats,
                          boolean maxPagesReached) {

    public enum Status { COMPLETED, STOPPED }

    /** Every URL the crawler tried, successful or not. */
    public Set<String> fetched() {
        Set<String> all = new HashSet<>(succeeded);
        all.addAll(failed.keySet());
        return all;
    }

    /** Number of distinct URLs tried. */
    public int pagesFetched() {
        return fetched().size();
    }
}
