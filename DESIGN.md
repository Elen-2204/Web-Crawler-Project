# Design: concurrent web crawler

This document is the system diagram for the defense. It shows the components, the threads,
**every piece of shared data and what protects it**, the synchronization choices compared with the
alternatives we rejected, and why the design has no data race and cannot deadlock.

---

## 1. Components and interfaces

```mermaid
flowchart LR
    subgraph App["Applications (crawler.app)"]
        Main["Main<br/>demo + load generator"]
        Bench["Benchmark"]
        Report["RequirementsReport"]
    end
    subgraph Core["Crawl engine (crawler.core)"]
        Crawler["Crawler<br/>API: crawl, pause, resume, stop, stats"]
        Frontier["Frontier<br/>per-host queues, politeness,<br/>retries, termination"]
        Norm["UrlNormalizer"]
        Node["Node<br/>one object per URL"]
    end
    subgraph Web["Web (crawler.web)"]
        Fetcher[["Fetcher interface<br/>fetch(url, timeout, onSend)"]]
        FakeWeb[("FakeWeb<br/>generated web + server access log")]
    end
    Verifier["FetchLogVerifier<br/>invariant checker"]

    Main --> Crawler
    Bench --> Crawler
    Report --> Crawler
    Crawler --> Frontier
    Crawler --> Norm
    Frontier --> Node
    Crawler -->|fetch| Fetcher
    FakeWeb -. implements .-> Fetcher
    Verifier -->|reads access log| FakeWeb
    Main --> Verifier
    Report --> Verifier
```

| Interface | Methods | Used by |
|---|---|---|
| `Crawler` (public API) | `crawl(seeds, maxPages, maxDepth, threads)`, `pause()`, `resume()`, `stop()`, `stats()` | applications, tests |
| `Frontier` (internal) | `addSeeds`, `take`, `onSend`, `complete`, `pause`, `resume`, `stop`, `snapshot` | `Crawler` only |
| `Fetcher` | `fetch(url, timeoutMs, onSend)`: blocks for the request, calls `onSend` at the real send time | `Crawler`; implemented by `FakeWeb` (a real HTTP client could replace it) |
| `FetchLogVerifier` | `verify(web, expected, maxRetries, maxPerHost, politenessMs)` | tests, `Main`, `RequirementsReport` |

---

## 2. Threads and where they meet

```mermaid
flowchart LR
    subgraph T["Threads"]
        direction TB
        Caller["Caller thread<br/>crawl(): claims seeds,<br/>starts workers, joins them"]
        Workers["Worker threads 1..N<br/>loop: take, fetch,<br/>discover, complete"]
        Control["Control threads<br/>pause, resume, stop, stats"]
    end

    subgraph S["Shared data [what protects it]"]
        direction TB
        RunRef[("current crawl, last crawl<br/>[AtomicReference, volatile]")]
        V[("visited: URL to Node<br/>[ConcurrentHashMap.putIfAbsent]")]
        F[("Frontier state: host queues, ready line,<br/>sleeping heap, retry heap, pending, flags<br/>[one ReentrantLock + Condition]")]
        N[("Node depth, state, links<br/>[synchronized on that Node]")]
        R[("succeeded, failed<br/>[concurrent set and map]")]
        C[("requests, errors, retries<br/>[LongAdder]")]
    end

    Caller -->|compareAndSet| RunRef
    Caller -->|claim seeds| V
    Caller -->|addSeeds| F
    Workers -->|putIfAbsent| V
    Workers -->|take, onSend, complete| F
    Workers -->|store links, lower depth| N
    Workers -->|add| R
    Workers -->|increment| C
    Control -->|read| RunRef
    Control -->|pause, resume, stop, snapshot| F
    Control -->|read| R
    Control -->|read| C
```

**Where two threads can meet** (each line of the table below is one such place):

| Shared data | Threads that touch it | Protected by | Why it is safe |
|---|---|---|---|
| Frontier: host map, per-host queues, ready line, sleeping heap, retry heap, `pending`, `inFlight`, `started`, `paused`, `stopped` | caller (`addSeeds`), every worker (`take`, `onSend`, `complete`), control threads (`pause`, `resume`, `stop`, `snapshot`) | one `ReentrantLock` with one `Condition` | every read and write is between `lock()` and `finally unlock()`. Values that must agree (for example `pending` and the queues) always change together in one locked step. |
| `Node.sent` (has this attempt been sent?) | the worker inside `fetch` (via `onSend`) and the Frontier | the Frontier lock | only read and written inside Frontier methods |
| `visited` map (URL → Node) | caller (seeds) and every worker | `ConcurrentHashMap.putIfAbsent` | check and insert are one atomic step: exactly one thread gets `null` and owns the URL |
| `Node.depth`, `Node.state`, `Node.links` | the worker that fetched the page, and any worker that later finds a shorter path to it | `synchronized (node)` | lowering the depth and reading the stored links happen together, so no update is lost |
| `Node.attempts` | only the worker currently holding the node | thread confinement | ownership passes through `take()` / `complete()` under the Frontier lock, which also makes the value visible to the next owner |
| `Node.url`, `host`, `discoveredDepth`, `CrawlerOptions` | all threads | `final` / immutable record | never change after construction |
| `succeeded` set, `failed` map | workers write; caller and `stats()` read | concurrent collections | each add is thread-safe; readers only need a live count |
| `requests`, `errors`, `retries` | workers increment; `stats()` reads | `LongAdder` | increments never get lost; contention is spread over cells |
| `running`, `lastRun` | caller and control threads | `AtomicReference.compareAndSet`, `volatile` | only one crawl can run at a time; `stats()` always sees the latest crawl |
| `endNanos`, `finalStatus` | caller writes; `stats()` reads | `volatile` | written once at the end, visible to every reader |
| FakeWeb page graph | all workers (read only) | built in the constructor, never changed | safely published through a `final` field |
| FakeWeb access log and counters (the test side) | all workers | `ConcurrentLinkedQueue`, `ConcurrentHashMap` of `AtomicInteger` | the server's own record is thread-safe, so the checker can trust it |

