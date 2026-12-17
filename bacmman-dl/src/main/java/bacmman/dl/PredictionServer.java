package bacmman.dl;

import bacmman.core.Core;
import bacmman.data_structure.dao.UUID;
import bacmman.dl.wsl.ArrayCodec.ArraySpec;
import bacmman.dl.wsl.ArrayCodec.DType;
import bacmman.utils.JSONUtils;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.ParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Client of the python prediction server (resource {@value #SCRIPT_RESOURCE}), which loads a TensorFlow SavedModel and
 * predicts the arrays it receives. See the protocol in the python script.
 * Data is streamed (no file is written), through the process' stdin / stdout ({@link ProcessPredictionServer}) or a TCP
 * connection ({@link SocketPredictionServer}).
 * Responses are read by a background thread, so that a request can be sent while the previous one is being processed.
 */
public abstract class PredictionServer implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(PredictionServer.class);
    public static final String SCRIPT_RESOURCE = "/dl/bacmman_dl_server.py";
    public static final String SCRIPT_NAME = "bacmman_dl_server.py";
    static final String USER_LOG_PREFIX = "BACMMAN> ";
    static final String[] IGNORED_STDERR = {"cpu_feature_guard", "TF_ENABLE_ONEDNN_OPTS", "successful NUMA node read", "Unable to register cu", "computation placer already registered", "oneDNN custom operations", "WARNING: All log messages before absl::InitializeLog"};
    static final Object EOF = new Object();

    public static class Message {
        public final JSONObject header;
        public final List<ArraySpec> specs;
        public final List<byte[]> data;
        Message(JSONObject header, List<ArraySpec> specs, List<byte[]> data) {
            this.header = header;
            this.specs = specs;
            this.data = data;
        }
    }

    protected final String serverName; // used in messages, e.g. "WSL prediction server"
    protected OutputStream out;
    protected final BlockingQueue<Object> responses = new LinkedBlockingQueue<>();
    protected final Deque<String> stderrTail = new ArrayDeque<>();
    protected volatile boolean closing;

    protected PredictionServer(String serverName) {
        this.serverName = serverName;
    }

    /**
     * Copies the python script to a file
     * @param dir directory of the file
     * @param uniqueName if true a unique file name is used, otherwise {@value #SCRIPT_NAME}
     */
    public static Path extractScript(Path dir, boolean uniqueName) throws IOException {
        Files.createDirectories(dir);
        Path target = dir.resolve(uniqueName ? SCRIPT_NAME.replace(".py", "_" + UUID.get().toHexString() + ".py") : SCRIPT_NAME);
        try (InputStream is = PredictionServer.class.getResourceAsStream(SCRIPT_RESOURCE)) {
            if (is == null) throw new IOException("resource not found: " + SCRIPT_RESOURCE);
            Files.copy(is, target, StandardCopyOption.REPLACE_EXISTING);
        }
        target.toFile().setReadable(true, false); // e.g. read by another user inside a docker container
        return target;
    }

    /**
     * Starts reading responses from the server
     */
    protected void startReading(InputStream in) {
        Thread reader = new Thread(() -> readResponses(in), "PredictionServer-reader");
        reader.setDaemon(true);
        reader.start();
    }

    /**
     * Converts a path of this system to the corresponding path for the server
     */
    public String translatePath(String path) {
        return path;
    }

    // ------------------------------------------------------------------------------------------- sending
    public void send(JSONObject header, List<ArraySpec> specs, List<byte[]> data) throws IOException {
        JSONObject h = new JSONObject();
        h.putAll(header);
        if (specs != null && !specs.isEmpty()) {
            JSONArray arrays = new JSONArray();
            for (ArraySpec s : specs) {
                JSONObject a = new JSONObject();
                a.put("name", s.name);
                a.put("dtype", s.dtype.name);
                JSONArray shape = new JSONArray();
                for (long l : s.shape) shape.add(l);
                a.put("shape", shape);
                arrays.add(a);
            }
            h.put("arrays", arrays);
        }
        byte[] headerBytes = h.toJSONString().getBytes(StandardCharsets.UTF_8);
        if (out == null) throw new IOException(serverName + " not connected");
        synchronized (out) {
            writeIntLE(out, headerBytes.length);
            out.write(headerBytes);
            if (data != null) for (byte[] d : data) out.write(d);
            out.flush();
        }
    }

    static void writeIntLE(OutputStream os, int v) throws IOException {
        os.write(v & 0xFF);
        os.write((v >>> 8) & 0xFF);
        os.write((v >>> 16) & 0xFF);
        os.write((v >>> 24) & 0xFF);
    }

    // ------------------------------------------------------------------------------------------- receiving
    /**
     * Waits for the next response.
     * @throws RuntimeException if the server reported an error, stopped, or did not answer within the timeout
     */
    public Message receive(double timeoutSeconds, String context) {
        Object r;
        try {
            r = timeoutSeconds > 0 ? responses.poll((long) (timeoutSeconds * 1000), TimeUnit.MILLISECONDS) : responses.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while waiting for the " + serverName, e);
        }
        if (r == null) throw new RuntimeException("Time out (" + timeoutSeconds + "s) while " + context + " (" + serverName + ")");
        if (r == EOF) throw new RuntimeException("The " + serverName + " stopped while " + context + ". " + diagnostic());
        if (r instanceof Throwable) throw new RuntimeException("Error communicating with the " + serverName + " while " + context, (Throwable) r);
        Message m = (Message) r;
        if ("error".equals(m.header.get("status"))) {
            Object tb = m.header.get("traceback");
            if (tb != null) logger.error("{} error traceback: {}", serverName, tb);
            throw new RuntimeException(serverName + " error while " + context + ": " + explainError(String.valueOf(m.header.get("message"))));
        }
        return m;
    }

    /** CUDA errors raised when TensorFlow has no compiled code for the GPU (e.g. a GPU more recent than the TensorFlow version) */
    static final String[] UNSUPPORTED_GPU_ERRORS = {"CUDA_ERROR_INVALID_HANDLE", "CUDA_ERROR_NO_BINARY_FOR_GPU", "CUDA_ERROR_INVALID_PTX", "CUDA_ERROR_UNSUPPORTED_PTX_VERSION", "no kernel image is available"};

    /**
     * @param message error message of the server
     * @return the message, preceded by an explanation for the user when the cause is known (out of GPU memory, GPU not supported by the TensorFlow version)
     */
    public static String explainError(String message) {
        if (message == null) return null;
        String firstLine = message.split("\n")[0];
        if (message.contains("ResourceExhausted") || message.toLowerCase().contains("out of memory")) return "out of GPU memory: reduce the Batch Size or select Half Precision (" + firstLine + ")";
        for (String e : UNSUPPORTED_GPU_ERRORS) {
            if (message.contains(e)) return "the GPU is probably not supported by this TensorFlow version (" + e + "): recent GPUs need a recent TensorFlow version. Choose a more recent TensorFlow version in the engine parameters, or leave the Visible GPU List blank to run on the CPU. Details: " + message;
        }
        return message;
    }

    /**
     * Reads one message
     * @return null at end of stream
     */
    protected Message readMessage(DataInputStream in) throws IOException, ParseException {
        int b0 = in.read();
        if (b0 < 0) return null;
        int b1 = in.readUnsignedByte(), b2 = in.readUnsignedByte(), b3 = in.readUnsignedByte();
        int size = b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
        if (size <= 0 || size > (1 << 24)) { // not the protocol: e.g. an error message of wsl.exe
            recordTextOutput(new byte[]{(byte) b0, (byte) b1, (byte) b2, (byte) b3}, in);
            throw new IOException("unexpected output of the " + serverName);
        }
        byte[] headerBytes = new byte[size];
        in.readFully(headerBytes);
        JSONObject header = JSONUtils.parse(new String(headerBytes, StandardCharsets.UTF_8));
        List<ArraySpec> specs = new ArrayList<>();
        List<byte[]> data = new ArrayList<>();
        JSONArray arrays = (JSONArray) header.get("arrays");
        if (arrays != null) {
            for (Object o : arrays) {
                JSONObject a = (JSONObject) o;
                JSONArray shapeJ = (JSONArray) a.get("shape");
                long[] shape = new long[shapeJ.size()];
                for (int i = 0; i < shape.length; ++i) shape[i] = ((Number) shapeJ.get(i)).longValue();
                ArraySpec spec = new ArraySpec((String) a.get("name"), DType.fromName((String) a.get("dtype")), shape);
                long n = spec.byteCount();
                if (n > Integer.MAX_VALUE - 16) throw new IOException("Prediction too large to be transferred (" + spec + "): reduce the batch size");
                byte[] d = new byte[(int) n];
                in.readFully(d);
                specs.add(spec);
                data.add(d);
            }
        }
        return new Message(header, specs, data);
    }

    void readResponses(InputStream is) {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(is, 1 << 16))) {
            while (true) {
                Message m = readMessage(in);
                if (m == null) break;
                responses.add(m);
            }
        } catch (EOFException e) {
            // server stopped
        } catch (IOException | ParseException | RuntimeException e) {
            if (!closing) {
                logger.error("error reading {} output", serverName, e);
                responses.add(e);
            }
        }
        responses.add(EOF);
    }

    void recordTextOutput(byte[] start, InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write(start);
        byte[] buf = new byte[8192];
        int r = in.read(buf);
        if (r > 0) bos.write(buf, 0, r);
        String text = new String(bos.toByteArray(), StandardCharsets.UTF_8).replace("\u0000", "");
        logger.error("unexpected output of the {}: {}", serverName, text);
        synchronized (stderrTail) {
            for (String l : text.split("\r?\n")) if (!l.trim().isEmpty()) stderrTail.addLast(l.trim());
        }
    }

    /**
     * Handles a log line of the server: lines starting with {@value #USER_LOG_PREFIX} are displayed to the user
     */
    protected void logLine(String line) {
        String l = line.replace("\u0000", "").trim(); // wsl.exe may write UTF-16 despite WSL_UTF8
        if (l.isEmpty()) return;
        synchronized (stderrTail) {
            stderrTail.addLast(l);
            while (stderrTail.size() > 60) stderrTail.removeFirst();
        }
        if (l.startsWith(USER_LOG_PREFIX)) {
            String msg = l.substring(USER_LOG_PREFIX.length());
            logger.info("{}: {}", serverName, msg);
            Core.userLog(msg);
        } else if (Arrays.stream(IGNORED_STDERR).noneMatch(l::contains)) {
            logger.debug("{}: {}", serverName, l);
        }
    }

    protected void readLogLines(InputStream is) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) logLine(line);
        } catch (IOException e) {
            // process ended
        }
    }

    protected String getLogTail(int maxLines) {
        String tail;
        synchronized (stderrTail) {
            tail = String.join("\n", stderrTail);
        }
        String[] lines = tail.split("\n");
        return String.join("\n", Arrays.copyOfRange(lines, Math.max(0, lines.length - maxLines), lines.length));
    }

    /**
     * @return explanation of why the server stopped, from its last log messages
     */
    public String diagnostic() {
        return "Last messages:\n" + getLogTail(15);
    }

    public abstract boolean isAlive();

    /**
     * Releases resources (process, connection...) once the exit command has been sent
     */
    protected abstract void stop();

    @Override
    public void close() {
        closing = true;
        try {
            JSONObject exit = new JSONObject();
            exit.put("cmd", "exit");
            send(exit, null, null);
        } catch (IOException | RuntimeException e) {
            // already stopped
        }
        try {
            if (out != null) out.close();
        } catch (IOException e) {
        }
        stop();
    }
}
