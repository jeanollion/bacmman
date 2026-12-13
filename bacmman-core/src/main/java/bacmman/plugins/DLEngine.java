package bacmman.plugins;

import bacmman.configuration.parameters.*;
import bacmman.core.ProgressCallback;
import bacmman.image.Image;
import bacmman.processing.ResizeUtils;

import java.util.Arrays;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.stream.IntStream;

public interface DLEngine extends Plugin, PersistentConfiguration {
    static int getSizeZ(Image[][]... inputNC) {
        ToIntFunction<Image[][]> getZ = iNC -> {
            int[] sizeZ = IntStream.range(0, iNC[0].length).map(c -> ResizeUtils.getSizeZ(iNC, c)).distinct().toArray();
            assert sizeZ.length == 1 : "different sizeZ among channels";
            return sizeZ[0];
        };
        int[] sizeZ = Arrays.stream(inputNC).mapToInt(getZ).distinct().toArray();
        assert sizeZ.length == 1 : "different sizeZ among inputs";
        return sizeZ[0];
    }

    static int[] parseGPUList(String gpuList) {
        if (gpuList==null || gpuList.isEmpty()) return new int[0];
        String[] split = gpuList.split(",");
        return Arrays.stream(split).filter(s->!s.isEmpty()).mapToInt(Integer::parseInt).toArray();
    }

    /**
     *
     * @param inputNC
     * @return prediction. shape: output / batch / channel
     */
    Image[][][] process(Image[][]... inputNC); // O, N, C

    /**
     * Same as {@link #process(Image[][]...)}, reporting progress.
     * Engines that divide the samples into batches report progress after each batch; the default implementation reports it at the end.
     * @param progress incremented by {@code steps} in total: {@code steps} x (number of samples of the batch) / (total number of samples) after each batch
     * @param steps number of steps of {@code progress} corresponding to this call
     * @param inputNC
     * @return prediction. shape: output / batch / channel
     */
    default Image[][][] process(ProgressCallback.SubProgress progress, double steps, Image[][]... inputNC) {
        Image[][][] res = process(inputNC);
        if (progress != null) progress.increment(steps);
        return res;
    }
    void init();
    int getNumOutputArrays();
    int getNumInputArrays();
    default String[] getOutputNames() {return null;} // can return null
    default String[] getInputNames() {return null;} // can return null
    DLEngine setOutputNumber(int outputNumber);
    DLEngine setInputNumber(int inputNumber);
    void close();
    int[] getGPUs();

    /**
     * Problem that prevents the engine from running (error), or that the user should know before running it (warning),
     * e.g. not enough disk space to install the engine
     */
    class InstallationIssue {
        public final boolean error;
        public final String message;
        public InstallationIssue(boolean error, String message) {
            this.error = error;
            this.message = message;
        }
        @Override
        public String toString() {
            return (error ? "Error: " : "Warning: ") + message;
        }
    }

    /**
     * @return true if the GPU memory used by the engine is only released when BACMMAN is closed (TensorFlow running
     * inside BACMMAN, e.g. TF2Engine): other engines that use the same GPU in the same task (UnixEngine, DockerEngine...,
     * whose memory is released when they are closed) may then run out of GPU memory after the first position
     */
    default boolean keepsGPUMemory() {
        return false;
    }

    /**
     * @return the engine that actually runs the predictions (e.g. the engine chosen as default, for DefaultEngine)
     */
    default DLEngine getEffectiveEngine() {
        return this;
    }

    /**
     * Checks, without starting the engine, that it can run on this computer. Called when a task is validated.
     * @return null if there is no issue
     */
    default InstallationIssue checkInstallation() {
        return null;
    }

    enum Z_AXIS {Z, CHANNEL, BATCH}

