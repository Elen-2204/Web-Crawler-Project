# Web Crawler: requirements for the exam

The numbers below come from one run of `crawler.app.RequirementsReport` on our test laptop
(**25 of 28 requirements met**, run time 5.8 min). The full generated report is in
[requirements-report.md](requirements-report.md). To reproduce it:

```bash
mvn -q compile exec:java -Dexec.mainClass=crawler.app.RequirementsReport
```

(In IntelliJ or VS Code: run `crawler.app.RequirementsReport`.)

**Tested on:** 13th Gen Intel Core i7-13620H, 10 physical cores (16 logical processors),
x86-64 (amd64), 15.7 GB RAM, Windows 11, OpenJDK 23.0.2.

The targets were set before measuring. Where a target was missed, we kept it and explain the
miss in section 2 instead of lowering it afterwards.

---

## 1. What we say

### Functional requirements: what the system does

* **FR-1** The crawler visits every page reachable from the seed pages. Measured: 3,222 of 3,222 reachable URLs, 0 missing, 0 extra.
* **FR-2** Each URL is fetched exactly once (retries of failures aside). Measured: 0 duplicates among 3,222 URLs (3,964 requests checked).
* **FR-3** It finds the same pages whatever the number of threads. Measured: identical sets with 1 and 32 threads (324 URLs; 44 with maxDepth 3).
* **FR-4** Links are followed at most `maxDepth` steps from a seed. Measured: 44 of 44 pages within depth 3, 0 beyond.
* **FR-5** Different spellings of one page (`./5`, `#top`, upper case, `:80`, `..`) count as one URL. Measured: 0 duplicates when 100 % of links are messy.
* **FR-6** Timeouts and 5xx errors are retried up to 3 times, then given up; a 404 is never retried. Measured: request count correct for 3,222 of 3,222 URLs (328 retried, 395 given up).
* **FR-7** Each retry waits longer than the previous one (200, 400, 800 ms). Measured: shortest waits 202 / 403 / 801 ms.
* **FR-8** At most 2 requests at once to the same host. Measured: maximum 2.
* **FR-9** At least 100 ms between requests to the same host. Measured: smallest gap 100.0 ms.
* **FR-10** No host is starved; hosts take turns. Measured: all 16 hosts served, the last one's first request after 0.01 s, next to a 2,000-page host.
* **FR-11** With `maxPages = N` it fetches exactly N pages. Measured: exactly 1,000 for N = 1,000 with 64 threads; 9 of 9 small limits exact.
* **FR-12** The crawl ends exactly when the queue is empty and no fetch is in progress, not before and not never. Measured: 300 of 300 random crawls correct, 0 too early, 0 hung.
* **FR-13** `pause()` stops new fetches, `resume()` continues. Measured: 0 requests during a 700 ms pause; +101 requests in the first second after resume.
* **FR-14** `stop()` ends the crawl early. Measured: status STOPPED, 0 requests after `stop()`.
* **FR-15** `stats()` reports pages/s, queue length, in-flight fetches, errors and retries. Measured: final stats equal the server log (3,964 = 3,964 requests).
* **FR-16** Naive mode demonstrates the visited-set race. Measured: naive mode fetched 73 URLs twice; the atomic version fetched 0 twice.

### Non-functional requirements: how well it does it

