# Why it's built like this

What each piece of code does, and what goes wrong without it.

1. [`readLine` and the `-1`](#1-readline-and-the--1)
2. [`Step3HttpServer`, top to bottom](#2-step3httpserver-top-to-bottom)
3. [How we got here: four servers](#3-how-we-got-here-four-servers)
4. [`Race`: threads sharing data](#4-race-threads-sharing-data)
5. [What is still missing](#5-what-is-still-missing)
6. [Word list](#6-word-list)

---

## 1. `readLine` and the `-1`

### The problem it solves

TCP gives you a **stream of bytes**. It has no idea what a "line" or a "request" is.
This is what a request looks like when it arrives:

```
GET /health HTTP/1.1\r\nHost: localhost\r\n\r\n
```

HTTP says each line ends with `\r\n`, and an empty line means "headers are finished".
So someone has to cut the stream into lines. That is `readLine`'s only job.

### The code

```java
private static String readLine(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();   // 1
    int b;                                                     // 2
    while((b = in.read()) != -1){                              // 3
        if(b == '\n') break;                                   // 4
        if(buf.size() >= 8192) throw new IOException("line too long");   // limit
        buf.write(b);                                          // 5
    }
    if(b == -1 && buf.size() == 0) return null;                // 6
    String s = buf.toString(StandardCharsets.UTF_8);           // 7
    return s.endsWith("\r") ? s.substring(0,s.length()-1) : s; // 8
}
```

1. **`buf`** is a byte array that grows. We don't know how long the line is, so we can't use a fixed `byte[]`.
2. **`int b`** and not `byte b`. Explained below.
3. **`(b = in.read()) != -1`** does two things: read one byte into `b`, then check whether it was `-1`.
4. **`\n`** means the line is over. Stop. The `\n` itself is not saved.
5. Any other byte belongs to the line, so save it.
6. The client closed and we had collected nothing, so there is no line. Return `null`.
7. Turn the collected bytes into text.
8. The line ended with `\r\n`. We stopped at `\n`, so a `\r` is still at the end. Cut it off.

### Why the 8192 limit

The loop stops at `\n`, but the **client** decides when to send `\n`. A bad client sends `aaaaaa...` forever,
and `buf` grows until the memory is full. The 5 s timeout doesn't help, because it only fires on silence.

So after 8192 bytes (8 KB) without a `\n`, we throw. The `IOException` leaves `readLine` and `handle`, and the outer `try (s)` closes the socket.
The check is inside the loop because after the loop is too late: everything would already be in memory.

**Proof:** `Flood.java` sends up to 200 MB with no `\n`. Before the limit, the server took all of it. Now `Flood` gets a `SocketException`, and `/health` still answers.

### What `-1` means

`in.read()` gives you one of three results:

| What the client did | What `read()` does |
|---|---|
| Sent a byte | Returns it as a number, `0` to `255`. `'G'` is 71, `'\r'` is 13, `'\n'` is 10 |
| Is connected but silent | **Waits.** After 5 s it throws `SocketTimeoutException`, because of `setSoTimeout(5000)` |
| Finished sending (closed its side) | Returns **`-1`** |

So `-1` is not data. It is a signal: **no more bytes will ever come**.
It does *not* mean "nothing right now". Silence is the second row.

### Why `int` and not `byte`

A byte has 256 possible values, and all 256 are real data. There is no spare value left to mean "the end".
So `read()` returns an `int`: `0` to `255` for data, plus one extra value, `-1`.

If you wrote `byte b = (byte) in.read()`, the real byte 255 would turn into `-1`,
and your server would think the client had left.

### Why it returns `null` sometimes and `""` other times

They look similar but mean opposite things:

| Returns | Meaning | What `handle` does |
|---|---|---|
| `"Host: x"` | A normal line | Parses it |
| `""` | An empty line: **the headers are finished** | Moves on to the body |
| `null` | **The client is gone** | Returns, which closes the connection |

If the client sends `GET / HTTP/1.1\r\nHost: x\r\n\r\nhal` and then closes, calling `readLine` again and again gives:

```
"GET / HTTP/1.1"
"Host: x"
""
"hal"      <- cut off halfway, but buf was not empty, so we still get it
null       <- now there is really nothing
```

### Why not use Java's `BufferedReader.readLine()`?

`RawServer`, Step 1 and Step 2 did. It stopped working once we needed the **body**:

- `BufferedReader` reads ahead. While you ask for a header line, it may already have pulled the body into its own private buffer. Reading the body from the socket afterwards would miss those bytes.
- It gives you **characters**, but `Content-Length` counts **bytes**. `é` is 1 character and 2 bytes in UTF-8.

So Step 3 reads lines and body from the same byte stream, `in`.

---

## 2. `Step3HttpServer`, top to bottom

### `main`: accept, then hand over

```java
while(true){
    Socket s = server.accept();
    pool.submit(() -> { ... handle(s) ... });
}
```

- **`ServerSocket`** is the front door on port 8081. It only accepts connections.
- **`Socket`** is one connection with one client. You read the request from it and write the response back into it. That is how the response finds its way to the right client.
- **`accept()`** waits until someone connects.
- **`pool.submit`** gives the client to its own virtual thread, so the loop goes straight back to `accept()`. Without it, one slow client would make everyone wait.

### The two `try` blocks

```java
try (s) {                                  // outer: owns the socket
    try {
        handle(s);
    } catch (RuntimeException e) {         // inner: a bug in OUR code
        e.printStackTrace();
        respond(s.getOutputStream(), 500, ...);
    }
} catch (IOException e) { }                // the CONNECTION broke
```

**Why nested?** `try (s)` closes the socket *before* its own `catch` runs.
With only one `try`, the socket would already be closed when we tried to send the 500.
The inner `catch` runs while the socket is still open.

**Why two kinds of exception?**

- `RuntimeException` means our code has a bug (try `/crash`). The client is still there, so tell them: 500.
- `IOException` means the connection broke. There is nobody to answer, so just let it close.

**Why print the error but send only "server error"?** The stack trace is for you. Strangers shouldn't see how your code looks inside.

### The start of `handle`

```java
s.setSoTimeout(5000);
InputStream in = new BufferedInputStream(s.getInputStream());
```

- **`setSoTimeout(5000)`**: if one read waits more than 5 s, throw `SocketTimeoutException`. Without it, a client that connects and says nothing holds the connection forever.
- **`BufferedInputStream`**: `readLine` asks for one byte at a time. Asking the operating system for each byte is slow, so this grabs a big chunk once and hands out bytes from memory.

### `while(true)`: keep-alive

One connection can carry many requests. Opening a new TCP connection for each one costs time, so HTTP/1.1 keeps it open by default.
Each trip around the loop is one request. The loop ends when the client closes, asks for `Connection: close`, goes silent for 5 s, takes more than 10 s to send its headers, or sends something broken.

### The 10-second deadline

```java
long deadline = System.nanoTime() + 10_000_000_000L;      // at the top of while(true)
...
if(System.nanoTime() - deadline > 0) throw new SocketTimeoutException("request too slow");   // in readLine
```

`setSoTimeout(5000)` limits **one read**, and it starts again whenever a byte arrives. A client that sends one byte every 4 s never triggers it, and can hold the connection for hours. This attack is called **slowloris**.

The deadline is one fixed moment, and new bytes don't move it. The timeout asks "are you silent?", the deadline asks "are you taking too long?". We need both.

- **Inside `while(true)`**, so every request on a keep-alive connection gets a fresh 10 s.
- **`SocketTimeoutException`** is already caught at the end of `handle`, so the connection just closes.

**Proof:** `Drip.java` sends one byte a second and never finishes its header. Before: still connected after 30 s. Now: cut off after 11 s (tested on ports 8081, 9090 and 18094, see "If port 8080 behaves strangely").

### Request line

```java
String requestLine = readLine(in, deadline); // "GET /health HTTP/1.1"
if(requestLine == null) return;             // client closed
if(requestLine.isEmpty()) continue;         // stray blank line, try again
String[] parts = requestLine.split(" ");    // method, path, version
if(parts.length != 3) { 400; return; }
```

Without the length check, a client sending just `hello` would make `parts[1]` crash.
**Rule: never trust what the client sends.**

### Query string

```java
int q = path.indexOf('?');
if(q >= 0) path = path.substring(0,q);      // "/health?x=1" -> "/health"
```

The path says *which page*, and the part after `?` gives extra details. `switch` needs an exact match, so `/health?x=1` used to give 404.

- **`indexOf`** gives the position of the first `?`, or `-1` if there is none.
- **`if(q >= 0)`**: without it, a plain `/health` would call `substring(0, -1)`, which throws, and the client would get a 500.
- For now we throw the query away. The wallet will read it for `/transactions?page=2`.

**Proof:** `/health?x=1` and `/health?` give 200, and `/nope?x=1` still gives 404.

### Headers

```java
int count = 0;
while((line = readLine(in)) != null && !line.isEmpty()){
    if(++count > 100) { 431; return; }
    int colon = line.indexOf(':');
    if(colon > 0) headers.put(name in lower case, value);
}
if(line == null) return;
```

- The loop stops for two reasons: `""` (headers finished, good) or `null` (client left halfway, bad). The `if` after the loop tells them apart.
- **`toLowerCase`**: `Content-Length` and `content-length` are the same header in HTTP, so we store one form.
- **`Locale.ROOT`**: lower-case the same way on every computer. In Turkish, `I` becomes `ı`, which would break the lookup.

**Why the limit of 100?** The 8192 limit is for *one line*. It doesn't limit *how many lines* there are.
The client decides when to send the empty line, so a bad client can keep sending short headers and the map grows until the memory is full.
All clients share that memory, so one bad client can break the server for everyone.

- **`++count > 100`**: add 1, then compare. Headers 1 to 100 are fine, the 101st is refused.
- **Before `put`**, so the extra header is never saved.
- **`count = 0` is inside `while(true)`**, so every request on a keep-alive connection starts from 0 again.
- **Why not `headers.size()`?** If the client sends the *same* name a million times, the map keeps only one entry, so `size()` stays at 1. The client could keep us busy forever. `count` counts lines, not entries.

**Proof:** `HeaderFlood.java` sends `N` headers. Before: 1,000,000 headers got `200 OK`. Now: 100 gives 200, 101 gives 431, and 1,000,000 gives a `SocketException` or `null`.

**Why not 431 with 1,000,000?** The server refuses at header 101 and closes, but the client is still sending. Closing while data is still arriving makes TCP cut the connection, and the 431 can be lost with it. `null` means the same thing as in our own `readLine`: the connection closed and there was nothing to read. Either way, the server protected itself.

### Chunked bodies: refused

```java
if(headers.containsKey("transfer-encoding")) { 501; return; }
```

A client that doesn't know the body size yet can send it in small boxes (chunks), each with its own size, and **no `Content-Length`**.
Our code reads a missing `Content-Length` as 0, so it used to answer `200 OK` and lose the body. With keep-alive, it then read the body bytes as the *next request*.

We don't open the boxes, so we say so: 501 means "I haven't built that". A clear "no" is better than a wrong "OK".

- **After the header loop**, because only then do we have all the headers.
- **Before the `Content-Length` code**, because that code would decide the body is empty.
- **We close the connection**, so the leftover body bytes are never read as a request.

**Proof:** `curl.exe -i -H "Transfer-Encoding: chunked" -d "hi" http://localhost:8081/echo` gave 200 with no `hi`. Now it gives 501, and a normal POST still echoes `hi`.

### Body

```java
length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
if (length < 0 || length > 1_000_000) { 400; return; }
byte[] body = length == 0 ? new byte[0] : in.readNBytes(length);
if(body.length < length) return;
```

**Why do we need `Content-Length`?** With keep-alive the client does not close after the body, so `-1` never comes. The length is the only way to know where the body ends and the next request starts.

| Check | What it stops |
|---|---|
| `NumberFormatException` → 400 | `Content-Length: abc`, or a number too big for an `int` |
| `length < 0` → 400 | `readNBytes(-5)` would throw |
| `length > 1_000_000` → 400 | A client making us store a giant body in memory |
| `body.length < length` | The client promised 100 bytes, sent 40 and left |

**Why `return` after a 400 and not carry on?** We no longer know where the next request starts. Leftover bytes could be read as a new request. Closing is the only safe choice.

### Keep-alive or close?

```java
boolean keepAlive = version.equals("HTTP/1.1")
        ? !conn.equalsIgnoreCase("close")        // 1.1: open unless told to close
        : conn.equalsIgnoreCase("keep-alive");   // 1.0: closed unless told to stay open
```

### Routing

`switch (path)` picks the answer.

| Path | Why it exists |
|---|---|
| `/` | The simplest answer |
| `/health` | Quick check that the server is alive |
| `/slow` | Sleeps 200 ms, pretending to wait for a database |
| `/crash` | Throws on purpose, to prove one bug doesn't kill the server |
| `/echo` | Sends the body back, to prove body reading works. Not POST → 405 |
| anything else | 404 |

### `respond`

```java
"HTTP/1.1 200 OK\r\n"
"Content-Length: 6\r\n"
"Connection: keep-alive\r\n"
"\r\n"                      <- empty line: headers finished
hello\n                     <- body
```

- Same shape as a request: first line, headers, empty line, body.
- **`body.length`** counts bytes because `body` is a `byte[]`. If this number is wrong, the client waits for bytes that never come, or stops too early.
- **`flush()`** means "send it now". A plain socket stream sends straight away anyway, but this matters as soon as someone wraps it in a buffer.

### Status codes we use

| Code | Meaning | Whose fault |
|---|---|---|
| 200 | OK | |
| 400 | I can't understand your request | Client |
| 404 | No such path | Client |
| 405 | Path exists, wrong method | Client |
| 431 | Too many headers | Client |
| 500 | My code broke | Server |
| 501 | I haven't built that | Server |

---

## 3. How we got here: four servers

Each server fixes a problem in the one before it.

| Server | Idea | Problem left |
|---|---|---|
| One thread for everyone | Handle a client, then accept the next | 5 clients took 0.20, 0.38, 0.55, 0.72, 0.89 s. Everyone queues |
| `RawServer` | `new Thread()` for each client | All 5 took about 0.20 s, but there is no limit on threads and each one costs memory |
| `Step1PooledServer` | 50 reused threads, 100 waiting places, refuse the rest | Memory is safe, but 50 threads ÷ 0.2 s = **250 requests a second at most** |
| `Step2VirtualServer` | One **virtual** thread for each client | No 250 limit any more, but it answers `hello` to everything |
| `Step3HttpServer` | Really reads HTTP | See section 5 |

### Why virtual threads fit a server

A server thread mostly **waits**: for the client, for the database.

- A **platform thread** is a real operating system thread. While it waits, it is stuck and still costs memory.
- A **virtual thread** is a small Java object. While it waits, Java puts it aside and lets the real thread run another one.

| Work | Use |
|---|---|
| Waiting (network, database, files) | Virtual threads |
| Calculating (CPU busy all the time) | A fixed pool, about one thread per CPU core |

Virtual threads don't make code run faster. They let more things **wait** at the same time.

---

## 4. `Race`: threads sharing data

`Race` moves money between 10 accounts using 8 threads. The total must stay `50 -> 50`.

### The bug it shows

`balance = balance - 1` looks like one step but it is three: read, subtract, write.

```
Thread A reads 5
Thread B reads 5
Thread A writes 4
Thread B writes 4      <- two withdrawals, only one counted
```

This is a **race condition**, and the missing withdrawal is a **lost update**.

### What we tried

| Fix | What it does | Problem |
|---|---|---|
| One `synchronized` lock for all | Only one transfer at a time | Correct, but transfers between unrelated accounts wait for each other |
| One lock per account | Unrelated transfers run together | **Deadlock**: A holds 1 and wants 2, B holds 2 and wants 1. Both wait forever |
| Always lock the smaller `id` first | Nobody can wait in a circle | Works |
| `ReentrantLock` + `tryLock` | Give up if the lock is busy | Works, but you must write the retry and `unlock()` in `finally` |
| `AtomicLong` + `compareAndSet` | No lock | What the code uses now |

### `withdraw`

```java
while(true){
    long cur = a.balance.get();                              // look
    if(cur < amt) return false;                              // not enough money
    if(a.balance.compareAndSet(cur, cur-amt)) return true;   // change it only if nobody else did
}
```

`compareAndSet(cur, new)` means: "if the balance is **still** `cur`, make it `new` and return true. Otherwise change nothing and return false."
If another thread got in between, we get `false`, go around the loop and look again.

### What it does not protect

`transfer` is two separate steps: take from one account, add to the other. Each step is safe alone, but **the pair is not**.
Someone calling `total()` between them would see money missing. `main` only calls `total()` before the threads start and after they finish, so we always see 50.
The `LOCK` in `total()` is a leftover: `transfer` never takes it, so it protects nothing.
This comes back later with Postgres, where a **transaction** makes the pair safe.

### Pool and `Future`

- **`newFixedThreadPool(8)`**: 8 threads share 1000 jobs, instead of us making 1000 threads.
- **`submit`** returns a **`Future`**, a ticket for a job that will finish later.
- **`fu.get()`** waits for that job. It also throws if the job failed. Without it, a failed job would be silent.

---

## 5. What is still missing

In `Step3HttpServer` right now:

- [x] **A line that never ends.** Stopped after 8192 bytes. See section 1.
- [x] **Too many headers.** Refused after 100 with a 431. See "Headers" in section 2.
- [x] **Query strings.** Cut off before routing. See "Query string" in section 2.
- [x] **Chunked bodies.** Refused with a 501. See "Chunked bodies" in section 2.
- [x] **Slow drip, headers.** Cut off after 10 s. See "The 10-second deadline" in section 2.
- [ ] **Slow drip, body.** *(current lesson)* The deadline is checked inside `readLine`, but the body is read by `in.readNBytes`, which never looks at it. **Seen:** a client sending one body byte a second was still connected after 24 s. Fix: our own `readBody` that checks the deadline.
- [ ] **Too many clients at once.** Virtual threads removed the limit of 50 and nothing replaced it. Fix: 503.
- [ ] **Clean shutdown.** Stopping the server cuts off requests that are halfway done.
- [ ] Small typo: `/slow` sends `0K` with a zero, not `OK`.

### The plan: a wallet on our own server

The end project is a wallet backend (accounts, transfers, history) running on **our own HTTP server**, not on Spring.

1. Finish the list above.
2. Wallet API on our server, kept in memory.
3. Postgres, so money survives a restart.
4. HTTPS: the same server, with the connection encrypted by TLS.
5. NIO: rebuild the server's core so one thread looks after many connections, and compare it with virtual threads.
6. AOP by hand: add logging and timing around wallet methods with a Java proxy, the way Spring does it.
7. System design: caching, rate limiting, bloom filters and more, each added to the wallet.

---

### If you see `BindException: Address already in use`

Only one program can listen on a port at a time. This error means something is already on its port, usually your own old server.
Stop the old one first (red square in IntelliJ), then start the new one.
Until you do, your tests talk to the **old** code.

### If port 8080 behaves strangely

On this computer, some program sits between the client and port 8080 (8888 too). The client talks to that program, and it talks to our server.
So when our server hangs up, the client may not notice: `Drip` keeps printing, and `HeaderFlood` prints `null`. The same code on 8081 behaves as expected.
Probably the antivirus, since 8080 and 8888 are common web ports, but we haven't proved which program it is. Use 8081 for these tests.

---

## 6. Word list

| Word | Meaning |
|---|---|
| Byte | A number from 0 to 255. Everything on the network is bytes |
| Stream | Bytes arriving in order, with no marks for where a message ends |
| Port | A number that says which program on the computer should get the data |
| TCP | Delivers bytes in order, and resends lost ones. Knows nothing about HTTP |
| HTTP | The rules for what those bytes mean: first line, headers, empty line, body |
| `\r\n` | End of a line in HTTP |
| Block | Wait, doing nothing, until something is ready |
| EOF | "End of file": no more data. In `read()` it shows up as `-1` |
| Keep-alive | Use one connection for many requests |
| try-with-resources | `try (x)`: closes `x` for you, even when there is an error |
| Atomic | Happens completely or not at all. Nobody sees it half done |
| Deadlock | Two threads each waiting for something the other one holds |
