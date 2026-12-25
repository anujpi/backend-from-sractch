import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.io.*;
import java.util.*;

public class Step3HttpServer {
    public static void main(String[]args) throws Exception{
        try(ServerSocket server = new ServerSocket(8081);
            var pool = Executors.newVirtualThreadPerTaskExecutor()){
            System.out.println("Step3 http listening on 8081");
            while(true){
                Socket s = server.accept();
                pool.submit(()->{
                    try (s) {
                        try {
                            handle(s);
                        } catch (RuntimeException e) {
                            e.printStackTrace();
                            respond(s.getOutputStream(), 500, "Internal Server Error", bytes("server error\n"), false);
                        }
                    } catch (IOException e) { }
                });
            }
        }
    }
    static void handle(Socket s) throws IOException{
        s.setSoTimeout(5000);
        InputStream in = new BufferedInputStream(s.getInputStream());
        OutputStream out = s.getOutputStream();
        try{
            while(true){
                long deadline = System.nanoTime() + 10_000_000_000L;
                String requestLine = readLine(in,deadline);
                if(requestLine == null) return; // client closed
                if(requestLine.isEmpty()) continue; // tolerate stray blank lines

                String[] parts = requestLine.split(" ");
                if(parts.length != 3){
                    respond(out,400,"Bad Request",bytes("bad request\n"),false);
                    return;
                }
                String method = parts[0], path = parts[1], version = parts[2];
                // for query strings
                int q = path.indexOf('?');
                if(q >= 0) path = path.substring(0,q);
                // making a lookup table for the headers
                Map<String, String> headers = new HashMap<>();
                String line;
                int count = 0;
                while((line = readLine(in,deadline)) != null && !line.isEmpty()){
                    if(++count > 100) { respond(out,431,"Request Header Fields Too Large",bytes("too many headers\n"),false); return ;}
                    int colon = line.indexOf(':');
                    if(colon > 0)
                        headers.put(line.substring(0,colon).trim().toLowerCase(Locale.ROOT),line.substring(colon+1).trim());
                }
                if(line == null) return;
                if(headers.containsKey("transfer-encoding")){respond(out,501,"Not Implemented",bytes("chunked not supported\n"),false); return ;}
                int length = 0;
                try{ length = Integer.parseInt(headers.getOrDefault("content-length", "0"));}
                catch(NumberFormatException e){
                    respond(out,400,"Bad Request",bytes("bad length\n"),false);
                    return;
                }
                if (length < 0 || length > 1_000_000) {
                    respond(out, 400, "Bad Request", bytes("bad length\n"), false);
                    return;
                }
                byte[] body = length == 0 ? new byte[0] : in.readNBytes(length);
                if(body.length < length) return;
                // routing , responding and the helpers
                String conn = headers.getOrDefault("connection", "");
                boolean keepAlive = version.equals("HTTP/1.1") ? !conn.equalsIgnoreCase("close") : conn.equalsIgnoreCase("keep-alive");
                int status;
                String reason; byte[] resp;
                switch (path){
                    case "/" -> {status = 200; reason = "OK"; resp = bytes("hello\n");}
                    case "/health" -> {status = 200; reason = "OK"; resp = bytes("ok\n");}
                    case "/slow" -> {sleep(); status = 200; reason = "0K"; resp = bytes("slow hello\n");}
                    case "/crash" -> throw new RuntimeException("boom");
                    case "/echo" -> {
                        if(method.equals("POST")) {status = 200; reason = "OK"; resp = body;}
                        else{ status = 405; reason = "Method Not Allowed"; resp = bytes("use POST\n");}
                        }
                    default -> {status = 404; reason = "Not Found"; resp = bytes("no such path\n");}
                    }
                    respond(out,status,reason,resp,keepAlive);
                if(!keepAlive) return;
                }
            }catch (SocketTimeoutException idle){
            // no request for 5s: just close the connection
        }
    }

    private static void respond(OutputStream out, int status, String reason, byte[] body, boolean keepAlive) throws IOException{
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n"
                + "\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static String readLine(InputStream in,long deadline) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while((b = in.read()) != -1){
            if(b == '\n') break;
            if(System.nanoTime() - deadline > 0) throw new SocketTimeoutException("request too slow");
            if(buf.size() >= 8192) throw new IOException("line too long");
            buf.write(b);
        }
        if(b == -1 && buf.size() == 0) return null;
        String s = buf.toString(StandardCharsets.UTF_8);
        return s.endsWith("\r") ? s.substring(0,s.length()-1) : s;
    }
    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
    static void sleep(){
        try { Thread.sleep(200); }
        catch (InterruptedException e){}
    }
}
