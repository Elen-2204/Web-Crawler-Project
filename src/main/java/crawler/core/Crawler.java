package crawler.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

import crawler.web.FetchException;
import crawler.web.FetchResponse;
import crawler.web.Fetcher;

/**
 * A multi-threaded, polite web crawler.
 *
 * <pre>
 *   Crawler crawler = new Crawler(web);
 *   CrawlResult result = crawler.crawl(seeds, 1000, 5, 32);   // blocks until done
 *   // from another thread, while it runs: crawler.pause(), resume(), stop(), stats()
 * </pre>
 *
 * Each worker thread repeats: take a URL from the {@link Frontier} (which
 * enforces politeness and fairness), fetch it, normalize the links, claim the
 * new ones in the visited map, hand them back.
 */
public final class Crawler {

    private final Fetcher fetcher;
    private final CrawlerOptions options;
    private final AtomicReference<Run> running = new AtomicReference<>();
    private volatile Run lastRun;

    public Crawler(Fetcher fetcher) {
        this(fetcher, CrawlerOptions.defaults());
    }

    public Crawler(Fetcher fetcher, CrawlerOptions options) {
        this.fetcher = Objects.requireNonNull(fetcher);
        this.options = Objects.requireNonNull(options);
    }

    /**
     * Crawls everything reachable from {@code seeds} and blocks until the crawl
     * is finished or stopped.
     *
     * @param seeds start URLs
     * @param maxPages fetch at most this many distinct URLs (retries do not
     * count); 0 or less = no limit
     * @param maxDepth follow links at most this far from a seed (seeds are
     * depth 0); negative = no limit
     * @param threads number of worker threads
     */
    public CrawlResult crawl(Collection<String> seeds, int maxPages, int maxDepth, int threads) {
        if (threads < 1) {
            throw new IllegalArgumentException("threads must be >= 1");
        }
        Run run = new Run(maxPages <= 0 ? Long.MAX_VALUE : maxPages, maxDepth < 0 ? Integer.MAX_VALUE : maxDepth);
        if (!running.compareAndSet(null, run)) {
            throw new IllegalStateException("a crawl is already running");
        }
        lastRun = run;
        try {
            return run.execute(seeds, threads);
        } finally {
            running.set(null);
        }
    }

    /**
     * Workers finish their current fetch, then wait. Nothing new starts until
     * {@link #resume()}.
     */
    public void pause() {
        Run r = running.get();
        if (r != null) {
            r.frontier.pause();
        }
    }

    public void resume() {
        Run r = running.get();
        if (r != null) {
            r.frontier.resume();
        }
    }

    /**
     * Ends the crawl early. Fetches in progress finish; {@link #crawl} then
     * returns with status STOPPED.
     */
    public void stop() {
        Run r = running.get();
        if (r != null) {
            r.frontier.stop();
        }
    }

    /**
     * Live statistics of the current crawl (or the last one, after it ended).
     * Safe from any thread.
     */
    public CrawlStats stats() {
        Run r = lastRun;
        return r == null ? CrawlStats.idle() : r.stats();
    }

    // ======================================================================================
    /**
     * State of one crawl.
     */
    private final class Run {

        final Frontier frontier;
        final int maxDepth;
        final boolean trackDepth;

        /**
         * URL -> its Node. Claiming a URL = being the one thread whose
         * putIfAbsent succeeds.
         */
        final ConcurrentHashMap<String, Node> visited = new ConcurrentHashMap<>();
        final Set<String> succeeded = ConcurrentHashMap.newKeySet();
        final Map<String, String> failed = new ConcurrentHashMap<>();
        final LongAdder requests = new LongAdder();
        final LongAdder errors = new LongAdder();
        final LongAdder retries = new LongAdder();

        final long startNanos = System.nanoTime();
        volatile long endNanos;
        volatile CrawlResult.Status finalStatus;

        /**
         * Only in the single-global-lock version (the benchmark baseline): ONE
         * lock that every thread holds whenever it touches shared data. The
         * Frontier uses the same lock, so frontier state, the visited map, the
         * nodes, the result sets and the counters are all behind it. Fetches
         * still run without the lock. The concurrent collections stay in place
         * so both versions run the same code; here the global lock is what
         * makes them safe. {@code null} in our normal design.
         */
        final ReentrantLock global;

