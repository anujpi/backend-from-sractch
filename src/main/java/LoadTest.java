import java.io.IOException;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class LoadTest {
    public static void main(String[] a) throws Exception {
        int n = Integer.parseInt(a[0]);                 // how many simultaneous clients
        long[] lat = new long[n];
        AtomicInteger ok = new AtomicInteger(), fail = new AtomicInteger();

        long t0 = System.nanoTime();
        try (var ex = Executors.newVirtualThreadPerTaskExecutor()) {   // virtual threads so the TEST isn't the bottleneck
            for (int i = 0; i < n; i++) {
                int id = i;
                ex.submit(() -> {
                    long s = System.nanoTime();
                    try (var sock = new Socket("localhost", 8080)) {
                        sock.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes());
                        sock.getInputStream().readAllBytes();      // wait for the server to finish and close
                        ok.incrementAndGet();
                    } catch (IOException e) {
                        fail.incrementAndGet();
                    }
                    lat[id] = (System.nanoTime() - s) / 1_000_000;
                });
            }
        }                                                           // waits for all of them
        long total = (System.nanoTime() - t0) / 1_000_000;

        Arrays.sort(lat);
        System.out.println("clients=" + n + " ok=" + ok + " fail=" + fail + " total=" + total + "ms"
                + "  median=" + lat[n / 2] + "ms  p99=" + lat[(int) (n * 0.99)] + "ms  max=" + lat[n - 1] + "ms");
    }
}