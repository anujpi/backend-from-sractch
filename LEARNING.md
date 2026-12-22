# Backend from scratch — learning notes

Your setup: `RawServer` (one `new Thread()` per request, 200ms fake DB sleep),
`LoadTest` (fires N simultaneous clients, reports median / p99 / max latency),
`Race` (atomic bank transfers). Java 25.

Rule for every step: **change one thing, keep the workload identical, measure.**
Your `LoadTest` is the judge. If a change doesn't move its numbers, it wasn't
an optimisation — it was decoration.

---

## What your RawServer does today (read it like an attacker)

[RawServer.java](src/main/java/RawServer.java)

1. **Unbounded `new Thread()` per connection.** Every OS thread reserves
   ~1 MB of stack. 10,000 clients ≈ 10 GB of stack reservations and an OS
   scheduler drowning in context switches. Nothing says "no" — the server
   doesn't fail loudly, it just gets slower until it falls over. In
   production this is how one traffic spike takes the whole process down.
2. **It sleeps *before* reading the request.** `handle()` burns its 200ms
   before parsing a single byte. You always parse first, then decide what
   work (if any) the request deserves. Half of real-world abuse is requests
   that should have been rejected in the first line.
3. **No read timeout.** `readLine()` blocks forever. One client that
   connects and dribbles a byte a minute (slow-loris) owns a thread
   forever. With thread-per-request, ~as many silent clients as you have
   RAM will freeze the server without sending a single valid request.
4. **It prints every header line and never handles errors per-request.**
   Fine for a lab, but note: I/O errors from one bad client must never kill
   the accept loop. Yours doesn't (the try/catch is inside the thread) —
   good instinct already.

None of this is "your code is bad". It's the correct first server. Every
production server is this server plus answers to the four problems above.

---

## Step 1 — bound everything: `Step1PooledServer`

[Step1PooledServer.java](src/main/java/Step1PooledServer.java)

Changes: a fixed pool of 50 threads reused forever, a bounded queue of 100,
reject-fast when full, `setSoTimeout(5000)`, read-then-sleep.

**The one formula to learn here** (memorise it, it runs all backend sizing):

    max throughput ≈ workers / seconds-per-request = 50 / 0.2 = 250 req/s

That's Little's Law in work clothes: concurrency = throughput × latency.
If each request holds a worker for 200ms, 50 workers can finish at most
250 requests a second. Client 151 onwards waits in the queue, so their
*latency* grows linearly while *throughput* stays stuck at 250/s. When you
see flat throughput + climbing p99 in real systems, you're looking at a
saturated bounded pool (or a saturated DB, CPU, anything bounded).

**Run it:**

    # terminal 1
    java -cp target/classes Step1PooledServer     (or run from your IDE)
    # terminal 2
    java -cp target/classes LoadTest 20
    java -cp target/classes LoadTest 200
    java -cp target/classes LoadTest 2000

Predict before you run: at 200 clients, ~150 wait in queue → max latency
≈ 4 batches × 200ms ≈ 800ms. At 2000, most get rejected (`fail` climbs).
Failing fast at 2000 is the *win* — RawServer would still be creating
threads and dying slowly. Write your actual numbers down; prediction vs
measurement is where the learning happens.

## Step 2 — virtual threads: `Step2VirtualServer`

[Step2VirtualServer.java](src/main/java/Step2VirtualServer.java)

One line different from Step 1: `Executors.newVirtualThreadPerTaskExecutor()`.
A virtual thread is a JVM-managed object, not an OS thread. When it blocks
on sleep / socket / JDBC, the JVM unmounts it from its carrier OS thread
and runs someone else. Your 200ms sleep now holds *nothing* scarce.

Run the same three loads. Expect: 2000 clients all `ok`, total time close
to ~200ms + connection overhead, p99 barely above the median. You went back
to RawServer's "thread per request" shape — the lesson is that shape was
never wrong; *OS* threads per request were wrong.

**When virtual threads don't help** (test this yourself later): replace
`Thread.sleep(200)` with 200ms of actual CPU math. Virtual and pooled
versions will finish at the same speed, because the work now consumes the
real resource (cores), not just time. Virtual threads scale *waiting*,
not *working*. And if the sleep becomes a real DB call, you'll need a
`Semaphore` to re-bound it to the DB pool size — Step 1's lesson returns
one layer down. This "the bottleneck moves, it doesn't vanish" pattern is
basically all of backend performance work.

Also run it once with `-Djdk.tracePinnedThreads=full` and put a
`synchronized` block around the sleep. On older JDKs that pins the carrier
(JEP 444); on your Java 25, `synchronized` no longer pins (JEP 491) — try
to find something that still does (a blocking call inside a native frame).

---

## Where this goes next (don't skip ahead — measure each step first)

1. **Real HTTP on this skeleton.** Your parser reads until an empty line
   and ignores `Content-Length`, keep-alive, and the request path. Add:
   route on the first line (`GET /users`), read a body when POSTed, honour
   `Connection: keep-alive` by looping `handle()` per socket. Then compare
   with the JDK's built-in `com.sun.net.httpserver.HttpServer` — same API
   ideas, written by people who handled the edge cases. Notice it takes an
   `Executor`: plug your virtual-thread executor into it.
2. **NIO / event loops (the "other native method").** `java.nio` `Selector`
   lets ONE thread watch thousands of sockets and react only to the ready
   ones (epoll/kqueue underneath). No thread per connection at all — a
   state machine per connection instead. This is Netty's and NGINX's model.
   Worth building once, badly, to understand why Netty exists; then never
   hand-roll it again. Rule that falls out of it: never block the event
   loop — blocking work gets shipped to a worker pool (Step 1 returns as
   the worker pool; everything is connected).
3. **Your `Race.java` is the same lesson one layer in.** `transfer()` moves
   money with two separate CAS operations, so `total()` (which locks
   `LOCK`, a lock `transfer` never takes) can observe money mid-flight and
   report a sum that never existed. CAS makes each *single* balance atomic;
   it cannot make the *pair* atomic. Next exercise: make `total()` always
   exact — try (a) taking `LOCK` in `transfer` too, and measure the
   throughput cost, then (b) per-account locks taken in id order (why id
   order? deadlock — discover it by locking in argument order first and
   watching it hang).
4. **Then the stack:** JDBC + a connection pool (HikariCP) behind Step 2's
   server, JSON by hand once (then Jackson), then Spring Boot — and you'll
   know what every layer of it is doing underneath, which is the entire
   point of this repo.

---

## Numbers I measured / numbers you should beat

Fill this in as you run each server with LoadTest 20 / 200 / 2000:

| server | 20: median/p99 | 200: median/p99 | 2000: ok/fail, total |
|---|---|---|---|
| RawServer (OS thread each) | | | |
| Step1 pooled (50 + queue 100) | | | |
| Step2 virtual threads | | | |

If Step 2 doesn't crush the others at 2000 on your machine, something else
is the bottleneck (client side, port exhaustion, file descriptors) — find
it before moving on. That hunt *is* the job.
