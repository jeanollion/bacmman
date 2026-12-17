package bacmman.dl;

import org.junit.Test;

import static org.junit.Assert.*;

public class PredictionServerErrorTest {
    // error message of TensorFlow 2.18 on a GPU it has no compiled code for (RTX 5090)
    static final String INVALID_HANDLE = "InternalError: Graph execution error:\n\nDetected at node DiSTNet2D/EncoderLayer2_Op0_ResConv2D5x5/add defined at (most recent call last):\n" +
            "  (0) INTERNAL:  'cuLaunchKernel(function, gridX, gridY, gridZ, blockX, blockY, blockZ, 0, reinterpret_cast<CUstream>(stream), params, nullptr)' failed with 'CUDA_ERROR_INVALID_HANDLE'";

    @Test
    public void unsupportedGPU() {
        String m = PredictionServer.explainError(INVALID_HANDLE);
        assertTrue(m, m.startsWith("the GPU is probably not supported by this TensorFlow version (CUDA_ERROR_INVALID_HANDLE)"));
        assertTrue("original message kept", m.endsWith(INVALID_HANDLE));
        assertTrue(PredictionServer.explainError("CUDA error: no kernel image is available for execution on the device").contains("not supported by this TensorFlow version"));
    }

    @Test
    public void outOfMemory() {
        String m = PredictionServer.explainError("ResourceExhaustedError: OOM when allocating tensor\nmore");
        assertEquals("out of GPU memory: reduce the Batch Size or select Half Precision (ResourceExhaustedError: OOM when allocating tensor)", m);
    }

    @Test
    public void otherErrorsUnchanged() {
        assertEquals("ValueError: Model expects 2 inputs, received 1", PredictionServer.explainError("ValueError: Model expects 2 inputs, received 1"));
        assertNull(PredictionServer.explainError(null));
    }
}