* **NFR-1 (Performance):** at least 150 pages/s with 32 threads on 100 hosts. Measured: 188.1 pages/s (374.2 with 64 threads).
* **NFR-2 (Scalability):** at least 6× faster with 8 threads and 24× with 32 threads than with 1. Measured: 8.5× and 31.9×.
* **NFR-3 (Performance under politeness):** with 3 hosts, never above 30 pages/s and at least 85 % of that (25.5) with 8 to 64 threads. Measured: 24.7 to 25.6 pages/s. **Not met** (see section 2).
* **NFR-4 (Performance, overhead):** at least 10,000 pages/s when the network takes 0 ms. Measured: 112,036 pages/s.
* **NFR-5 (Robustness):** other hosts finish at most 25 % later when one host is about 60× slower. Measured: 3.31 s vs 3.29 s (×0.99).
* **NFR-6 (Fairness):** all small-host pages requested within 3 s next to a 2,000-page host. Measured: 1.0 s (the big host had been sent only 10 of its 1,984 pages).
* **NFR-7 (Responsiveness):** `pause()` drains within 300 ms, `stop()` returns within 350 ms. Measured: 250 ms and 292 ms.
* **NFR-8 (Responsiveness):** `crawl()` returns at most 50 ms after the last fetch ends. Measured: 120.7 ms on the full crawl; worst of 300 small crawls 11.7 ms. **Not met** (see section 2).
* **NFR-9 (Efficiency):** at most 10 % of one CPU core with 64 threads waiting on 3 hosts. Measured: 10.6 %. **Not met** (see section 2).
* **NFR-10 (Memory):** at most 2 KB per discovered URL. Measured: 624 bytes per URL.
* **NFR-11 (Resources):** exactly the requested number of worker threads, none left afterwards. Measured: 32 at peak, 0 after return.
* **NFR-12 (Reliability):** 0 rule violations in every crawl. Measured: 343 crawls, 79,919 requests checked, 0 violations.

### Benchmark (pages/s, 8 s per run)

| Threads | 100 hosts | Speed-up | 3 hosts (cap 30) |
|---:|---:|---:|---:|
| 1 | 5.9 | 1.0× | 6.2 |
| 2 | 12.1 | 2.0× | 11.7 |
| 4 | 23.0 | 3.9× | 22.7 |
| 8 | 50.1 | 8.5× | 25.6 |
| 16 | 92.5 | 15.7× | 25.2 |
| 32 | 188.1 | 31.9× | 24.7 |
| 64 | 374.2 | 63.5× | 25.2 |

**One-sentence explanation:** with many hosts the crawler is limited by how many fetches can wait at
once, so threads scale almost perfectly; with 3 hosts the 100 ms rule allows only 3 × 10 = 30 pages/s,
so from about 8 threads on, more threads change nothing.

---

## 2. The three requirements not met

All three correctness-related rules (no duplicates, politeness, exact stop, exact finish) passed.
The three misses are performance targets, each close to its limit.

**NFR-3: 24.7 to 25.6 pages/s with 3 hosts (target ≥ 25.5, i.e. 85 % of the 30 pages/s cap).**
The cap is never exceeded, which is the politeness rule itself. Reaching the cap exactly is impossible:
at the start each host has only its home page, a host's queue is sometimes briefly empty while its
links are still being downloaded, and the measured time includes the wind-down after `stop()`.
On this laptop there is an extra effect: after each 100 ms pause, waiting threads seem to wake up a
few milliseconds late. That is likely Windows timer granularity, though we have not confirmed it.
The same effect shows elsewhere: 1 thread reaches 5.9 pages/s against a theoretical 6.5, and
32 threads reach 91 % of the theoretical 206 pages/s.

**NFR-8: 120.7 ms on the full crawl (target ≤ 50 ms).**
The detection itself is fast: in 300 small crawls the worst case was 11.7 ms. The 120.7 ms happened
once, at the end of a 60-second crawl. Its cause is not confirmed yet. Our guess is a one-off pause
of the JVM (for example garbage collection) or of the operating system at that moment, not the
termination logic. A rerun will show whether it repeats.

**NFR-9: 10.6 % of one core (target ≤ 10 %).**
The measurement counts all CPU time of the Java process, including the JVM's own background threads
(garbage collector, JIT compiler). With 16 logical processors the JVM starts more of those threads.
The point of the requirement still holds: 64 busy-waiting threads would use thousands of percent of a
core, not 10.6 %.

---

## 3. How each one is measured

