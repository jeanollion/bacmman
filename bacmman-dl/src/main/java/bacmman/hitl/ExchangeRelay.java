package bacmman.hitl;

import java.nio.file.Path;

/**
 * Transfers the files of a human-in-the-loop session between this computer and a training process that does not share its file system (e.g. a container on a remote host).
 * <ul>
 *     <li>the training directory: sample files, manifest (after the samples it lists) and control file are sent when written ({@link #hitlDirChanged}); the status file is received</li>
 *     <li>the exchange directory: model specs are received; each prediction request is sent and its result received ({@link #requestWritten})</li>
 * </ul>
 * With a relay, the session and the prediction engine keep using local files: the relay mirrors them.
 */
public interface ExchangeRelay {
    /**
     * Called after files of the training directory of the session have been written (samples and manifest, control)
     */
    void hitlDirChanged();

    /**
     * Called after a prediction request file has been written (complete) in the local exchange directory: it is sent, then the output (or error) file is written in the local exchange directory when available
     * @param timeoutMs time after which the request is abandoned
     */
    void requestWritten(Path inputFile, long timeoutMs);
}