---

## 3. One worker iteration: which lock is held when

```mermaid
sequenceDiagram
    autonumber
    participant W as Worker thread
    participant F as Frontier (one lock)
    participant WEB as Fetcher (FakeWeb)
    participant V as visited map
    participant N as Node (own monitor)

    W->>F: take() - lock held, then released
    Note over F: picks a READY host, marks it starting.<br/>The page stays counted in pending.
    W->>WEB: fetch(url) - no lock held
    WEB->>F: onSend(sendTime) - lock held briefly
    Note over F: the host's 100 ms gap starts at the real send time
    WEB-->>W: links, after 10 to 300 ms
    W->>N: synchronized(node): store links, read depth
    loop each link on the page
        W->>V: putIfAbsent(url, newNode) - atomic
        alt returned null
            Note over W: this worker owns the new URL
        else already known, and this path is shorter
            W->>N: synchronized(existing): lower its depth
        end
    end
    W->>F: complete(node, newNodes) - lock held
    Note over F: 1. add the new pages: pending + k<br/>2. remove this page: pending - 1<br/>3. signalAll()
```

Notice that **no step holds two locks**: the Frontier lock and the node monitors are always taken one
at a time, and nothing is locked while the worker waits for the network.

---

## 4. Per-host scheduling inside the Frontier

Each host is always in exactly one of three places. Workers only ever receive URLs from READY hosts,
so no worker waits for a particular host.

```mermaid
stateDiagram-v2
    direction LR
    [*] --> OUT: host first seen
    OUT --> READY: has a queued URL, fewer than 2 running,<br/>last request sent, 100 ms passed
    OUT --> SLEEPING: same, but 100 ms not passed yet
    SLEEPING --> READY: next allowed time reached
    READY --> OUT: take() hands out one URL
```

| Place | Data structure | Meaning |
|---|---|---|
| READY | round-robin queue (`ArrayDeque`) | may be served now; after one URL the host goes to the back, so no host is starved |
| SLEEPING | heap ordered by next allowed time (`PriorityQueue`) | waiting for its 100 ms gap; workers sleep with `awaitNanos` exactly until the earliest one |
| OUT | (in neither) | its request is not sent yet, or it has 2 requests running, or it has no queued URL |

The decision is made by one function, `schedule(host)`, called under the lock whenever something
changes for that host: a URL is added, a request is sent (`onSend`), or a fetch completes.

---

## 5. Synchronization choices and the alternatives we rejected

| Decision | Our choice | Rejected alternative | Why we rejected it |
|---|---|---|---|
| Frontier state | **one `ReentrantLock` + `Condition`** for all scheduling state | a lock per host plus a concurrent ready queue | `pending`, the `maxPages` budget and the READY/SLEEPING membership span all hosts. Updating them with per-host locks needs several locks in one step, which brings lock ordering and deadlock risk. The single lock is not a bottleneck: with a 0 ms network the crawler handles 112,036 pages/s (NFR-4), while the real limit is a few hundred. |
| Same, coarser | one lock for the Frontier only | **one global lock around everything** (visited set, nodes, counters and Frontier) | simplest to reason about, but every link check of every worker queues behind the same lock as scheduling. Measured in `lock-benchmark-results.md`: with a real network both versions are equally fast (within 1 %), because a lock is held for microseconds while a fetch takes about 155 ms; with a 0 ms network the global-lock version is up to 57 % slower (16 threads), because all workers queue for one lock. |
| Handing out work | the Frontier hands out **only URLs whose host is allowed now** | one shared `BlockingQueue` of URLs; a worker that gets a busy host sleeps | a slow host would capture all workers while they sleep on its URLs. And `BlockingQueue.take()` blocks forever on an empty queue, so it can't tell "done" from "waiting". |
| Waiting | `Condition.await` / `awaitNanos` until the next event | `Thread.sleep` polling or busy waiting | polling wastes CPU and reacts late. With conditions, 64 threads use about 10 % of one core (NFR-9). |
| Visited set | `ConcurrentHashMap.putIfAbsent` | `containsKey`, then `put` (our naive mode) | a check-then-act race: two threads both see "not there". Naive mode fetched 73 URLs twice; the atomic version 0. |
| Termination | **one `pending` counter**: new pages added before the finished page is removed, in one locked step | checking "queue empty" and "nobody busy" separately, or stopping after an idle timeout | separate checks can both be true at different moments while a worker is about to add links, so the crawl ends too early; a timeout either waits needlessly or stops too early. |
| Statistics | `LongAdder` | a `synchronized` counter | counters are written by every worker on every request; `LongAdder` avoids making them a contention point. Readers only need a live value. |

