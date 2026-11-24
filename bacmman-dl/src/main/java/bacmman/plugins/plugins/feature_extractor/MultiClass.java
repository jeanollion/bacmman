package bacmman.plugins.plugins.feature_extractor;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.RegionPopulation;
import bacmman.data_structure.SegmentedObject;
import bacmman.image.Image;
import bacmman.image.ImageByte;
import bacmman.image.ImageMask;
import bacmman.plugins.FeatureExtractor;
import net.imglib2.interpolation.InterpolatorFactory;
import net.imglib2.interpolation.randomaccess.NearestNeighborInterpolatorFactory;

import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

public class MultiClass implements FeatureExtractor, FeatureExtractor.FeatureExtractorConfigurableZDim<MultiClass> {
    ExtractZAxisParameter extractZ = new ExtractZAxisParameter();
    ObjectClassParameter classes = new ObjectClassParameter("Classes", -1, false, true).setEmphasized(true).setHint("Select class to be extracted. A label will be assigned to each class in the defined order");
    BooleanParameter contourLowConnectivity = new BooleanParameter("Contour Connectivity", "4 (6 in 3D)", "8 (26 in 3D)", false).setHint("Connectivity used to determine whether two objects touch");
    BooleanParameter autoContours = new BooleanParameter("Contours from instances", false).setHint("If true, an additional class (contours) is generated automatically: a one-pixel line is drawn at the interface between touching objects of the last selected class (foreground). Its label is the number of selected classes + 1. <br>This requires that touching objects are annotated as distinct objects (instance-wise annotation)");
    ConditionalParameter<Boolean> autoContoursCond = new ConditionalParameter<>(autoContours).setActionParameters(true, contourLowConnectivity);

    public MultiClass() {}

    public MultiClass(int[] objectClasses) {
        classes.setSelectedIndices(objectClasses);
    }

    public MultiClass setAutoContours(boolean autoContours, boolean lowConnectivity) {
        this.autoContours.setSelected(autoContours);
        this.contourLowConnectivity.setSelected(lowConnectivity);
        return this;
    }

    public MultiClass setExtractZ(ExtractZAxisParameter.ExtractZAxisConfig zAxis) {
        this.extractZ.fromConfig(zAxis);
        return this;
    }

    @Override
    public MultiClass setExtractZDim(ExtractZAxisParameter.ExtractZAxisConfig zAxis) {
        this.extractZ.fromConfig(zAxis);
        return this;
    }

    @Override
    public Image extractFeature(SegmentedObject parent, int objectClassIdx, Predicate<SegmentedObject> includeObject, Map<Integer, Map<SegmentedObject, RegionPopulation>> resampledPopulations, int downsamplingFactor, int[] resampleDimensions) {
        int[] ocs = classes.getSelectedIndices();
        List<ImageMask> images = IntStream.of(ocs).mapToObj(oc -> resampledPopulations.get(oc).get(parent).getLabelMap()).collect(Collectors.toList());
        ImageByte res = new ImageByte("", images.get(0));
        for (int i = 0; i<images.size(); ++i) {
            ImageMask mask = images.get(i);
            int label = i + 1;
            ImageMask.loop(mask, (x, y, z)->res.setPixel(x, y, z, label));
        }
        if (autoContours.getSelected()) {
            RegionPopulation instances = resampledPopulations.get(ocs[ocs.length-1]).get(parent);
            instances.drawInterfaceContours(res, ocs.length + 1, contourLowConnectivity.getSelected());
        }
        if (extractZ.getExtractZDim().equals(ExtractZAxisParameter.ExtractZAxis.CHANNEL)) return res; // handled later
        else return extractZ.getConfig().handleZ(res);
    }

    @Override
    public InterpolatorFactory interpolation() {
        return new NearestNeighborInterpolatorFactory();
    }

    @Override
    public String defaultName() {
        return "classes";
    }

    @Override
    public ExtractZAxisParameter.ExtractZAxis getExtractZDim() {
        return extractZ.getExtractZDim();
    }

    @Override
    public Parameter[] getParameters() {
        return new Parameter[]{classes, autoContoursCond, extractZ};
    }
}
