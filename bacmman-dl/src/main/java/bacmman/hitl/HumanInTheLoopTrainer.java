package bacmman.hitl;

import bacmman.plugins.DockerDLTrainer;
import bacmman.plugins.ManualSegmenter;
import bacmman.github.gist.DLModelMetadata;

/**
 * A {@link DockerDLTrainer} that supports human-in-the-loop training (see {@link HITLSession}).
 * Annotations: objects of the foreground / background selections (see {@link HITLParameters}); background selection contains objects of class {@link #getHITLObjectClasses()}[0], foreground selection objects of class [1].
 * Training samples: images of the parent object class, possibly cropped (see {@link CropManager}), with channels {@link #getHITLChannels()} and a label image (0 = not annotated, 1 = background, 2 = foreground, 3 = contours if {@link #autoContours()}).
 * The training script is launched with the option --hitl.
 */
public interface HumanInTheLoopTrainer extends DockerDLTrainer {
    HITLParameters getHITLParameters();
    int[] getHITLChannels();
    /**
     * @return object classes of background and foreground annotations
     */
    int[] getHITLObjectClasses();
    /**
     * @return object class of the images used as training samples (-1 = viewfield)
     */
    int getHITLParentObjectClass();
    boolean autoContours();
    boolean contourLowConnectivity();
    /**
     * @return automatic contours: thickness of the outline of foreground objects facing the background (the line between touching objects is one pixel thick)
     */
    default int contourWidth() {return 1;}
    /**
     * @return keyword of the label image in the training samples
     */
    default String getHITLClassesKeyword() {return "classes";}
    /**
     * @param current current manual segmenter (can be null)
     * @param margin margin (in pixels) around points for prediction, used when a new segmenter is created
     * @return manual segmenter used to create objects with the model trained in the loop: if {@code current} already uses it ({@link #isHITLManualSegmenter(ManualSegmenter)}), it is updated (e.g. input channels) and user-defined parameters are kept, otherwise a new one is created.
     * Parameters that depend on the model (e.g. input scaling) are then configured from the model metadata (see {@link bacmman.configuration.parameters.DLMetadataConfigurable#configureParentsAndSiblings})
     */
    ManualSegmenter getHITLManualSegmenter(ManualSegmenter current, int margin);
    /**
     * @param segmenter current manual segmenter
     * @return true if {@code segmenter} uses the model trained in the loop
     */
    boolean isHITLManualSegmenter(ManualSegmenter segmenter);
}
