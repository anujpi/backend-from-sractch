import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.Executors;

// STEP 2 - same code shape as Step 1, one line changed: the executor.
//
// Executors.newVirtualThreadPerTaskExecutor() starts ONE VIRTUAL thread
// per request instead of reusing 50 OS threads.
//
// Why this fixes Step 1's ceiling:
//   A platform (OS) thread costs ~1MB of stack and an OS scheduling slot,
//   so you can only afford a few thousand. A virtual thread is a plain
//   Java object (~a few KB) run by the JVM on a small pool of "carrier"
//   OS threads. When your code blocks - Thread.sleep(), socket read,
//   JDBC call - the JVM parks the virtual thread and lets the carrier
//   run someone else. The 200ms sleep no longer holds an OS thread.
//
//   So 10,000 clients sleeping 200ms = 10,000 cheap virtual threads
//   parked, and only a handful of real threads doing actual work.
//   Throughput for this sleep-heavy workload jumps from ~250/s (Step 1)
//   to "as fast as clients can connect".
//
// What virtual threads do NOT fix (remember this, it's the exam question):
//   * CPU-bound work. If handle() crunched numbers for 200ms instead of
//     sleeping, virtual threads would be no faster - the carriers are
//     still real threads and there are only ~core-count of them.
//   * A bounded downstream. If the "sleep" were a real database with a
//     50-connection pool, 10,000 virtual threads would just queue on the
//     DB instead. You'd re-add a Semaphore(50) around the DB call - the
//     bound moves, it doesn't disappear.
//   * Pinning: code holding a monitor or in a native call while blocking
//     can pin a carrier. (Much improved in Java 24/25: synchronized no
//     longer pins, JEP 491.) Check with -Djdk.tracePinnedThreads=full.
//
// Style note: notice we went BACK to "one thread per request" - the
// exact shape of your original RawServer. The lesson isn't "threads per
// request are bad", it's "OS threads per request are bad". Virtual
// threads make the simple, readable, blocking style scalable again.
public class Step2VirtualServer {
    public static void main(String[] args) throws Exception {
        try (ServerSocket server = new ServerSocket(8080);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            System.out.println("step2 virtual threads listening on 8080");
            while (true) {
                Socket s = server.accept();
                pool.submit(() -> {
                    try (s) { handle(s); }
                    catch (IOException e) { /* client vanished - normal */ }
                });
            }
        }
    }

    static void handle(Socket s) throws IOException {
        s.setSoTimeout(5000);
        var in = new BufferedReader(new InputStreamReader(s.getInputStream()));
        String line;
        while ((line = in.readLine()) != null && !line.isEmpty()) {
            System.out.println(line);
        }
        try { Thread.sleep(200); } catch (InterruptedException e) { } // fake slow DB
        String body = "hello\n";
        var out = s.getOutputStream();
        out.write(("HTTP/1.1 200 OK\r\n" + "Content-Length: " + body.length() + "\r\n" + "\r\n" + body).getBytes());
        out.flush();
    }
}
