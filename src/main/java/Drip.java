import java.io.OutputStream;
import java.net.Socket;

// for slow clients
public class Drip {
    static void main() throws Exception{
        try(Socket s = new Socket("localhost",8081)){
            OutputStream out = s.getOutputStream();
            out.write("GET / HTTP/1.1\r\nh: ".getBytes());
            for(int sec = 1; sec <= 30 ; sec++){
                Thread.sleep(1000);
                out.write('a');
                System.out.println("still connected after" + sec + " s");
            }
        }
    }
}
