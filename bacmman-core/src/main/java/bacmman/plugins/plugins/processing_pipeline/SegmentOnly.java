/* 
 * Copyright (C) 2018 Jean Ollion
 *
 * This File is part of BACMMAN
 *
 * BACMMAN is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * BACMMAN is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with BACMMAN.  If not, see <http://www.gnu.org/licenses/>.
 */
package bacmman.plugins.plugins.processing_pipeline;

import bacmman.configuration.parameters.TrackPreFilterSequence;
import bacmman.core.ProgressCallback;
import bacmman.core.ProgressContext;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.data_structure.*;
import bacmman.image.Image;
import bacmman.image.MutableBoundingBox;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map.Entry;

import bacmman.image.SimpleBoundingBox;
import bacmman.plugins.*;
import bacmman.plugins.plugins.DisableParallelExecution;
import bacmman.utils.HashMapGetCreate;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import bacmman.plugins.TrackConfigurable.TrackConfigurer;
import bacmman.utils.MultipleException;
import bacmman.utils.ThreadRunner;
import bacmman.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.tree.MutableTreeNode;
import javax.swing.tree.TreeNode;

import static bacmman.utils.ThreadRunner.safeMap;

/**
 *
 * @author Jean Ollion
 */
public class SegmentOnly extends SegmentationProcessingPipeline<SegmentOnly> implements ProcessingPipelineWithSegmenter, Hint {
    final static Logger logger = LoggerFactory.getLogger(SegmentOnly.class);
    protected PluginParameter<Segmenter> segmenter = new PluginParameter<>("Segmentation algorithm", Segmenter.class, false);
    Consumer<Segmenter> segmenterConfiguration;
    Parameter[] parameters = new Parameter[]{preFilters, trackPreFilters, segmenter, postFilters};
    
    public SegmentOnly() {}
    public boolean objectClassOperations() {return false;}
    public SegmentOnly(Segmenter segmenter) {
        // insert segmenter parameter into experiment tree (do it before call to setPlugin)
        MutableTreeNode p=null;
        if (segmenter.getParameters()!=null && segmenter.getParameters().length>0) {
            TreeNode parent = segmenter.getParameters()[0].getParent(); // parent is pluginParameter<Segmenter>
            if (parent!=null && parent.getParent() instanceof MutableTreeNode) {
                p = (MutableTreeNode)parent.getParent();
            }
        }
        this.segmenter.setPlugin(segmenter);
        if (p!=null) this.segmenter.setParent(p);
    }

    public SegmentOnly(PluginParameter<Segmenter> segmenter) {
        this.segmenter=segmenter;
    }
    @Override
    public String getHintText() {
        return "Performs only the segmentation (no tracking)";
    }

    /**
     * @param segmenterConfiguration applied to each segmenter instance created by this processing pipeline (including the instance used for track configuration, see {@link TrackConfigurable}), before it is used. Used by plugins that run this processing pipeline to configure the segmenter (e.g. {@link bacmman.plugins.GlobalHistogramConfigurable})
     */
    public SegmentOnly setSegmenterConfiguration(Consumer<Segmenter> segmenterConfiguration) {
        this.segmenterConfiguration = segmenterConfiguration;
        return this;
    }

    protected Segmenter instantiateSegmenter() {
        Segmenter seg = segmenter.instantiatePlugin();
        if (seg != null && segmenterConfiguration != null) segmenterConfiguration.accept(seg);
        return seg;
    }
    