        Run(long maxPages, int maxDepth) {
            this.global = options.globalLock() ? new ReentrantLock() : null;
            this.frontier = global != null
                    ? new Frontier(maxPages, options.maxPerHost(), options.politenessMs(), options.shallowFirst(), global)
                    : new Frontier(maxPages, options.maxPerHost(), options.politenessMs(), options.shallowFirst());
            this.maxDepth = maxDepth;
            this.trackDepth = maxDepth != Integer.MAX_VALUE;
        }

        /**
         * Takes the global lock in the single-global-lock version; does nothing
         * in our design.
         */
        void lockGlobal() {
            if (global != null) {
                global.lock();
            }
        }

        void unlockGlobal() {
            if (global != null) {
                global.unlock();
            }
        }

        CrawlResult execute(Collection<String> seeds, int threads) {
            List<String> normalizedSeeds = new ArrayList<>();
            for (String s : seeds) {
                String u = UrlNormalizer.normalize(s);
                if (u != null) {
                    normalizedSeeds.add(u);
                }
            }
            List<Node> seedNodes = new ArrayList<>();
            lockGlobal();
            try {
                discover(normalizedSeeds, 0, seedNodes);
                frontier.addSeeds(seedNodes);
            } finally {
                unlockGlobal();
            }

            List<Thread> workers = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Thread t = new Thread(this::workLoop, "crawler-worker-" + i);
                t.setDaemon(true);
                workers.add(t);
                t.start();
            }
            boolean interrupted = false;
            for (Thread t : workers) {
                while (true) {
                    try {
                        t.join();
                        break;
                    } catch (InterruptedException e) {
                        interrupted = true;          // caller wants out: stop politely, keep joining
                        frontier.stop();
                    }
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }

            for (Node n : frontier.drainRetries()) {
                failed.putIfAbsent(n.url, "abandoned: crawl stopped while waiting for a retry");
            }
            Frontier.Snapshot snap = frontier.snapshot();
            finalStatus = snap.stopped() ? CrawlResult.Status.STOPPED : CrawlResult.Status.COMPLETED;
            endNanos = System.nanoTime();
            return new CrawlResult(finalStatus, Set.copyOf(succeeded), Map.copyOf(failed), stats(),
                    snap.budgetExhausted());
        }

