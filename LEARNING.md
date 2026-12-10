# Learn on your own: our log

The assignment listed three topics to study on our own: **termination detection**, **URL
normalization** and **per-host rate limiting**. For each one: what we learned, where from, and how it
changed our design. At the end: our research on **race detectors for Java**, and the lessons we
learned from our own bugs.

---

## 1. Termination detection

**The question.** With many workers, when is the crawl really finished? "The queue is empty" is not
enough: another worker may be fetching a page right now and be about to add 50 new links.

**What we learned.**
* With one thread, "queue empty" = done. With many threads, an empty queue only means "no work
  waiting"; work can still be *in progress*, and in-progress work can create new work.
* Checking "queue empty" and "nobody busy" as two separate checks is a race: both can be true at
  different moments without ever being true at the same moment.
* The standard idea is to **count outstanding work**. Dijkstra and Scholten (1980) count unfinished
  work in a distributed computation; it is finished exactly when the count returns to zero. The key
  rule: a task that creates new work counts the new work *before* it reports itself as finished.
* Waiting threads should sleep on a condition variable and be woken when the state changes, not poll.

**How it changed our design.**
* We replaced "queue empty = done" with one counter, `pending` = queued + being fetched + waiting
  for a retry, changed only under the Frontier lock.
* `complete()` adds the new pages **before** removing the finished page, in one locked step. So
  `pending` reaches 0 only when nothing is queued and nothing is running, and then it can never grow
  again.
* Idle workers wait on a `Condition`. Every completion calls `signalAll()`, so when the last page
  finishes, all workers wake up, see `pending == 0` and exit.

**How we checked it.** 300 tiny crawls with random sizes and 1–32 threads, with no politeness and
0–2 ms pages, so workers finish at almost the same instant (the worst case). All 300 ended with every
reachable page fetched; none ended early and none hung (FR-12). `crawl()` returns a few milliseconds
after the last fetch ends (NFR-8).

**Sources.**
* E. W. Dijkstra, C. S. Scholten, "Termination detection for diffusing computations",
  *Information Processing Letters* 11(1), 1980.
* B. Goetz et al., *Java Concurrency in Practice*, 2006: chapter 7 (cancellation and shutdown) and
  chapter 14 (condition queues).
* Java API documentation: `java.util.concurrent.locks.Condition`.

---

## 2. URL normalization

**The question.** `./5`, `HTTP://SITE01.TEST:80/page/5#top` and `http://site01.test/page/5` are the
same page. The visited set compares strings, so without normalization the same page is fetched
several times.

**What we learned.**
* RFC 3986 defines the parts of a URL and how to resolve a relative link against the page it was
  found on (section 5).
* Section 6 lists normalizations that are **safe** because they never change which resource is meant:
  lower-casing the scheme and host, removing default ports (`:80`, `:443`), removing `.` and `..` path
  segments, and an empty path meaning `/`.
* The `#fragment` is never sent to the server, so it can always be removed.
* Some "normalizations" are **not safe** in general: removing a trailing slash, removing `www.`, or
  reordering query parameters can point to a different page on some servers. So we don't do them.

**How it changed our design.**
* `UrlNormalizer` runs **before** the visited check, so every spelling becomes one key.
* It applies only the safe rules and rejects non-web links (`mailto:`, `javascript:`).
* FakeWeb has its **own, separate** canonicalizer. If our normalizer has a bug, the server sees the
  same page requested twice, and the checker reports a duplicate.

**How we checked it.** A web where 100 % of links are written in a messy way: 0 duplicate fetches
(FR-5), plus unit tests for each rule (`UrlNormalizerTest`).

**Sources.**
* RFC 3986, *Uniform Resource Identifier (URI): Generic Syntax*, sections 5 and 6.
* Java API documentation: `java.net.URI` (`resolve`, `normalize`).

---

## 3. Per-host rate limiting

**The question.** How do you keep "at most 2 requests at once and at least 100 ms apart" **per host**
without workers sitting idle, and without one slow host blocking everyone?

**What we learned.**
* The simple way, where a worker takes a URL and sleeps if its host is busy, wastes workers. Worse, a
  slow host can capture every worker while they all wait for it.
* Classic crawler designs such as **Mercator** (Heydon and Najork) solve this with **one queue per
  host** plus a **heap ordered by "next time this host may be contacted"**. A worker only ever takes a
  URL from a host that is allowed right now.
* The general idea is a rate limiter; token bucket and leaky bucket are common versions. Our rule
  ("one request per 100 ms, at most 2 at once") is a simple per-host limiter.
