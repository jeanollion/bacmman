package bacmman.hitl;

import bacmman.configuration.parameters.*;
import bacmman.configuration.experiment.Experiment;
import org.json.simple.JSONObject;

import java.util.List;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Parameters of human-in-the-loop training, displayed in a dedicated section of the training configuration
 */
public class HITLParameters {
    public static final String DEFAULT_FG_SELECTION = "HITL_foreground", DEFAULT_BCK_SELECTION = "HITL_background";
    /** experiment of the open dataset: the training configuration is not part of the dataset configuration, so selections are listed through this supplier (set by the user interface) */
    static Supplier<Experiment> experimentSupplier = () -> null;
    IntFunction<Integer> objectClassSupplier = i -> null; // 0: background, 1: foreground -> object class (null: unknown)

    final SelectionParameter fgSelection = selectionParameter("Foreground Selection", 1).setHint("Selection containing the curated <em>foreground</em> objects: only these objects are used as foreground for training. It becomes the active selection of group 0: add objects with shift + Z, remove them with alt + Z.<br>If no selection is chosen, the selection <em>" + DEFAULT_FG_SELECTION + "</em> is used (created if needed).<br>Only selections of the foreground object class (or empty) are listed");
    final SelectionParameter bckSelection = selectionParameter("Background Selection", 0).setHint("Selection containing the curated <em>background</em> objects: only these objects are used as background for training. It becomes the active selection of group 1: add objects with shift + E, remove them with alt + E.<br>If no selection is chosen, the selection <em>" + DEFAULT_BCK_SELECTION + "</em> is used (created if needed).<br>Only selections of the background object class (or empty) are listed");
    final BoundedNumberParameter minFg = new BoundedNumberParameter("Min Foreground Pixels", 0, 5000, 1, null).setHint("Training starts when the annotated foreground objects cover at least this number of pixels (voxels in 3D) in total. Lower values start training earlier, on fewer examples");
    final BoundedNumberParameter minBck = new BoundedNumberParameter("Min Background Pixels", 0, 5000, 1, null).setHint("Training starts when the annotated background objects cover at least this number of pixels (voxels in 3D) in total. Lower values start training earlier, on fewer examples");

    final FloatParameter fullImageFactor = new FloatParameter("Full Image Max Size", 2).setLowerBound(1).setHint("Size expressed in tile units (tile = Input Shape of the Dataset section). If the image is smaller than this size along each axis, the whole image is used as a training sample. Otherwise, crops around annotations are used");
    final FloatParameter minCropFactor = new FloatParameter("Min Crop Size", 1).setLowerBound(1).setHint("Minimal size of crops, in tile units");
    final FloatParameter maxCropFactor = new FloatParameter("Max Crop Size", 2).setLowerBound(1).setHint("Maximal size of crops resulting from the merge of nearby crops, in tile units");
    final FloatParameter marginFactor = new FloatParameter("Crop Margin", 0.125).setLowerBound(0).setHint("Margin around annotations, in tile units");
    final FloatParameter mergeSlack = new FloatParameter("Merge Tolerance", 1.3).setLowerBound(1).setHint("Nearby crops are merged if the area of the merged crop is lower than this factor times the area covered by the separate crops");
    final FloatParameter maxOverlap = new FloatParameter("Max Overlap", 0.25).setLowerBound(0).setUpperBound(1).setHint("Maximal overlap fraction of a new crop with existing crops");
    final GroupParameter crops = new GroupParameter("Crops", fullImageFactor, minCropFactor, maxCropFactor, marginFactor, mergeSlack, maxOverlap).setHint("Training samples are images of the parent objects, or crops around the annotations for large images");
    final GroupParameter selections = new GroupParameter("Annotations", fgSelection, bckSelection, minFg, minBck, crops).setHint("Annotations are defined by selections: only objects contained in these selections are used for training. Adding an object that is already in the selection (re-adding) signals that it has been modified. Deleted objects are removed from the selections.");

