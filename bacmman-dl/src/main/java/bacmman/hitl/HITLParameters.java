package bacmman.hitl;

import bacmman.configuration.parameters.*;
import org.json.simple.JSONObject;

/**
 * Parameters of human-in-the-loop training, displayed in a dedicated section of the training configuration
 */
public class HITLParameters {
    final TextParameter fgSelection = new TextParameter("Foreground Selection", "HITL_foreground", false, false).setHint("Name of the selection containing the curated foreground objects (created if necessary). It is set as active selection of group 0: add objects with shift + Z, remove with alt + Z");
    final TextParameter bckSelection = new TextParameter("Background Selection", "HITL_background", false, false).setHint("Name of the selection containing the curated background objects (created if necessary). It is set as active selection of group 1: add objects with shift + E, remove with alt + E");
    final BoundedNumberParameter minFg = new BoundedNumberParameter("Min Foreground Objects", 0, 3, 1, null).setHint("Training starts when the foreground selection contains at least this number of objects");
    final BoundedNumberParameter minBck = new BoundedNumberParameter("Min Background Objects", 0, 1, 1, null).setHint("Training starts when the background selection contains at least this number of objects");
    final GroupParameter selections = new GroupParameter("Annotations", fgSelection, bckSelection, minFg, minBck).setHint("Annotations are defined by selections: only objects contained in these selections are used for training. Adding an object that is already in the selection (re-adding) signals that it has been modified. Deleted objects are removed from the selections.");

    final FloatParameter fullImageFactor = new FloatParameter("Full Image Max Size", 2).setLowerBound(1).setHint("Size expressed in tile units (tile = Input Shape of the Dataset section). If the image is smaller than this size along each axis, the whole image is used as a training sample. Otherwise, crops around annotations are used");
    final FloatParameter minCropFactor = new FloatParameter("Min Crop Size", 1).setLowerBound(1).setHint("Minimal size of crops, in tile units");
    final FloatParameter maxCropFactor = new FloatParameter("Max Crop Size", 2).setLowerBound(1).setHint("Maximal size of crops resulting from the merge of nearby crops, in tile units");
    final FloatParameter marginFactor = new FloatParameter("Crop Margin", 0.125).setLowerBound(0).setHint("Margin around annotations, in tile units");
    final FloatParameter mergeSlack = new FloatParameter("Merge Tolerance", 1.3).setLowerBound(1).setHint("Nearby crops are merged if the area of the merged crop is lower than this factor times the area covered by the separate crops");
    final FloatParameter maxOverlap = new FloatParameter("Max Overlap", 0.25).setLowerBound(0).setUpperBound(1).setHint("Maximal overlap fraction of a new crop with existing crops");
    final GroupParameter crops = new GroupParameter("Crops", fullImageFactor, minCropFactor, maxCropFactor, marginFactor, mergeSlack, maxOverlap);

    final BoundedNumberParameter stepsPerEpoch = new BoundedNumberParameter("Steps Per Epoch", 0, 0, 0, null).setHint("Number of training steps between two updates of the training set. <br/>0: step number of the main training parameters");
    final FloatParameter learningRate = new FloatParameter("Learning Rate", 0).setLowerBound(0).setHint("Constant learning rate (after warmup). <br/>0: learning rate of the main training parameters");
    final BoundedNumberParameter batchSize = new BoundedNumberParameter("Batch Size", 0, 0, 0, null).setHint("Batch size. <br/>0: batch size of the main dataset parameters");
    final BoundedNumberParameter warmupEpochs = new BoundedNumberParameter("Warmup Epochs", 0, 2, 0, null);
    final BoundedNumberParameter checkpointEpochs = new BoundedNumberParameter("Checkpoint Period", 0, 5, 1, null).setHint("Weights are saved every N epochs");
    final BoundedNumberParameter workers = new BoundedNumberParameter("Workers", 0, 0, 0, null).setHint("Number of processes for data generation. <br/>0: worker number of the main training parameters");
    final GroupParameter training = new GroupParameter("Training", stepsPerEpoch, learningRate, batchSize, warmupEpochs, checkpointEpochs, workers).setHint("Parameters set to zero take the value of the main training parameters");

    final BoundedNumberParameter debounce = new BoundedNumberParameter("Sync Delay", 1, 2, 0, null).setHint("Delay (s) after the last annotation modification before the training set is updated");
    final FloatParameter predictionMargin = new FloatParameter("Prediction Margin", 0.5).setLowerBound(0).setHint("Margin around points (create object command) for prediction, in tile units. The area is enlarged automatically if a created object touches its border");

    final GroupParameter group = new GroupParameter("Human-in-the-loop", selections, crops, training, debounce, predictionMargin)
            .setHint("Human-in-the-loop training: training is performed in the background, fed by annotations as they are curated, and the current model is used to create new objects (create object command / ctrl + C on points)");

    public GroupParameter getParameter() {return group;}
    public String getFgSelectionName() {return fgSelection.getValue();}
    public String getBckSelectionName() {return bckSelection.getValue();}
    public int getMinFg() {return minFg.getIntValue();}
    public int getMinBck() {return minBck.getIntValue();}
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
        res.put("min_foreground", minFg.getIntValue());
        res.put("min_background", minBck.getIntValue());
        return res;
    }
}