    static boolean setZAxis(PluginParameter<DLEngine> pp, Z_AXIS zAxis) {
        ConditionalParameter<DLEngine.Z_AXIS> zAxisParam = ParameterUtils.getParameter(ConditionalParameter.class, pp.getParameters(), p -> p.getActionValue() instanceof DLEngine.Z_AXIS);
        if (zAxisParam == null) {
            EnumChoiceParameter<DLEngine.Z_AXIS> zAxisParamChoice = ParameterUtils.getParameter(EnumChoiceParameter.class, pp.getParameters(), p -> p.getSelectedEnum() instanceof DLEngine.Z_AXIS);
            if (zAxisParamChoice!=null) {
                zAxisParamChoice.setValue(zAxis);
                return true;
            }
        } else {
            zAxisParam.setActionValue(zAxis);
            return true;
        }
        return false;
    }

    static boolean setZAxis(DLEngine instance, Z_AXIS zAxis) {
        ConditionalParameter<DLEngine.Z_AXIS> zAxisParam = ParameterUtils.getParameter(ConditionalParameter.class, Arrays.asList(instance.getParameters()), p -> p.getActionValue() instanceof DLEngine.Z_AXIS);
        if (zAxisParam == null) {
            EnumChoiceParameter<DLEngine.Z_AXIS> zAxisParamChoice = ParameterUtils.getParameter(EnumChoiceParameter.class, Arrays.asList(instance.getParameters()), p -> p.getSelectedEnum() instanceof DLEngine.Z_AXIS);
            if (zAxisParamChoice!=null) {
                zAxisParamChoice.setValue(zAxis);
                return true;
            }
        } else {
            zAxisParam.setActionValue(zAxis);
            return true;
        }
        return false;
    }

    static IntSupplier getRankSupplier(PluginParameter<DLEngine> pp, int defaultRank) {
        return () -> {
            if (pp.getParameters() == null) return defaultRank;
            ConditionalParameter<DLEngine.Z_AXIS> zAxisParam = ParameterUtils.getParameter(ConditionalParameter.class, pp.getParameters(), p -> p.getActionValue() instanceof DLEngine.Z_AXIS);
            if (zAxisParam == null) {
                EnumChoiceParameter<DLEngine.Z_AXIS> zAxisParamChoice = ParameterUtils.getParameter(EnumChoiceParameter.class, pp.getParameters(), p -> p.getSelectedEnum() instanceof DLEngine.Z_AXIS);
                if (zAxisParamChoice != null) return zAxisParamChoice.getSelectedEnum().equals(DLEngine.Z_AXIS.Z) ? 3 : 2;
            } else return zAxisParam.getActionValue().equals(DLEngine.Z_AXIS.Z) ? 3 : 2;
            return defaultRank;
        };
    }

    static void setZAxisValidation(PluginParameter<DLEngine> pp, IntSupplier rankSupplier) {
        pp.addValidationFunctionToChildren(ppp -> {
            Predicate<Z_AXIS> isValid = zAxis  -> {
                if (rankSupplier.getAsInt()<0) return true;
                if (!DLEngine.Z_AXIS.Z.equals(zAxis)) return rankSupplier.getAsInt()<3;
                else return true;
            };
            if (ppp instanceof ConditionalParameter && ((ConditionalParameter)ppp).getActionValue() instanceof DLEngine.Z_AXIS) {
                ConditionalParameter<DLEngine.Z_AXIS> zAxisParam = (ConditionalParameter<DLEngine.Z_AXIS>) ppp;
                return isValid.test(zAxisParam.getActionValue());
            } else if (ppp instanceof EnumChoiceParameter && ((EnumChoiceParameter<?>) ppp).getSelectedEnum() instanceof DLEngine.Z_AXIS) {
                EnumChoiceParameter<DLEngine.Z_AXIS> zAxisParam = (EnumChoiceParameter<DLEngine.Z_AXIS>) ppp;
                return isValid.test(zAxisParam.getSelectedEnum());
            }
            return true;
        });
    }
}
