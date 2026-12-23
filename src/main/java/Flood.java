import java.io.OutputStream;
import java.net.Socket;
import java.util.Arrays;

public class Flood {
    static void main() throws Exception{
        try(Socket s = new Socket("localhost",8080)){
            OutputStream out = s.getOutputStream();
            byte[] chunk = new byte[1_000_000];
            Arrays.fill(chunk, (byte) 'a');
            for(int mb = 1; mb <= 200 ; mb++){
                out.write(chunk);
                System.out.println("sent "+ mb + "MB");
            }
        }
    }
}
