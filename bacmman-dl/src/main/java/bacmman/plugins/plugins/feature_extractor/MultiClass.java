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
    BoundedNumberParameter contourWidth = new BoundedNumberParameter("Contour Width", 0, 1, 1, null).setHint("Thickness (in pixels) of the contour drawn along the border of objects that faces the background. Larger values give a thicker contour class.<br>Between two touching objects, the separating line is always one pixel thick, so that thin contacts are not erased");
    BooleanParameter autoContours = new BooleanParameter("Contours from instances", false).setHint("If true, an additional class (contours) is generated automatically from the objects of the last selected class (foreground): the outline of each object facing the background (<em>Contour Width</em> pixels thick, inside the object) and a one-pixel line at the interface between touching objects. Its label is the number of selected classes + 1. <br>This requires that touching objects are annotated as distinct objects (instance-wise annotation)");
    ConditionalParameter<Boolean> autoContoursCond = new ConditionalParameter<>(autoContours).setActionParameters(true, contourWidth, contourLowConnectivity);

    public MultiClass() {}

    public MultiClass(int[] objectClasses) {
        classes.setSelectedIndices(objectClasses);
    }

    public MultiClass setAutoContours(boolean autoContours, boolean lowConnectivity) {
        return setAutoContours(autoContours, lowConnectivity, 1);
    }

    public MultiClass setAutoContours(boolean autoContours, boolean lowConnectivity, int width) {
        this.autoContours.setSelected(autoContours);
        this.contourLowConnectivity.setSelected(lowConnectivity);
        this.contourWidth.setValue(Math.max(1, width));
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
            instances.drawContours(res, ocs.length + 1, contourWidth.getIntValue(), contourLowConnectivity.getSelected());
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