        void workLoop() {
            try {
                Node node;
                while ((node = frontier.take()) != null) {
                    process(node);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /*
         * In the single-global-lock version, lockGlobal()/unlockGlobal() put every access to shared
         * data behind the one global lock. In our design they do nothing, and each piece of shared
         * data is protected by its own mechanism (see DESIGN.md). The fetch itself never holds a lock.
         */
        void process(Node node) {
            node.attempts++;                      // confined to this worker: no lock needed
            lockGlobal();
            try {
                requests.increment();
            } finally {
                unlockGlobal();
            }
            List<Node> discovered = new ArrayList<>();
            try {
                FetchResponse response = fetcher.fetch(node.url, options.fetchTimeoutMs(),
                        sendNanos -> frontier.onSend(node, sendNanos));
                List<String> links = normalizeLinks(node.url, response.links());   // local work
                lockGlobal();
                try {
                    int depth;
                    synchronized (node) {
                        node.links = links;
                        node.state = Node.State.DONE;
                        depth = node.depth;       // read under the same lock: see discover()
                    }
                    if (depth < maxDepth) {
                        discover(links, depth + 1, discovered);
                    }
                    succeeded.add(node.url);
                    frontier.complete(node, Frontier.Outcome.SUCCESS, 0, discovered);
                } finally {
                    unlockGlobal();
                }

            } catch (FetchException e) {
                lockGlobal();
                try {
                    errors.increment();
                    if (e.retryable() && node.attempts <= options.maxRetries()) {
                        retries.increment();
                        long delay = TimeUnit.MILLISECONDS.toNanos(options.retryDelayMs(node.attempts));
                        if (!frontier.complete(node, Frontier.Outcome.RETRY, delay, discovered)) {
                            markFailed(node, "abandoned: crawl stopped while waiting for a retry");
                        }
                    } else {
                        markFailed(node, e.getMessage() + " after " + node.attempts + " attempt(s)");
                        frontier.complete(node, Frontier.Outcome.GAVE_UP, 0, discovered);
                    }
                } finally {
                    unlockGlobal();
                }

            } catch (RuntimeException e) {       // a bug must not hang the crawl: count it and move on
                lockGlobal();
                try {
                    errors.increment();
                    markFailed(node, "unexpected error: " + e);
                    frontier.complete(node, Frontier.Outcome.GAVE_UP, 0, discovered);
                } finally {
                    unlockGlobal();
                }
            }
        }

        void markFailed(Node node, String reason) {
            synchronized (node) {
                node.state = Node.State.FAILED;
            }
            failed.put(node.url, reason);
        }

        /**
         * Claims every URL that has not been seen before and adds its new Node
         * to {@code out}.
         *
         * <p>
         * <b>The visited race.</b> {@code putIfAbsent} checks and inserts in
         * one atomic step, so when two workers find the same link at the same
         * moment exactly one of them gets {@code null} back and becomes the
         * owner. The naive version (contains, then put) has a gap between the
         * two calls in which both workers can see "not visited" and both fetch
         * the page.
         *
         * <p>
         * <b>Depth with many threads.</b> With a depth limit, threads can find
         * a page through a long path first and through a short path later. We
         * keep the shortest depth; if a page was already downloaded and its
         * depth shrinks, its stored links are explored again from the new depth
         * (without fetching it again). So 1 thread and 32 threads always find
         * the same set of pages.
         */
        void discover(List<String> urls, int depth, List<Node> out) {
            ArrayDeque<Link> work = new ArrayDeque<>();
            for (String u : urls) {
                work.push(new Link(u, depth));
            }
            while (!work.isEmpty()) {
                Link item = work.pop();
                String url = item.url();
                int d = item.depth();
                if (d > maxDepth) {
                    continue;
                }

                Node fresh = new Node(url, UrlNormalizer.hostOf(url), d);
                Node existing;
                if (options.naiveVisitedCheck()) {
                    if (!visited.containsKey(url)) {            // check ...
                        widenRaceWindow();
                        visited.put(url, fresh);                // ... then insert: NOT atomic
                        out.add(fresh);
                        continue;
                    }
                    existing = visited.get(url);
                } else {
                    existing = visited.putIfAbsent(url, fresh); // check AND insert, atomically
                    if (existing == null) {
                        out.add(fresh);
                        continue;
                    }
                }

                if (!trackDepth) {
                    continue;                      // no depth limit: depth doesn't matter

                                }List<String> again = null;
                synchronized (existing) {
                    if (d < existing.depth) {
                        existing.depth = d;
                        if (existing.state == Node.State.DONE) {
                            again = existing.links;
                        }
                    }
                }
                if (again != null && d < maxDepth) {
                    for (String l : again) {
                        work.push(new Link(l, d + 1));
                    }
                }
            }
        }

        List<String> normalizeLinks(String base, List<String> rawLinks) {
            Set<String> out = new LinkedHashSet<>();
            for (String raw : rawLinks) {
                String u = UrlNormalizer.normalize(base, raw);
                if (u != null) {
                    out.add(u);
                }
            }
            return List.copyOf(out);
        }

        CrawlStats stats() {
            Frontier.Snapshot s = frontier.snapshot();
            long end = endNanos;
            long elapsed = TimeUnit.NANOSECONDS.toMillis((end == 0 ? System.nanoTime() : end) - startNanos);
            String state;
            if (finalStatus != null) {
                state = finalStatus == CrawlResult.Status.STOPPED ? "STOPPED" : "FINISHED"; 
            }else if (s.stopped()) {
                state = "STOPPING"; 
            }else if (s.paused()) {
                state = "PAUSED"; 
            }else {
                state = "RUNNING";
            }
            return new CrawlStats(state, elapsed, s.started(), succeeded.size(), failed.size(),
                    requests.sum(), errors.sum(), retries.sum(), s.queued() + s.waitingForRetry(),
                    s.inFlight(), s.dropped());
        }
    }

    /**
     * A URL found at a given distance from the seeds.
     */
    private record Link(String url, int depth) {

    }

    /**
     * Only used by the naive mode: a short pause between "check" and "insert",
     * so the race that exists in that code shows up reliably in a demo instead
     * of once in a blue moon.
     */
    private static void widenRaceWindow() {
        LockSupport.parkNanos(200_000);
    }
}
