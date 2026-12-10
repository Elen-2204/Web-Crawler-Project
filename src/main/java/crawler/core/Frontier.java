package crawler.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The URL frontier: the crawler's to-do list, and the only place that decides
 * <i>which</i> URL a worker gets next and <i>when</i>.
 *
 * <h2>Shape</h2>
 * Every host has its own small queue ({@link HostState}). Hosts that may be served right now sit
 * in a round-robin line ({@code ready}); hosts that must wait for their 100 ms gap sit in a
 * time-ordered heap ({@code sleeping}); hosts that already have 2 requests running sit in neither.
 * Failed fetches wait in {@code retries} until their back-off delay is over.
 *
 * <h2>Why workers never block on a slow or busy host</h2>
 * A worker asks {@link #take()} for work and only ever receives a URL whose host is allowed
 * <i>right now</i>. If no host is allowed, the worker sleeps exactly until the earliest moment one
 * becomes allowed (or until something changes). Nobody holds a slot while waiting for a host.
 *
 * <h2>How we know the crawl is finished</h2>
 * {@code pending} counts every URL that is queued, being fetched, or waiting for a retry.
 * A worker adds the links it found <b>before</b> it subtracts its own page, inside the same locked
 * step. So {@code pending} can only reach 0 when the queue is empty <b>and</b> no fetch is in
 * progress, and once it is 0 nobody can make it grow again. That is the exact finish line.
 *
 * <p>All state is guarded by one lock. Fetches take 10-300 ms while a locked step takes microseconds,
 * so a single lock is simple and far from being a bottleneck.
 */
final class Frontier {

    enum Outcome { SUCCESS, GAVE_UP, RETRY }

    /** A queued first attempt; the depth is copied so the queue order never changes underneath us. */
    private record Entry(Node node, int depth, long seq) {
    }

    private record Retry(Node node, long dueNanos) {
    }

    private static final class HostState {
        final String name;
        final Queue<Entry> fresh;                         // first attempts
        final ArrayDeque<Node> retryReady = new ArrayDeque<>();   // retries whose delay is over
        int active;                 // requests granted and not yet completed
        boolean starting;           // granted, but the request has not been sent yet
        long nextAllowedNanos;      // earliest start time for the next request (politeness)
        boolean scheduled;          // currently in `ready` or `sleeping`

        HostState(String name, boolean shallowFirst) {
            this.name = name;
            this.fresh = shallowFirst
                    ? new PriorityQueue<>(Comparator.comparingInt(Entry::depth).thenComparingLong(Entry::seq))
                    : new ArrayDeque<>();
        }

        boolean hasWork() {
            return !retryReady.isEmpty() || !fresh.isEmpty();
        }
    }

    /** A consistent picture of the frontier, for stats. */
    record Snapshot(int queued, int waitingForRetry, int inFlight, long started, long dropped,
                    long pending, boolean paused, boolean stopped, boolean budgetExhausted) {
    }

    private final ReentrantLock lock;
    private final Condition changed;

    private final Map<String, HostState> hosts = new HashMap<>();
    private final ArrayDeque<HostState> ready = new ArrayDeque<>();
    private final PriorityQueue<HostState> sleeping =
            new PriorityQueue<>(Comparator.comparingLong(h -> h.nextAllowedNanos));
    private final PriorityQueue<Retry> retries = new PriorityQueue<>(Comparator.comparingLong(Retry::dueNanos));

    private final long maxPages;
    private final int maxPerHost;
    private final long politenessNanos;
    private final boolean shallowFirst;

    private long pending;         // queued + in flight + waiting for retry
    private int queued;           // in host queues (fresh + retryReady)
    private int waitingForRetry;  // in `retries`
    private int inFlight;
    private long started;         // distinct URLs whose first fetch was granted
    private long dropped;         // URLs not fetched because of maxPages or stop
    private long seq;
    private boolean paused;
    private boolean stopped;
    private boolean budgetExhausted;

    Frontier(long maxPages, int maxPerHost, long politenessMs, boolean shallowFirst) {
        this(maxPages, maxPerHost, politenessMs, shallowFirst, new ReentrantLock());
    }

    /**
     * @param lock the lock that guards all frontier state. Normally a private
     * lock; in the single-global-lock version the Crawler passes the one global
     * lock it also uses for every other piece of shared data.
     */
    Frontier(long maxPages, int maxPerHost, long politenessMs, boolean shallowFirst, ReentrantLock lock) {
        this.lock = lock;
        this.changed = lock.newCondition();
        this.maxPages = maxPages;
        this.maxPerHost = maxPerHost;
        this.politenessNanos = TimeUnit.MILLISECONDS.toNanos(politenessMs);
        this.shallowFirst = shallowFirst;
    }

    // ------------------------------------------------------------------ adding work

    /** Adds the start pages. */
    void addSeeds(List<Node> seeds) {
        lock.lock();
        try {
            enqueueLocked(seeds, System.nanoTime());
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void enqueueLocked(List<Node> nodes, long now) {
        for (Node n : nodes) {
            if (stopped || budgetExhausted) {        // will never be fetched: don't count it
                dropped++;
                continue;
            }
            HostState h = hosts.computeIfAbsent(n.host, name -> new HostState(name, shallowFirst));
            h.fresh.add(new Entry(n, n.discoveredDepth, seq++));
            queued++;
            pending++;
            schedule(h, now);
        }
    }

    // ------------------------------------------------------------------ handing out work

    /**
     * Blocks until a URL may be fetched right now, and returns it.
     * Returns {@code null} when the crawl is over (finished or stopped): the worker should exit.
     */
    Node take() throws InterruptedException {
        lock.lock();
        try {
            while (true) {
                if (stopped || pending == 0) return null;
                long now = System.nanoTime();
                if (!paused) {
                    promoteDueRetries(now);
                    while (!sleeping.isEmpty() && sleeping.peek().nextAllowedNanos <= now) {
                        ready.addLast(sleeping.poll());
                    }
                    HostState h;
                    while ((h = ready.pollFirst()) != null) {
                        h.scheduled = false;
                        Node node = h.retryReady.pollFirst();
                        boolean firstAttempt = false;
                        if (node == null) {
                            Entry e = h.fresh.poll();
                            if (e == null) continue;          // queue was emptied meanwhile (maxPages)
                            node = e.node();
                            firstAttempt = true;
                        }
                        queued--;
                        if (firstAttempt) {
                            started++;
                            if (started >= maxPages) exhaustBudgetLocked();
                        }
                        h.active++;
                        h.starting = true;                    // host is blocked until onSend()
                        node.sent = false;
                        inFlight++;
                        return node;
                    }
                }
                long wait = paused ? -1 : nanosUntilNextEvent(now);
                if (wait < 0) changed.await();
                else changed.awaitNanos(wait);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Called by the fetcher at the exact moment the request goes out. From this moment the host's
     * 100 ms gap is measured, so the gap is guaranteed between real request starts.
     */
    void onSend(Node node, long sendNanos) {
        lock.lock();
        try {
            if (node.sent) return;               // only the first call counts
            node.sent = true;
            HostState h = hosts.get(node.host);
            h.starting = false;
            h.nextAllowedNanos = sendNanos + politenessNanos;
            schedule(h, System.nanoTime());
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * A worker is done with a node.
     *
     * @param discovered new URLs found on the page; added <b>before</b> the page itself stops counting
     * @return {@code false} only if a retry was requested but refused because the crawl was stopped
     */
    boolean complete(Node node, Outcome outcome, long retryDelayNanos, List<Node> discovered) {
        lock.lock();
        try {
            long now = System.nanoTime();
            HostState h = hosts.get(node.host);
            h.active--;
            inFlight--;
            // The request never went out (e.g. a malformed URL). Check the NODE, not the host:
            // the host's "starting" flag may belong to another request granted in the meantime,
            // and resetting the gap from that one's grant time would break the 100 ms rule.
            if (!node.sent) {
                node.sent = true;
                h.starting = false;
                h.nextAllowedNanos = now + politenessNanos;
            }

            enqueueLocked(discovered, now);      // 1) children first ...

            boolean accepted = true;             // 2) ... then the page itself
            if (outcome == Outcome.RETRY && !stopped) {
                retries.add(new Retry(node, now + retryDelayNanos));
                waitingForRetry++;
            } else {
                if (outcome == Outcome.RETRY) accepted = false;
                pending--;
            }
            schedule(h, now);
            changed.signalAll();                 // wakes waiting workers; also announces pending == 0
            return accepted;
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ control

    void pause() {
        withLock(() -> paused = true);
    }

    void resume() {
        withLock(() -> paused = false);
    }

    void stop() {
        withLock(() -> stopped = true);
    }

    /** After a stop: the URLs that were still waiting for a retry. */
    List<Node> drainRetries() {
        lock.lock();
        try {
            List<Node> list = new ArrayList<>();
            for (Retry r : retries) list.add(r.node());
            retries.clear();
            waitingForRetry = 0;
            return list;
        } finally {
            lock.unlock();
        }
    }

    Snapshot snapshot() {
        lock.lock();
        try {
            return new Snapshot(queued, waitingForRetry, inFlight, started, dropped, pending,
                    paused, stopped, budgetExhausted);
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ internals (lock held)

    /** Puts the host in line if it has work and is allowed another request. */
    private void schedule(HostState h, long now) {
        if (h.scheduled || h.starting || h.active >= maxPerHost || !h.hasWork()) return;
        h.scheduled = true;
        if (now >= h.nextAllowedNanos) ready.addLast(h);   // round-robin: back of the line
        else sleeping.add(h);
    }

    private void promoteDueRetries(long now) {
        while (!retries.isEmpty() && retries.peek().dueNanos() <= now) {
            Node n = retries.poll().node();
            waitingForRetry--;
            HostState h = hosts.get(n.host);
            h.retryReady.addLast(n);
            queued++;
            schedule(h, now);
        }
    }

    /** maxPages reached: nothing new will ever be started, so drop all queued first attempts. */
    private void exhaustBudgetLocked() {
        budgetExhausted = true;
        for (HostState h : hosts.values()) {
            int n = h.fresh.size();
            h.fresh.clear();
            queued -= n;
            pending -= n;
            dropped += n;
        }
    }

    /** Nanoseconds until a sleeping host wakes or a retry is due; -1 if nothing is scheduled. */
    private long nanosUntilNextEvent(long now) {
        long next = Long.MAX_VALUE;
        if (!sleeping.isEmpty()) next = Math.min(next, sleeping.peek().nextAllowedNanos);
        if (!retries.isEmpty()) next = Math.min(next, retries.peek().dueNanos());
        return next == Long.MAX_VALUE ? -1 : Math.max(1, next - now);
    }

    private void withLock(Runnable r) {
        lock.lock();
        try {
            r.run();
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