    @Override public void segmentAndTrack(final int structureIdx, final List<SegmentedObject> parentTrack, SegmentedObjectFactory factory, TrackLinkEditor editor) {
        long t0 = System.currentTimeMillis();
        TrackPreFilterSequence trackPreFilters = getTrackPreFilters(true);
        Segmenter seg = instantiateSegmenter();
        boolean trackConfigurable = seg instanceof TrackConfigurable;
        // stages that can each report progress (e.g. a track pre-filter or a segmenter configuration that predicts)
        ProgressContext.Stages stages = ProgressContext.stages((trackPreFilters.isEmpty() ? 0 : 1) + (trackConfigurable ? 1 : 0) + 1);
        if (!trackPreFilters.isEmpty()) stages.run("Track pre-filters", () -> trackPreFilters.filter(structureIdx, parentTrack)); // set preFiltered images to structureObjects
        long t1 = System.currentTimeMillis();
        TrackConfigurer[] apply = new TrackConfigurer[1];
        if (trackConfigurable) stages.run("Configuring segmenter", () -> apply[0] = TrackConfigurable.getTrackConfigurer(structureIdx, parentTrack, seg));
        long t2 = System.currentTimeMillis();
        //logger.debug("segmenter with track configuration: {}", apply!=null);
        stages.run("Segmentation", () -> segmentAndTrack(structureIdx, parentTrack, apply[0], factory));
        long t3 = System.currentTimeMillis();
        logger.debug("SegmentOnly: {} (trackLength: {}) total time: {}ms (pf: {} trackconf: {} seg {})", parentTrack.get(0), parentTrack.size(), t3-t0, t1-t0, t2-t1, t3-t2);

    }
    public void segmentAndTrack(final int structureIdx, final List<SegmentedObject> parentTrack, TrackConfigurer applyToSegmenter, SegmentedObjectFactory factory) {
        SegmentedObjectAccessor accessor = getAccessor();
        MultipleException me = new MultipleException();
        if (!segmenter.isOnePluginSet()) {
            logger.info("No segmenter set for structure: {}", structureIdx);
            return;
        }
        if (parentTrack.isEmpty()) return;
        //logger.debug("post Filters: {}", postFilters.getActivatedChildCount());
        int parentStructureIdx = parentTrack.get(0).getStructureIdx();
        int segParentStructureIdx = parentTrack.get(0).getExperimentStructure().getSegmentationParentObjectClassIdx(structureIdx);
        boolean subSegmentation = segParentStructureIdx>parentStructureIdx;
        boolean singleFrame = parentTrack.get(0).getExperimentStructure().singleFrame(parentTrack.get(0).getPositionName(), structureIdx); // will segment only on first frame
        boolean relabel = !SegmenterNoRelabel.class.isAssignableFrom(segmenter.getSelectedPluginClass());
        //logger.debug("RELABEL: {} class assignable {} class: {}, instanceof {}", relabel, SegmenterNoRelabel.class.isAssignableFrom(segmenter.getPluginType()), segmenter.getPluginType(), segmenter.instantiatePlugin() instanceof SegmenterNoRelabel);
        boolean parallel = !DisableParallelExecution.class.isAssignableFrom(segmenter.getSelectedPluginClass());
        boolean multithread = MultiThreaded.class.isAssignableFrom(segmenter.getSelectedPluginClass()); //

        //logger.debug("PARALLEL EXECUTION: {}, seg type: {}, segName {}, instance of disable: {}", parallel, segmenter.getPluginType(), segmenter.getPluginName(), segmenter.instantiatePlugin() instanceof DisableParallelExecution);
        // segment in direct parents
        List<SegmentedObject> allParents = singleFrame ? SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream().limit(1), segParentStructureIdx).collect(Collectors.toList()) : SegmentedObjectUtils.getAllChildrenAsStream(parentTrack.stream(), segParentStructureIdx).collect(Collectors.toList());
        if (multithread && parallel) {
            if (allParents.size() < Runtime.getRuntime().availableProcessors()) parallel = false;
            else multithread = false;
        }
        //logger.debug("single frame: {} parent track size: {}", singleFrame, allParents.size());
        if (parallel) Collections.shuffle(allParents); // reduce thread blocking // TODO TEST NOW WITH STREAM
        final boolean ref2D= !allParents.isEmpty() && allParents.get(0).getRegion().is2D() && parentTrack.get(0).getExperimentStructure().sizeZ( parentTrack.get(0).getPositionName(), parentTrack.get(0).getExperimentStructure().getChannelIdx(structureIdx) )>1;
        long t0 = System.currentTimeMillis();
        List<RegionPopulation> pops;
        ProgressCallback.SubProgress progress = ProgressContext.subProgress(allParents.size()); // progress in segmented parents. Thread-safe
        try {
            boolean multithreadF = multithread;
            pops = safeMap(Utils.parallel(allParents.stream(), parallel), subParent -> ProgressContext.call(null, () -> { // segmentation of a single parent does not report progress: it is counted here. No context, as other threads of the parallel stream do not see it
                bacmman.processing.optimization.EvaluationMonitor.check(subParent); // parameter optimization: stops when cancelled
                RegionPopulation pop = segmentParent(structureIdx, subParent, parentStructureIdx, subSegmentation, ref2D, multithreadF, applyToSegmenter, accessor);
                bacmman.processing.optimization.EvaluationMonitor.frameDone(subParent, "segmentation");
                progress.increment();
                return pop;
            })).collect(Collectors.toList());
            if (applyToSegmenter != null) applyToSegmenter.close();
        } catch (ThreadRunner.TR_RuntimeException ex) {
            if (ex.getCause() instanceof RuntimeException) throw (RuntimeException)ex.getCause();
            else throw ex;
        }
        boolean hasPostFilters = !postFilters.get().isEmpty();
        long t3 = System.currentTimeMillis();
        if (subSegmentation) { // collect if necessary and set to parent
            HashMapGetCreate<SegmentedObject, List<Region>> parentObjectMap = new HashMapGetCreate<>(parentTrack.size(), new HashMapGetCreate.ListFactory());
            //HashMap<RegionPopulation, StructureObject> popParentMap = new HashMap<>(pops.size());
            //for (int i = 0; i<pops.length; ++i) popParentMap.put(pops[i], allParents.get(i));
            //Arrays.sort(pops, (p1, p2)->popParentMap.get(p1).compareTo(popParentMap.get(p2)));
            for (int i = 0; i<pops.size(); ++i) {
                //StructureObject subParent = popParentMap.get(pops[i]);
                SegmentedObject subParent = allParents.get(i);
                SegmentedObject parent = subParent.getParent(parentStructureIdx);
                if (pops.get(i)!=null) {
                    List<Region> objects =  parentObjectMap.getAndCreateIfNecessary(parent);
                    int label = objects.size();
                    for (Region o : pops.get(i).getRegions()) o.setLabel(label++);
                    objects.addAll(pops.get(i).getRegions());
                }
                else logger.debug("pop null for subParent: {}", allParents.get(i));
            }
            RegionPopulation pop=null;
            for (Entry<SegmentedObject, List<Region>> e : parentObjectMap.entrySet()) {
                pop = new RegionPopulation(e.getValue(), e.getKey().getRawImage(structureIdx));
                if (hasPostFilters) {
                    pop.translate(new SimpleBoundingBox(e.getKey().getBounds()).reverseOffset(), false); // go to relative landmark to parent
                    pop = postFilters.filter(pop, structureIdx, e.getKey());
                }
                factory.setChildObjects(e.getKey(), pop);
            }
            if (singleFrame) {
                if (parentObjectMap.size()>1) logger.error("Segmentation of structure: {} from track: {}, single frame but several populations", structureIdx, parentTrack.get(0));
                else {
                    for (SegmentedObject parent : parentTrack.subList(1, parentTrack.size())) factory.setChildObjects(parent, pop!=null ? pop.duplicate() : null);
                }
            } else { // also set no children to remove children already present and avoid access to dao
                Collection<SegmentedObject> parentsWithNoChildren = new HashSet<>(parentTrack);
                parentsWithNoChildren.removeAll(parentObjectMap.keySet());
                for (SegmentedObject p : parentsWithNoChildren)  factory.setChildObjects(p, null);
            }
        } else {
           for (int i = 0; i<pops.size(); ++i) {
               pops.set(i, postFilters.filter(pops.get(i), structureIdx, allParents.get(i)));
               factory.setChildObjects(allParents.get(i), pops.get(i), relabel);
           }
           if (singleFrame) {
               if (pops.size()>1) logger.error("Segmentation of structure: {} from track: {}, single frame but several populations", structureIdx, parentTrack.get(0));
               else for (SegmentedObject parent : parentTrack.subList(1, parentTrack.size())) factory.setChildObjects(parent, pops.get(0)!=null ? pops.get(0).duplicate(): null);
           }
        }
        long t4 = System.currentTimeMillis();
        if (!me.isEmpty()) throw me;
    }
    
    protected RegionPopulation segmentParent(int structureIdx, SegmentedObject subParent, int parentStructureIdx, boolean subSegmentation, boolean ref2D, boolean multithread, TrackConfigurer applyToSegmenter, SegmentedObjectAccessor accessor) {
        SegmentedObject globalParent = subParent.getParent(parentStructureIdx);
        Segmenter seg = instantiateSegmenter();
        if (multithread) ((MultiThreaded)seg).setMultiThread(true);
        if (applyToSegmenter != null) applyToSegmenter.apply(globalParent, seg);
        if (stores != null && seg instanceof TestableProcessingPlugin) ((TestableProcessingPlugin)seg).setTestDataStore(stores);
        Image input = globalParent.getPreFilteredImage(structureIdx);
        if (subSegmentation) {
            input = input.cropWithOffset(ref2D ? new MutableBoundingBox(subParent.getBounds()).copyZ(input) : subParent.getBounds());
            accessor.setPreFilteredImage(subParent, structureIdx, input);
        }
        RegionPopulation pop = seg.runSegmenter(input, structureIdx, subParent);
        if (subSegmentation && pop != null) pop.translate(subParent.getBounds(), true);
        return pop;
    }

    @Override public void trackOnly(int structureIdx, List<SegmentedObject> parentTrack, SegmentedObjectFactory factory, TrackLinkEditor editor) {return;}

    @Override
    public Parameter[] getParameters() {
        return parameters;
    }
    @Override
    public Segmenter getSegmenter() {return instantiateSegmenter();}

    public ObjectSplitter getObjectSplitter() {
        Segmenter seg = getSegmenter();
        if (seg instanceof ObjectSplitter) return (ObjectSplitter)seg;
        else return null;
    }

    public ManualSegmenter getManualSegmenter() {
        Segmenter seg = getSegmenter();
        if (seg instanceof ManualSegmenter) return (ManualSegmenter)seg;
        else return null;
    }

    private static SegmentedObjectAccessor getAccessor() {
        try {
            Constructor<SegmentedObjectAccessor> constructor = SegmentedObjectAccessor.class.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (InstantiationException | IllegalAccessException | NoSuchMethodException | InvocationTargetException e) {
            throw new RuntimeException("Could not create track link editor", e);
        }
    }
}
