import java.io.*;
import java.net.Socket;

public class HeaderFlood {
    static final int N = 101;

    static void main() throws Exception {
        try (Socket s = new Socket("localhost", 8081)) {
            var out = new BufferedOutputStream(s.getOutputStream());
            out.write("GET / HTTP/1.1\r\n".getBytes());
            for (int i = 1; i <= N; i++) out.write(("h" + i + ": x\r\n").getBytes());
            out.write("\r\n".getBytes());
            out.flush();
            var in = new BufferedReader(new InputStreamReader(s.getInputStream()));
            System.out.println(in.readLine());
        }
    }
}