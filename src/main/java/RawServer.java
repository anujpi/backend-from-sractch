import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;

public class RawServer {
   public static void main(String[]args) throws Exception{
       try(ServerSocket server = new ServerSocket(8080)){
           System.out.println("listening on 8080");
           while(true){
               Socket s = server.accept();
               new Thread(() ->{
                   try(s){
                       handle(s);
                   }catch (IOException e){
                       e.printStackTrace();
                   }
               }).start();
           }
       }
   }
   static void handle(Socket s) throws IOException{
       try { Thread.sleep(200); } catch (InterruptedException e) { }   // fake slow database
       var in = new BufferedReader(new InputStreamReader(s.getInputStream()));

       String line;
       while ((line = in.readLine()) != null && !line.isEmpty()) {
           System.out.println(line);
       }
       String body = "hello\n";
       var out = s.getOutputStream();
       out.write(("HTTP/1.1 200 OK\r\n" + "Content-Length: " + body.length() + "\r\n" + "\r\n" + body).getBytes());
       out.flush();
   }
}
