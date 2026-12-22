import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

// STEP 1 - same server, but a BOUNDED pool instead of `new Thread()` per request.
//
// What changed vs RawServer, and why:
//  1. Fixed 50 worker threads, reused forever. No thread-creation cost per
//     request, and memory is capped: 50 stacks, not N stacks for N clients.
//  2. Bounded queue (100 waiting jobs). RawServer had NO limit at all: 100k
//     clients = 100k threads queued in your RAM. Here, when the queue is
//     full we REJECT fast (close the socket) instead of dying slowly.
//     Failing fast is a feature: the client learns "try again" in 1ms
//     instead of hanging 30s and then timing out anyway.
//  3. setSoTimeout(5000): a client that connects and sends nothing (or
//     sends one byte per minute - a "slow loris") no longer owns a worker
//     forever. After 5s of silence the read throws and we free the thread.
//  4. We READ the request first, THEN do the slow work. RawServer slept
//     200ms before reading, so it paid the expensive part before it even
//     knew what was asked. Parse first, work second - always.
//
// The deliberate weakness left in (so you can measure it):
//     The slow work is still Thread.sleep() ON a worker thread.
//     50 workers x (1 request / 200ms) = max ~250 requests/second, no
//     matter how many clients arrive. Extra clients just sit in the queue,
//     so p99 latency explodes while throughput stays flat. That ceiling is
//     exactly what Step 2 removes. Run LoadTest against both and watch it.
public class Step1PooledServer {
    public static void main(String[] args) throws Exception {
        var pool = new ThreadPoolExecutor(
                50, 50,                       // core = max = 50 threads, never more
                0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(100), // at most 100 more waiting
                new ThreadPoolExecutor.AbortPolicy()); // reject when full

        try (ServerSocket server = new ServerSocket(8080)) {
            System.out.println("step1 pooled listening on 8080 (50 threads, queue 100)");
            while (true) {
                Socket s = server.accept();          // accept loop itself never blocks on work
                try {
                    pool.submit(() -> {
                        try (s) { handle(s); }
                        catch (IOException e) { /* client vanished - normal */ }
                    });
                } catch (RejectedExecutionException full) {
                    s.close(); // overloaded: say no immediately, don't queue forever
                }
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
