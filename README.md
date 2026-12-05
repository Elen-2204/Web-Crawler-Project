# Concurrent Web Crawler (Java)

A multi-threaded crawler that visits every page reachable from some start pages, quickly, while
never fetching a page twice, never hitting one website too hard, and knowing exactly when it is done.
It runs against `FakeWeb`, an in-memory internet with thousands of pages, random delays and failures.

For the exam, see **[REQUIREMENTS.md](REQUIREMENTS.md)**: functional and non-functional requirements
with targets, measured results, how each one is measured, and likely questions.

## Requirements

- Java 17 or newer
- Maven 3.8+ (or open the folder in IntelliJ IDEA, which runs Maven for you)

## How to run

```bash
mvn test                                    # all checks (about 2 minutes, it really waits on "network" delays)
mvn -q compile exec:java                    # demo crawl with live stats and a final log check
mvn -q compile exec:java -Dexec.args="--threads 8 --max-pages 1000 --demo-pause"
mvn -q compile exec:java -Dexec.args="--naive"                  # the buggy visited check
mvn -q compile exec:java -Dexec.mainClass=crawler.app.Benchmark # pages/s vs threads (~4 min)

# Measure every requirement on THIS machine and write requirements-report.md (~5 min)
mvn -q compile exec:java -Dexec.mainClass=crawler.app.RequirementsReport
```

Demo options: `--threads N --max-pages N --max-depth N --hosts N --pages N --seed N --naive --shallow-first --demo-pause`.

In IntelliJ: open the folder, then run `crawler.app.Main`, `crawler.app.Benchmark` or
`crawler.app.RequirementsReport`, or right-click `src/test/java` → Run All Tests.

## Project layout

```
src/main/java/crawler/
  web/      Fetcher (interface), FakeWeb (the fake internet), FetchResponse, FetchException
  core/     Crawler (public API), Frontier (queues, politeness, retries, termination),
            UrlNormalizer, Node, CrawlerOptions, CrawlStats, CrawlResult
  verify/   FetchLogVerifier (checks a crawl using only the server's log)
  app/      Main (demo), Benchmark, RequirementsReport (measures all requirements)
src/test/java/crawler/
  UrlNormalizerTest, CompletenessTest, PolitenessTest,
  LimitsAndTerminationTest, ControlAndFairnessTest, NaiveModeTest
```

## API

```java
FakeWeb web = FakeWeb.config().seed(42).hosts(40).pages(3000).build();
Crawler crawler = new Crawler(web);                       // CrawlerOptions.defaults(): 2/host, 100 ms, 3 retries
CrawlResult r = crawler.crawl(seeds, maxPages, maxDepth, threads);   // blocks until finished or stopped
crawler.pause(); crawler.resume(); crawler.stop();        // from another thread
CrawlStats s = crawler.stats();                           // pages/s, queue length, in flight, errors, retries...
```

`maxPages <= 0` means no limit, `maxDepth < 0` means no limit. Seeds are depth 0.

## How each rule is guaranteed

**Each URL is fetched once.** Links are normalized first (`UrlNormalizer`: resolve relative links,
lower-case host, drop `:80` and `#fragment`, remove `..`), so `./5`, `HTTP://SITE01.TEST:80/page/5#top`
and `http://site01.test/page/5` are one URL. Then a worker claims a URL with
`visited.putIfAbsent(url, node)`, which checks and inserts in one atomic step: exactly one worker
gets `null` back and owns the URL.

**Politeness (max 2 at once, ≥ 100 ms apart, per host).** Every host has its own queue in the
`Frontier`. A host is handed out only if it has fewer than 2 requests running and its 100 ms gap has
passed. The gap is measured from the moment the request is actually *sent* (the fetcher reports it
through the `onSend` callback), not from when a worker picked the URL. Picking ≠ sending: a thread
can be delayed between the two.

**A slow host does not freeze the workers.** Workers never wait for a specific host. `take()` only
returns a URL whose host is allowed *right now*; if none is, the worker sleeps exactly until the
earliest host becomes allowed. A slow host can occupy at most 2 workers; everyone else keeps going.

**Retries.** Timeouts and 5xx errors are retried up to 3 times, waiting 200, 400, then 800 ms.
404 is never retried. A waiting retry does not hold a worker; it sits in a timed queue.