    final BoundedNumberParameter stepsPerEpoch = new BoundedNumberParameter("Steps Per Epoch", 0, 0, 0, null).setHint("Number of training steps between two updates of the training set. <br/>0: step number of the main training parameters");
    final FloatParameter learningRate = new FloatParameter("Learning Rate", 0).setLowerBound(0).setHint("Constant learning rate (after warmup). <br/>0: learning rate of the main training parameters");
    final BoundedNumberParameter batchSize = new BoundedNumberParameter("Batch Size", 0, 0, 0, null).setHint("Batch size. <br/>0: batch size of the main dataset parameters");
    final BoundedNumberParameter warmupEpochs = new BoundedNumberParameter("Warmup Epochs", 0, 2, 0, null);
    final BoundedNumberParameter checkpointEpochs = new BoundedNumberParameter("Checkpoint Period", 0, 5, 1, null).setHint("Weights are saved every N epochs");
    final BoundedNumberParameter workers = new BoundedNumberParameter("Workers", 0, 0, 0, null).setHint("Number of processes for data generation. <br/>0: worker number of the main training parameters");
    final GroupParameter training = new GroupParameter("Training", stepsPerEpoch, learningRate, batchSize, warmupEpochs, checkpointEpochs, workers).setHint("Parameters set to zero take the value of the main training parameters");

    final BoundedNumberParameter debounce = new BoundedNumberParameter("Sync Delay", 1, 2, 0, null).setHint("Delay (s) after the last annotation modification before the training set is updated");
    final FloatParameter predictionMargin = new FloatParameter("Prediction Margin", 0.5).setLowerBound(0).setHint("Margin around points (create object command) for prediction, in tile units. The area is enlarged automatically if a created object touches its border");

    public static final String NAME = "Human-in-the-loop";
    final BooleanParameter enabled = new BooleanParameter(NAME, false);
    final HITLConditional group = (HITLConditional)new HITLConditional(enabled).setActionParameters(true, selections, training, debounce, predictionMargin)
            .setHint("Human-in-the-loop training: training is performed in the background, fed by annotations as they are curated, and the current model is used to create new objects (create object command / ctrl + C on points).<br>When enabled, the dataset list may be empty: the training set is made of the annotations");

    /**
     * Human-in-the-loop section: enabled / disabled. Configurations saved before it could be disabled (group of parameters) are read as enabled
     */
    public static class HITLConditional extends ConditionalParameter<Boolean> implements TrainingConfigurationParameter.DatasetListOptional {
        public HITLConditional(BooleanParameter action) {
            super(action);
        }

        @Override
        public boolean datasetListOptional() { // training set made of the annotations
            return Boolean.TRUE.equals(getActionValue());
        }

        @Override
        public void initFromJSONEntry(Object json) {
            if (json instanceof org.json.simple.JSONArray) { // legacy: group of parameters, always enabled
                ((BooleanParameter)getActionableParameter()).setSelected(true);
                setActionValue(true);
                bacmman.utils.JSONUtils.fromJSONArrayMap(getCurrentParameters(), (org.json.simple.JSONArray)json);
            } else super.initFromJSONEntry(json);
        }

        @Override
        public HITLConditional duplicate() {
            HITLConditional res = new HITLConditional((BooleanParameter)getActionableParameter().duplicate());
            parameters.forEach((v, p) -> res.setActionParameters(v, p.stream().map(Parameter::duplicate).toArray(Parameter[]::new)));
            if (defaultParameters != null) res.setDefaultParameters(defaultParameters.stream().map(Parameter::duplicate).toArray(Parameter[]::new));
            res.setContentFrom(this);
            transferStateArguments(this, res);
            return res;
        }
    }

    public ConditionalParameter<Boolean> getParameter() {return group;}

