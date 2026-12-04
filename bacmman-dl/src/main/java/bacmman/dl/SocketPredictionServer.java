package bacmman.dl;

import org.json.simple.parser.ParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.function.BooleanSupplier;

/**
 * Prediction server that communicates through a TCP connection (python script started with --listen), e.g. inside a
 * docker container whose port is published on the loopback interface.
 * The server accepts a single connection and first sends a "hello" message once tensorflow is imported. Until then
 * connections can be refused or closed (e.g. by docker's port proxy while the server is not listening): they are retried.
 */
public class SocketPredictionServer extends PredictionServer {
    private static final Logger logger = LoggerFactory.getLogger(SocketPredictionServer.class);
    static final int RETRY_DELAY_MS = 200;
    Socket socket;
    final BooleanSupplier alive;
    final Runnable onStop;

    /**
     * @param alive false when the server has stopped (e.g. container not running): connection is not retried
     * @param onStop called when the server is closed (e.g. stops the container), can be null
     */
    public SocketPredictionServer(String serverName, BooleanSupplier alive, Runnable onStop) {
        super(serverName);
        this.alive = alive;
        this.onStop = onStop;
    }

    /**
     * Connects to the server, waiting for it to be ready.
     * @param timeoutSeconds maximum time to connect (includes the server start, i.e. tensorflow import)
     */
    public void connect(String host, int port, double timeoutSeconds) throws IOException {
        if (socket != null) throw new IllegalStateException("already connected");
        long deadline = System.currentTimeMillis() + (long) (timeoutSeconds * 1000);
        Socket s = null;
        IOException lastError = null;
        while (s == null) {
            if (alive != null && !alive.getAsBoolean()) throw new IOException("The " + serverName + " stopped while starting. " + diagnostic());
            if (System.currentTimeMillis() > deadline) throw new IOException("Time out (" + timeoutSeconds + "s) while starting the " + serverName + (lastError == null ? "" : " (" + lastError.getMessage() + ")") + ". " + diagnostic());
            Socket candidate = new Socket();
            try {
                candidate.setTcpNoDelay(true);
                candidate.setReceiveBufferSize(1 << 22);
                candidate.setSendBufferSize(1 << 22);
                candidate.connect(new InetSocketAddress(host, port), 2000);
                candidate.setSoTimeout((int) Math.max(1000, Math.min(Integer.MAX_VALUE, deadline - System.currentTimeMillis())));
                DataInputStream in = new DataInputStream(new BufferedInputStream(candidate.getInputStream(), 1 << 16));
                Message hello = readMessage(in);
                if (hello == null) throw new EOFException("connection closed");
                if ("error".equals(hello.header.get("status"))) {
                    closeSilently(candidate);
                    Object tb = hello.header.get("traceback");
                    if (tb != null) logger.error("{} error traceback: {}", serverName, tb);
                    throw new ServerError(serverName + " error: " + hello.header.get("message"));
                }
                candidate.setSoTimeout(0);
                s = candidate;
                startReading(in);
            } catch (ServerError e) {
                throw e;
            } catch (SocketTimeoutException e) {
                closeSilently(candidate);
                throw new IOException("Time out (" + timeoutSeconds + "s) while starting the " + serverName + ". " + diagnostic());
            } catch (IOException | ParseException e) { // not listening yet
                closeSilently(candidate);
                lastError = e instanceof IOException ? (IOException) e : new IOException(e);
                try {
                    Thread.sleep(RETRY_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("interrupted while connecting to the " + serverName);
                }
            }
        }
        socket = s;
        out = new BufferedOutputStream(socket.getOutputStream(), 1 << 20);
        logger.debug("connected to {} at {}:{}", serverName, host, port);
    }

    static class ServerError extends IOException {
        ServerError(String message) {
            super(message);
        }
    }

    static void closeSilently(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
        }
    }

    /**
     * @return a TCP port that is free on this machine at the time of the call
     */
    public static int findFreePort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0)) {
            ss.setReuseAddress(true);
            return ss.getLocalPort();
        }
    }

    /**
     * Records a log line of the server (e.g. from container logs)
     */
    public void log(String line) {
        if (line == null) return;
        for (String l : line.split("\r?\n")) logLine(l);
    }

    @Override
    public boolean isAlive() {
        return socket != null && !socket.isClosed() && (alive == null || alive.getAsBoolean());
    }

    @Override
    protected void stop() {
        if (socket != null) closeSilently(socket);
        if (onStop != null) {
            try {
                onStop.run();
            } catch (RuntimeException e) {
                logger.debug("error stopping {}", serverName, e);
            }
        }
    }
}