* Real crawlers also follow `robots.txt` (RFC 9309), which tells crawlers which paths they may visit.

**How it changed our design.**
* The Frontier keeps each host in exactly one place: **READY** (round-robin line), **SLEEPING**
  (heap by next allowed time) or **OUT** (busy, or nothing queued). Workers only receive URLs from
  READY hosts; if none is ready, they sleep exactly until the earliest one is.
* Round-robin gives fairness: a host with 2,000 pages can't push out a host with 10.
* The 100 ms gap is measured from the moment the request is **really sent** (`onSend`), not from when
  a worker picked the URL. See lesson 2 below.

**How we checked it.** The server log never shows 3 requests at once to one host, and the smallest
gap is 100.0 ms (FR-8, FR-9). A host 60× slower than the others did not slow them down (NFR-5). Small
hosts were finished in about 1 s next to a 2,000-page host (NFR-6).

**Sources.**
* A. Heydon, M. Najork, "Mercator: A scalable, extensible Web crawler", *World Wide Web* 2(4), 1999.
* C. Manning, P. Raghavan, H. Schütze, *Introduction to Information Retrieval*, 2008, chapter 20
  (Web crawling: the URL frontier).
* RFC 9309, *Robots Exclusion Protocol*, 2022.

---

## 4. Race detectors for Java

**The question.** The exam asks for the invariant checker to run "under the race detector". Go has a
built-in one (`go test -race`). What does Java have?

**What we found.**
* **The standard JDK has no built-in race detector** like Go's `-race`.
* Go's race detector is based on **ThreadSanitizer**. OpenJDK has an experimental **Java
  ThreadSanitizer** project and a JEP *draft* for it, but it is not part of regular JDK releases.
* Other tools solve related but different problems:
  * **jcstress** (OpenJDK): stress-tests small pieces of concurrent code for memory-model problems.
  * **Lincheck** (JetBrains): checks that a concurrent data structure behaves like a sequential one.
  * **SpotBugs**: static analysis with some multithreading checks, for example fields that are
    sometimes accessed with a lock and sometimes without.
* None of these is a drop-in "run the whole program and report every data race" tool for standard Java.

**What we do instead.**
1. **Design:** every piece of shared data has a documented protection (lock, atomic operation,
   concurrent collection, `volatile`, or confinement to one thread). See the table in `DESIGN.md`.
2. **Invariant checker under stress:** `FetchLogVerifier` checks the crawl from the server's own log
   (no URL twice, at most 2 at once per host, gaps of at least 100 ms, the exact reachable set), with
   up to 64 threads, random webs, and 0 ms pages to maximize collisions.
3. **Proof that the checker can catch races:** naive mode (`contains`, then `put`) really produces
   duplicate fetches, and the checker reports them.
4. **Comparisons:** 1 thread and 32 threads must give exactly the same result.

**Limitation (honest).** This catches races whose *effects* show in the log. A race with no visible
effect would not be found by our checker. That is what a real race detector like ThreadSanitizer
would add.

**Sources.**
* Go documentation: "Data Race Detector".
* OpenJDK project page "tsan": https://openjdk.org/projects/tsan
* JEP draft "Java Thread Sanitizer": https://openjdk.org/jeps/8208520

---

## 5. Lessons from our own bugs

1. **The 99.94 ms gap.** At first, the 100 ms politeness gap was measured from the moment a worker
   *picked* a URL. The server log once showed a gap of 99.94 ms: a thread was delayed between picking
   and sending. Fix: measure from the real send time (`onSend`). Lesson: check rules from the
   outside (the server's log), not from your own counters.
2. **The depth race.** With a depth limit, 1 thread and 32 threads first found different sets: with
   many threads a page can be discovered through a long path first and a short path later. Fix: keep
   the shortest depth, and re-explore a page's stored links when its depth gets shorter.
3. **A race can hide under real timing.** With politeness on, naive mode showed **0** duplicates:
   workers finish pages about 18 ms apart, so two of them almost never discover the same link inside
   the tiny race window. The bug was still there; the timing just hid it. Fix for the demo:
   `--race-demo`, a crowded web with politeness off, where naive mode is caught every time. Lesson:
   "tests pass" does not mean "no race"; you have to create the conditions where the race can happen.
4. **One global lock costs nothing until the network disappears.** Our benchmark shows the same speed
   with real network delays, but up to 57 % lower speed with a 0 ms network. Lesson: find the real
   bottleneck before choosing finer-grained locking.