    /**
     * Sets the selection names in a human-in-the-loop section of a configuration (e.g. the one displayed, after the default selections have been created at session start)
     * @param fg / bck selection names, null: unchanged
     * @return whether the section was modified
     */
    public static boolean setSelectionNames(HITLConditional section, String fg, String bck) {
        List<Parameter> params = section.getParameters(true);
        if (params == null) return false;
        for (Parameter p : params) {
            if (p instanceof GroupParameter && p.getName().equals("Annotations")) {
                boolean modified = false;
                for (Parameter c : ((GroupParameter)p).getChildren()) {
                    if (!(c instanceof SelectionParameter)) continue;
                    SelectionParameter sp = (SelectionParameter)c;
                    String name = sp.getName().startsWith("Foreground") ? fg : bck;
                    if (name != null && sp.getSelectedItem() == null) {
                        sp.setSelectedItem(name);
                        modified = true;
                    }
                }
                return modified;
            }
        }
        return false;
    }
    public boolean isEnabled() {return enabled.getSelected();}

    /**
     * Sets the selections (e.g. default selections created at session start)
     */
    public void setSelectionNames(String fg, String bck) {
        fgSelection.setSelectedItem(fg);
        bckSelection.setSelectedItem(bck);
    }

    public String getFgSelectionName() {
        String s = fgSelection.getSelectedItem();
        return s == null ? DEFAULT_FG_SELECTION : s;
    }
    public String getBckSelectionName() {
        String s = bckSelection.getSelectedItem();
        return s == null ? DEFAULT_BCK_SELECTION : s;
    }
    /** @return minimal number of annotated foreground pixels to start training */
    public int getMinFgPixels() {return minFg.getIntValue();}
    /** @return minimal number of annotated background pixels to start training */
    public int getMinBckPixels() {return minBck.getIntValue();}

    /**
     * @param supplier experiment of the open dataset (null if none), used to list selections
     */
    public static void setExperimentSupplier(Supplier<Experiment> supplier) {
        experimentSupplier = supplier == null ? () -> null : supplier;
    }

    /**
     * @param supplier 0: background, 1: foreground -> object class (null if unknown): only selections of this class (or empty) are listed
     */
    public HITLParameters setObjectClassSupplier(IntFunction<Integer> supplier) {
        this.objectClassSupplier = supplier == null ? i -> null : supplier;
        return this;
    }

    SelectionParameter selectionParameter(String name, int classIdx) {
        return new SelectionParameter(name, true, false)
                .setSelectionSupplier(() -> {
                    Experiment xp = experimentSupplier.get();
                    if (xp == null || xp.getSelectionSupplier() == null) return Stream.empty();
                    return xp.getSelectionSupplier().get();
                })
                .setSelectionFilter(s -> {
                    Integer oc;
                    try {
                        oc = objectClassSupplier.apply(classIdx);
                    } catch (RuntimeException e) {
                        oc = null;
                    }
                    return oc == null || s.isEmpty() || s.getObjectClassIdx() == oc;
                });
    }
    public double getDebounceSeconds() {return debounce.getDoubleValue();}
    public double getPredictionMarginFactor() {return predictionMargin.getDoubleValue();}

    public CropManager.Parameters getCropParameters(int tileX, int tileY) {
        return new CropManager.Parameters().setTile(tileX, tileY)
                .setFactors(fullImageFactor.getDoubleValue(), minCropFactor.getDoubleValue(), maxCropFactor.getDoubleValue(), marginFactor.getDoubleValue())
                .setMerge(mergeSlack.getDoubleValue(), maxOverlap.getDoubleValue());
    }

    public JSONObject getPythonConfiguration() {
        JSONObject res = new JSONObject();
        res.put("steps_per_epoch", stepsPerEpoch.getIntValue());
        res.put("learning_rate", learningRate.getDoubleValue());
        res.put("warmup_epochs", warmupEpochs.getIntValue());
        res.put("checkpoint_epochs", checkpointEpochs.getIntValue());
        res.put("workers", workers.getIntValue());
        res.put("batch_size", batchSize.getIntValue());
        res.put("min_foreground_pixels", minFg.getIntValue());
        res.put("min_background_pixels", minBck.getIntValue());
        return res;
    }
}