**Exact stop.** The count of started pages is increased under the frontier lock at the moment a
first attempt is handed out. When it reaches `maxPages`, all queued first attempts are dropped and
new links are ignored. Retries of already-started pages still finish. So exactly `maxPages`
distinct URLs are fetched.

**Exact finish.** `pending` counts every URL that is queued, being fetched, or waiting for a
retry. When a worker finishes a page, it adds the new links **before** subtracting its own page,
in one locked step. So `pending` reaches 0 only when the queue is empty *and* no fetch is running,
and it can never go up again after that. Workers then exit and `crawl()` returns.
The tricky case from the assignment ("a worker sees an empty queue while another is about to add
links") cannot end the crawl, because that other worker's page is still counted in `pending`.

**Fairness.** Hosts that are ready wait in a round-robin line. Each host gets one request per turn
and goes to the back. A host with 2,000 pages cannot push out a host with 10.

**Depth limit with many threads.** With 32 threads a page may be found first through a long path and
later through a shorter one. The crawler keeps the shortest depth, and if a page that was already
downloaded gets a shorter depth, its saved links are explored again from that depth (without
downloading it again). That is why 1 thread and 32 threads find exactly the same set.

## How it is checked

`FakeWeb` keeps its own access log and live counters, independent of the crawler.
`FetchLogVerifier` uses only that log to check:

| Check | Test |
|---|---|
| Finds exactly the reachable set; same with 1 and 32 threads | `CompletenessTest` |
| Same set with a depth limit, and in shallow-first mode | `CompletenessTest` |
| Each URL requested exactly "1 + needed retries" times; back-off grows | `CompletenessTest` |
| Messy link spellings never cause double fetches | `CompletenessTest` |
| Never 3 requests at once to one host; gaps ≥ 100 ms | `PolitenessTest` |
| A slow host does not block other hosts | `PolitenessTest` |
| Few hosts: speed is capped by politeness | `PolitenessTest` |
| `maxPages = 1000` fetches exactly 1000 (64 threads) | `LimitsAndTerminationTest` |
| 300 tiny random crawls all end exactly when the work is done | `LimitsAndTerminationTest` |
| pause / resume / stop / stats | `ControlAndFairnessTest` |
| Small hosts not starved by a giant host | `ControlAndFairnessTest` |
| Naive `contains` then `add` produces duplicates | `NaiveModeTest` |

## Naive mode

`CrawlerOptions.defaults().withNaiveVisitedCheck(true)` (or `--naive`) replaces `putIfAbsent` with:

```java
if (!visited.containsKey(url)) {   // two threads can both get "false" here...
    visited.put(url, node);        // ...and both fetch the page
}
```

The data structure is thread-safe; the bug is that two separate calls are not one atomic step.
In naive mode a tiny pause is inserted between the two calls so the race shows up reliably
(normally it would appear rarely, which is exactly what makes such bugs dangerous). A typical run
fetches 10-20 URLs twice; the safe mode fetches none.

## Benchmark

`RequirementsReport` (and `Benchmark`) measure pages/s against thread count for 100 hosts and for
3 hosts. With many hosts speed grows almost linearly with threads (a fetch takes 155 ms on
average, so one thread does about 6.5 pages/s). With 3 hosts politeness allows one request start
every 100 ms per host: 3 × 10 = **30 pages/s at most**, so from about 8 threads on extra threads only
wait. The limit is the rule, not the code. Current numbers: see [REQUIREMENTS.md](REQUIREMENTS.md).

## Stretch goals

- [x] Shallow pages first (`withShallowFirst(true)` / `--shallow-first`): per-host queues ordered by depth
- [ ] `robots.txt` rules: fetch `/robots.txt` once per host before its first page, skip disallowed paths
- [ ] Save the queue to disk and resume: on `stop()`, write the visited URLs and the queued URLs; on start, load them
- [ ] Real HTTP: implement `Fetcher` with `java.net.http.HttpClient` and extract `href` links from the HTML

## Things to learn more about

- Termination detection (the `pending` counter is a simple form of it; look up "distributed termination detection")
- URL normalization (RFC 3986, section 6)
- Per-host rate limiting (token bucket, leaky bucket)
