package bacmman.plugins.plugins.spot_models;

import bacmman.configuration.parameters.BooleanParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.SegmentedObject;
import bacmman.plugins.Hint;
import bacmman.plugins.ObjectQualityComputation;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotQuality;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * Quality of spots computed as in SpotSegmenter (gaussian and / or laplacian of the pre-filtered image at the center of the spot), after normalization of the intensity within the bacterium that contains the spot
 */
public class SpotQualityComputation implements ObjectQualityComputation, Hint {
    final SpotQuality quality = new SpotQuality().setCompute(SpotQuality.COMPUTE.ALWAYS);
    final BooleanParameter onlyMissing = new BooleanParameter("Only Spots Without Quality", false).setHint("If set, the quality is only computed for spots that have none (segmenters that do not compute a quality); otherwise the quality given by the segmenter is replaced");

    public SpotQualityComputation setOnlyMissing(boolean onlyMissing) {
        this.onlyMissing.setSelected(onlyMissing);
        return this;
    }

    @Override
    public int computeQuality(List<SegmentedObject> parentTrack, int objectClassIdx, Function<SegmentedObject, SegmentedObject> normalizationObject) {
        quality.setCompute(onlyMissing.getSelected() ? SpotQuality.COMPUTE.IF_MISSING : SpotQuality.COMPUTE.ALWAYS);
        return quality.computeQuality(parentTrack, objectClassIdx, normalizationObject == null ? s -> null : normalizationObject);
    }

    @Override
    public Parameter[] getParameters() {
        List<Parameter> res = new ArrayList<>();
        res.add(onlyMissing);
        res.addAll(Arrays.asList(quality.getQualityParameters()));
        return res.toArray(new Parameter[0]);
    }

    @Override
    public String getHintText() {
        return "Computes the quality of the spots instead of using the quality given by the segmenter, e.g. to use another quality formula than the segmenter, or a segmenter whose quality is not suited. The quality is computed as in <em>SpotSegmenter</em>: value at the center of the spot (or median over the spot) of the gaussian and / or laplacian transforms of the pre-filtered image, after normalization of the intensity within the bacterium that contains the spot (or within the parent object if there is none)";
    }
}
