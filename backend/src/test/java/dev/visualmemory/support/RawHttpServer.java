package dev.visualmemory.support;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A server that sends exactly the bytes a test gives it, also those that break the rules of HTTP:
 * {@link AiServiceStub} cannot do that, because the JDK's server keeps them.
 *
 * <p>It counts a connection as open until the client has closed its side, also if the server was the
 * first to close. So a test can see whether the client lets go of it.
 */
public final class RawHttpServer implements AutoCloseable {

    /** Writes one whole answer. The connection stays open for another request unless this throws. */
    @FunctionalInterface
    public interface Answer {
        void writeTo(OutputStream connection) throws IOException, InterruptedException;
    }

    /** To be thrown by an {@link Answer}: the server sends nothing more on this connection. */
    public static final class CloseConnection extends IOException {
    }

    private final ServerSocket server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger openConnections = new AtomicInteger();
    private volatile Answer answer;

    private RawHttpServer(ServerSocket server) {
        this.server = server;
    }

    public static RawHttpServer start() {
        try {
            RawHttpServer rawServer = new RawHttpServer(new ServerSocket(0, 100, InetAddress.getLoopbackAddress()));
            rawServer.executor.submit(rawServer::acceptConnections);
            return rawServer;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    /** The answer to every request from now on. */
    public void answerWith(Answer newAnswer) {
        answer = newAnswer;
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getLocalPort();
    }

    public int openConnections() {
        return openConnections.get();
    }

    /** A status line and these headers, with the line breaks of HTTP. */
    public static byte[] head(int status, String... headers) {
        String head = "HTTP/1.1 " + status + " Made-Up\r\n" + String.join("\r\n", headers) + "\r\n\r\n";
        return head.getBytes(StandardCharsets.US_ASCII);
    }

    /** One piece of a body with {@code Transfer-Encoding: chunked}. An empty piece ends the body. */
    public static void writeChunk(OutputStream connection, byte[] piece) throws IOException {
        connection.write((Integer.toHexString(piece.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        connection.write(piece);
        connection.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        connection.flush();
    }

    private void acceptConnections() {
        while (!server.isClosed()) {
            try {
                Socket connection = server.accept();
                openConnections.incrementAndGet();
                executor.submit(() -> serve(connection));
            } catch (IOException closed) {
                return;
            }
        }
    }

    private void serve(Socket connection) {
        try (connection) {
            BufferedReader requests =
                    new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.US_ASCII));
            try {
                while (readRequest(requests)) {
                    answer.writeTo(connection.getOutputStream());
                    connection.getOutputStream().flush();
                }
            } catch (CloseConnection asked) {
                connection.shutdownOutput();
                waitForTheClientToClose(requests);
            }
        } catch (IOException connectionEnded) {
            // The client has closed it.
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            openConnections.decrementAndGet();
        }
    }

    private static void waitForTheClientToClose(BufferedReader requests) throws IOException {
        while (requests.read() != -1) {
            // Nothing is expected any more.
        }
    }

    /** Reads a request without a body. False if the client has closed the connection. */
    private static boolean readRequest(BufferedReader requests) throws IOException {
        String line = requests.readLine();
        while (line != null && !line.isEmpty()) {
            line = requests.readLine();
        }
        return line != null;
    }

    @Override
    public void close() throws IOException {
        server.close();
        executor.shutdownNow();
    }
}