---

## 6. Why there is no data race

* **Exactly once per URL:** a URL is claimed only through `visited.putIfAbsent`, and only the thread
  that gets `null` queues it. URLs are normalized first, so different spellings are one key.
* **Politeness:** the per-host counters (`active`, `starting`, `nextAllowedNanos`) are read and
  written only under the Frontier lock, so two workers can never both see "slot free".
* **Exact `maxPages`:** pages are counted when a first attempt is handed out, under the same lock that
  hands it out, so the 1,000th hand-out is the last one.
* **Exact finish (the main invariant):** `pending` = queued + being fetched + waiting for a retry.
  `pending == 0` happens **if and only if** no work exists anywhere. A page being fetched is still
  counted, and its new pages are added before it is removed. So `pending` can't reach 0 while a
  worker is about to add links, and once it is 0 it can never grow again.
* **Visibility (Java memory model):** every hand-over of shared data goes through a lock release and
  acquire, a `volatile` field, an atomic class or a concurrent collection, each of which creates a
  happens-before edge. `Thread.start()` publishes the seeds to the workers, and `Thread.join()` makes
  all worker writes visible to the caller before it builds the result.
* **Checked, not just argued:** `FetchLogVerifier` checks these invariants from FakeWeb's own access
  log (no URL twice, at most 2 at once per host, gaps of at least 100 ms, the exact reachable set):
  343 crawls and 79,919 requests, 0 violations.

---

## 7. Why the design cannot deadlock

A deadlock needs threads that **hold one lock while waiting for another**, in a cycle. In our code no
thread ever holds two locks at the same time:

| Where | Lock taken | Does it take another lock while holding it? |
|---|---|---|
| Every `Frontier` method | the Frontier lock | **No.** It only touches Frontier fields and `Node.sent`; it never calls the fetcher, the normalizer or `synchronized (node)`. |
| `Crawler.process`: store links | that node's monitor | **No.** Field reads and writes only. |
| `Crawler.discover`: lower a depth | the other node's monitor | **No.** `putIfAbsent` happens before, outside the block. |
| `Crawler.markFailed` | that node's monitor | **No.** |
| `ConcurrentHashMap` internals | a bin lock inside one call | **No.** No code of ours runs inside it. |

Waiting also never happens while holding a lock: workers wait only in `Condition.await`, which
**releases** the Frontier lock while waiting, and the caller waits in `join()` holding nothing.
`onSend` is called from inside `fetch` while the worker holds no lock. So a waiting cycle is impossible.

**No lost wake-up:** every change that can create work or end the crawl (`addSeeds`, `onSend`,
`complete`, `resume`, `stop`) calls `signalAll()` while holding the lock. Events that only depend on
time (a host's 100 ms gap ending, a retry becoming due) are covered because waiting workers use
`awaitNanos` up to the earliest such moment. After waking, a worker always re-checks the state in a
loop, so spurious wake-ups are harmless.

---

## 8. What happens if a thread dies

| Where the worker dies | Locks | Effect |
|---|---|---|
| Inside a `Frontier` method | the lock is released by `finally unlock()` | other threads continue, but the step may be half done (for example new pages added, finished page not removed). |
| Inside a `synchronized (node)` block | the monitor is released automatically | the node may be half updated; harmless for other threads. |
| During `fetch`, or anywhere between `take()` and `complete()`, from a `RuntimeException` | none held | caught: the page is marked failed and `complete()` is still called, so the crawl continues. |
| Same place, from an `Error` (for example `OutOfMemoryError`) | none held | **Known limitation:** `complete()` is never called, so that page stays counted in `pending`, which never reaches 0, and `crawl()` waits forever. Fix: call `complete()` in a `finally` block so every page taken is always completed. |

---

## 9. How the "Learn on your own" topics changed the design

| Topic | What it changed |
|---|---|
| Termination detection | Replaced "queue empty means done" with the `pending` counter: count work until it is completely finished, and add new work before removing the old. This is the single-machine form of counting outstanding work, as in the Dijkstra–Scholten algorithm. |
| URL normalization | `UrlNormalizer` runs before the visited check and applies only the safe rules of RFC 3986 section 6. FakeWeb has its own separate canonicalizer, so a normalization bug shows up as a duplicate in the server log. |
| Per-host rate limiting | Instead of workers sleeping on a busy host, the Frontier keeps per-host queues plus a heap of "next allowed time", like the Mercator crawler design. The 100 ms gap is measured from the real send time (`onSend`), after the server log showed one gap of 99.94 ms. |
