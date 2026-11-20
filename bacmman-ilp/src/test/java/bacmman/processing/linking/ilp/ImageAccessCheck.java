package bacmman.processing.linking.ilp;

import bacmman.configuration.experiment.Experiment;
import bacmman.core.Core;
import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectUtils;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.image.Image;
import org.junit.Assume;
import org.junit.Test;

import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Checks whether images of a dataset can be read headless (raw and pre-filtered images of a parent object). Run with -Dilp.dataset=DIR -Dilp.objectClass=NAME
 */
public class ImageAccessCheck {
    @Test
    public void run() throws Exception {
        String datasetDir = System.getProperty("ilp.dataset");
        Assume.assumeTrue(datasetDir != null);
        Core.getCore();
        MasterDAO db = MasterDAOFactory.getDAO(Paths.get(datasetDir));
        db.setConfigurationReadOnly(true);
        try {
            Experiment xp = db.getExperiment();
            int oc = xp.getStructureIdx(System.getProperty("ilp.objectClass", "Spots"));
            int segParent = xp.experimentStructure.getSegmentationParentObjectClassIdx(oc);
            int parent = xp.experimentStructure.getParentObjectClassIdx(oc);
            String position = xp.getPositionsAsString()[Integer.getInteger("ilp.position", 0)];
            List<SegmentedObject> roots = db.getDao(position).getRoots();
            List<SegmentedObject> parents = SegmentedObjectUtils.getAllChildrenAsStream(roots.stream().limit(3), parent).collect(Collectors.toList());
            System.out.println("IMG position " + position + " parents (class " + parent + "): " + parents.size() + " segmentation parent class " + segParent);
            SegmentedObject p = parents.get(0);
            try {
                Image raw = p.getRawImage(oc);
                System.out.println("IMG raw image of " + p + ": " + raw + " " + raw.sizeX() + "x" + raw.sizeY() + "x" + raw.sizeZ());
            } catch (Throwable t) {
                System.out.println("IMG raw image error: " + t);
            }
            try {
                Image pf = p.getPreFilteredImage(oc);
                System.out.println("IMG pre-filtered image of " + p + ": " + pf);
            } catch (Throwable t) {
                System.out.println("IMG pre-filtered image error: " + t);
            }
        } finally {
            db.unlockConfiguration();
            db.clearCache(false, false, true);
        }
    }
}
