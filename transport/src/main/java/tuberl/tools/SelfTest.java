package tuberl.tools;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.Random;

/**
 * Writes a payload to host:port, reads the same number of bytes back and
 * compares them. Used to verify the Java transport against the Go tunnel under
 * load.
 *
 * <pre>
 *   SelfTest 127.0.0.1 50000 262144
 * </pre>
 */
public final class SelfTest {

    public static void main(String[] args) throws Exception {
        String host = args.length > 0 ? args[0] : "127.0.0.1";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 50000;
        int size = args.length > 2 ? Integer.parseInt(args[2]) : 262144;

        byte[] payload = new byte[size];
        new Random(42).nextBytes(payload);

        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 5000);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(30000);

        OutputStream out = socket.getOutputStream();
        InputStream in = socket.getInputStream();

        long start = System.nanoTime();
        Thread writer = new Thread(() -> {
            try {
                out.write(payload);
                out.flush();
            } catch (Exception e) {
                System.err.println("write failed: " + e);
            }
        });
        writer.start();

        byte[] echoed = new byte[size];
        int read = 0;
        while (read < size) {
            int n = in.read(echoed, read, size - read);
            if (n < 0) {
                break;
            }
            read += n;
        }
        writer.join();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        boolean equal = read == size && Arrays.equals(echoed, payload);
        System.out.printf("echo: %d/%d bytes in %d ms, equal=%s, throughput=%.2f MB/s%n",
                read, size, elapsedMs, equal, elapsedMs == 0 ? 0.0 : (size / 1024.0 / 1024.0) / (elapsedMs / 1000.0));
        socket.close();
        System.exit(equal ? 0 : 1);
    }
}
