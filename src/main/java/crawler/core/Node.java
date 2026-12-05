package crawler.core;

import java.util.List;

/**
 * Everything the crawler knows about one URL. There is exactly one Node per URL
 * (the visited map guarantees it), and it lives for the whole crawl.
 */
final class Node {

    enum State { QUEUED, DONE, FAILED }

    final String url;
    final String host;
    /** Depth at which this URL was first discovered (used for queue order). */
    final int discoveredDepth;

    // ---- guarded by synchronized(this): can be touched by any worker that finds a link to this URL
    /** Shortest known link distance from a seed. Can shrink if a shorter path is found later. */
    int depth;
    State state = State.QUEUED;
    /** Normalized outgoing links, kept after a successful fetch (needed if depth shrinks later). */
    List<String> links = List.of();

    // ---- only touched by the one worker currently holding this node (handed over via the Frontier lock)
    int attempts;

    // ---- guarded by the Frontier lock
    /** Has the current attempt's request actually gone out? (see Frontier.onSend) */
    boolean sent;

    Node(String url, String host, int depth) {
        this.url = url;
        this.host = host;
        this.discoveredDepth = depth;
        this.depth = depth;
    }

    @Override
    public String toString() {
        return url;
    }
}