The key idea: **correctness is never measured by the crawler's own counters.**
`FakeWeb` is the "server": it keeps its own access log (every request with start and end time) and
a live counter of requests in progress per host. `FetchLogVerifier` checks the crawl using only that
log. FakeWeb also knows the true link graph, so `reachable()` computes the correct answer with a
plain breadth-first search.

| ID | How it is measured |
|---|---|
| FR-1 | Full crawl of the default web (40 hosts, 3,000 pages, with flaky, dead, 404 and timeout pages). Fetched set from the server log compared with `FakeWeb.reachable()`. |
| FR-2 | For every URL in the log: number of requests ≤ 1 + the retries that page really needs (FakeWeb knows how many times each page fails). |
| FR-3 | Same web crawled with 1 thread and with 32 threads; the two URL sets must be equal to each other and to the truth. Repeated with `maxDepth = 3`. |
| FR-4 | Truth computed with depth limit 3; anything fetched outside it counts as "beyond the limit". |
| FR-5 | Web where every link is written in a messy way; FakeWeb canonicalizes URLs with its own separate code, so a normalization bug would show as a duplicate in its log. |
| FR-6 | For every URL: requests in the log = expected attempts (1 for a 404, 1 + failures for a flaky page, 4 for a dead page). |
| FR-7 | Pages tried 4 times: wait = start of try *n* − end of try *n−1*, smallest over all pages. |
| FR-8 | FakeWeb increments a per-host counter when a request starts and decrements it when it ends; it records the maximum ever seen. |
| FR-9 | Log sorted by start time; smallest difference between two consecutive starts on the same host. |
| FR-10, NFR-6 | One host with 2,000 pages, discovered first, plus 15 hosts with 10 pages; time of each host's first request and time until all small-host pages were requested. |
| FR-11 | `maxPages = 1000`, 64 threads: count distinct URLs in the server log. Plus 9 combinations of small limits (1, 7, 50) and thread counts (1, 4, 32). |
| FR-12, NFR-8 | 300 tiny webs with random size and random thread count (1-32), no politeness delay and 0-2 ms fetches, so workers finish at almost the same instant (the worst case for an early "done"). Each must return the full truth within 10 s. Latency = time `crawl()` returned − end of the last fetch. |
| FR-13, FR-14, NFR-7 | Crawl in the background; `pause()` → wait until 0 in flight (time measured) → count requests during 700 ms → `resume()` → `stop()` (time until `crawl()` returns) → no request may start after `stop()`. |
| FR-15 | Final `stats()` compared with the server log: requests, finished pages, queue 0, in flight 0. |
| FR-16 | Same web crawled with the atomic check and the naive check (32 threads, no politeness, so many workers find the same links together). |
| NFR-1, 2, 3 | Each configuration crawls for 8 s, then `stop()`; pages/s = finished pages ÷ elapsed time. Web without failures, so only scheduling is measured. |
| NFR-4 | 50,000-page web with 0 ms fetch time and no politeness: what remains is the crawler's own work (locking, queues, URL parsing) plus FakeWeb's bookkeeping. JIT warm-up run first. |
| NFR-5 | Same web with and without one host that takes ~800 ms per page (the others take 5-20 ms); when do the other hosts finish? |
| NFR-9 | Process CPU time (`OperatingSystemMXBean.getProcessCpuTime`) ÷ wall time during the 64-thread, 3-host run. 100 % = one full core. |
| NFR-10 | Heap after garbage collection, measured before and after crawling 49,184 URLs (server log cleared first, so only the crawler's memory counts), divided by the number of URLs. |
| NFR-11 | A sampler thread counts threads named `crawler-worker-*` every 50 ms; after `crawl()` returns, the alive ones are counted again. |
| NFR-12 | Every crawl in the report is checked against the server log; violations are added up. |

---

## 4. Why these targets

* **NFR-1:** an average fetch takes 155 ms (uniform 10-300 ms), so one thread can do at most 1 ÷ 0.155 ≈ 6.5 pages/s and 32 threads ≈ 206 pages/s. 150 is about 75 % of that ideal; measured 188.1 is 91 %.
* **NFR-2:** 75 % of linear speed-up. The crawl is I/O-bound (threads mostly wait for the network), so close to linear is possible.
* **NFR-3:** the cap is a rule, not a limit of the code: 1 request start per 100 ms per host = 10 pages/s per host.
* **NFR-4:** the real network allows at most a few hundred pages/s here, so if the crawler's own code can do 10,000+, it is far from being the bottleneck. Measured 112,036 pages/s is about 600× the 64-thread rate.
* **NFR-7:** a fetch lasts at most 300 ms (no timeouts in that test), and pause/stop let running fetches finish, so one fetch length is the natural bound.
* **NFR-10:** 2 KB per URL means 1 million URLs fit in a 2 GB heap.

---

## 5. Questions we may get

**Why did three requirements fail?**
They are performance targets just past their limits; every correctness rule passed in all 343 crawls.
Section 2 explains each one. We kept the targets we set in advance instead of lowering them afterwards.

**Why 25 pages/s with 3 hosts and not exactly 30?**
30 is the ceiling. A host only goes at full rate when it always has a URL waiting. At the start each
host has only its home page, and sometimes a host's queue is empty for a moment while its links are
still being downloaded. The measured time also includes the wind-down after `stop()`, and on this
laptop threads seem to wake up slightly late after each 100 ms pause.

**Why does speed keep growing up to 64 threads on 16 logical processors?**
Workers spend almost all their time waiting for a (simulated) network answer, not computing. A
waiting thread uses almost no CPU (NFR-9: about 10 % of one core with 64 threads). It's the same reason
a real crawler uses many more threads than cores.

**How do you know two threads never fetch the same page?**
`visited.putIfAbsent(url, node)` checks and inserts in one atomic step, so exactly one thread gets
`null` back and owns the URL. The naive `contains` then `put` has a gap between the two calls, and
FR-16 shows it producing 73 duplicates. The proof is the server log, not the crawler.

**How do you know the crawl does not end too early?**
A counter `pending` counts URLs that are queued, being fetched, or waiting for a retry. A worker adds
the links it found *before* removing its own page, in one locked step. So `pending` can reach 0 only
when nothing is queued and nothing is running, and after that it can never grow again. FR-12 tests
this in the hardest case (300 crawls where workers finish at the same instant).

**How do you keep 2 per host and 100 ms without a thread sitting idle?**
The frontier never hands out a URL whose host is busy or still in its 100 ms pause. Busy hosts are
simply not in the "ready" line. If no host is ready, workers sleep until the earliest host becomes
ready. Nobody waits for one specific host (NFR-5: a 60× slower host did not slow the others down).

**How exactly is the 100 ms gap measured?**
From the moment the request is really sent (the fetcher calls `onSend`), not from when a worker
picked the URL. A thread can be delayed between picking and sending, so measuring at the pick would
allow gaps under 100 ms. This bug really happened during development (a 99.94 ms gap) and was fixed.

**Why is the full crawl only 54 pages/s, when the benchmark reaches 188?**
The full crawl has failures: timeouts wait 1 s and retries wait 200-800 ms. And at the end only the
biggest hosts are left, each limited to 10 pages/s.

**Is the memory measurement exact?**
It is an estimate: heap in use after garbage collection, before vs. after the crawl, divided by the
number of URLs. It includes the visited map, one node per URL with its stored links, and the result
sets. The important point is that memory grows with discovered URLs, not with time or threads.

**What would change with a real internet?**
Only the `Fetcher` implementation (for example `java.net.http.HttpClient` plus HTML link extraction).
The frontier, politeness, retries and termination logic stay the same. Expect lower and noisier
throughput, and DNS lookups and robots.txt to add work per host.