package bacmman.data_structure.dao;

import bacmman.configuration.experiment.Experiment;
import bacmman.data_structure.*;
import bacmman.utils.HashMapGetCreate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class DuplicateObjectDAO<sourceID, ID> implements ObjectDAO<ID> {
    static final Logger logger = LoggerFactory.getLogger(DuplicateObjectDAO.class);
    final MasterDAO<ID, DuplicateObjectDAO<sourceID, ID>> masterDAO;
    final ObjectDAO<sourceID> source;
    volatile List<SegmentedObject> roots;
    final Map<Integer, SegmentedObject> rootMap = new HashMap<>();
    final Map<Integer, Map<sourceID, SegmentedObject>> sourceIdMapDupObject = new HashMapGetCreate.HashMapGetCreateRedirectedSync<>(new HashMapGetCreate.MapFactory<>()); // maps source ID to new object
    final Map<Integer, Map<ID, SegmentedObject>> newIdMapSourceObject = new HashMapGetCreate.HashMapGetCreateRedirectedSync<>(new HashMapGetCreate.MapFactory<>()); // maps new ID to source object
    final HashMapGetCreate.HashMapGetCreateRedirectedSync<Integer, SegmentedObjectFactory> factory = new HashMapGetCreate.HashMapGetCreateRedirectedSync<>(DuplicateObjectDAO::getFactory);
    final Set<Integer> excludeFromDuplicate;
    final Function<Integer, ID> idGenerator;
    boolean duplicateMeasurements, duplicateAttributes;
    int[] frameRange; // if not null: [min; max] frames within which the track links of duplicated objects are followed
    final Set<SegmentedObject> incompleteDuplicates = new HashSet<>(); // duplicated objects whose own track links have not been assigned (neighbors of duplicated objects, outside the frame range)
    public DuplicateObjectDAO(MasterDAO<ID, DuplicateObjectDAO<sourceID, ID>> masterDAO, ObjectDAO<sourceID> source, Function<Integer, ID> idGenerator, Collection<Integer> excludeOCs) {
        this.masterDAO =masterDAO;
        this.source=source;
        if (excludeOCs!=null) {
            excludeFromDuplicate = new HashSet<>(excludeOCs);
            if (excludeFromDuplicate.contains(-1)) throw new IllegalArgumentException("Cannot exclude root object class");
        } else excludeFromDuplicate = Collections.EMPTY_SET;
        this.idGenerator=idGenerator;
    }

    public DuplicateObjectDAO<sourceID, ID> setDuplicateMeasurements(boolean duplicateMeasurements) {
        this.duplicateMeasurements = duplicateMeasurements;
        return this;
    }

    /**
     * Within this frame range, the track links (previous / next / track head) of duplicated objects are followed: when an object is duplicated, the objects linked to it within the range are also duplicated (transitively), so that all links of duplicated objects within the range are valid.
     * Outside the range (or if no range is set), only the direct neighbors of requested objects are duplicated, without their own links.
     * @param minFrame first frame of the range (inclusive)
     * @param maxFrame last frame of the range (inclusive)
     */
    public DuplicateObjectDAO<sourceID, ID> setFrameRange(int minFrame, int maxFrame) {
        this.frameRange = new int[]{minFrame, maxFrame};
        return this;
    }

    public DuplicateObjectDAO<sourceID, ID> setDuplicateAttributes(boolean duplicateAttributes) {
        this.duplicateAttributes = duplicateAttributes;
        return this;
    }

    @Override
    public MasterDAO<ID, DuplicateObjectDAO<sourceID, ID>> getMasterDAO() {
        return masterDAO;
    }

    @Override
    public void applyOnAllOpenedObjects(Consumer<SegmentedObject> function) {
        applyRec(getRoots().stream(), function);
    }

    @Override
    public ID generateID(int objectClassIdx, int frame) {
        return idGenerator.apply(frame);
    }

    private void applyRec(Stream<SegmentedObject> col, Consumer<SegmentedObject> function) {
        col.forEach(o-> {
            function.accept(o);
            for (int s : this.getExperiment().experimentStructure.getAllDirectChildStructures(o.getStructureIdx())) applyRec(o.getChildren(s), function);
        });
    }

    @Override
    public Experiment getExperiment() {
        return masterDAO.getExperiment();
    }

    @Override
    public String getPositionName() {
        return source.getPositionName();
    }

    @Override
    public void clearCache() {
        roots = null;
        rootMap.clear();
        sourceIdMapDupObject.clear();
        newIdMapSourceObject.clear();
        incompleteDuplicates.clear();
    }

    @Override
    public boolean isReadOnly() {
        return false;
    }

    @Override
    public boolean isEmpty() {
        return getRoots().isEmpty();
    }

    @Override
    public void unlock() {

    }

    @Override
    public void compactDBs(boolean onlyOpened) {

    }

    @Override
    public synchronized SegmentedObject getById(int structureIdx, ID id, int frame, ID parentTrackHeadId) {
        SegmentedObject source = newIdMapSourceObject.get(structureIdx).get(id);
        if (source != null) {
            return sourceIdMapDupObject.get(structureIdx).get((sourceID)source.getId());
        } else { // id could be still source id
            if (true) throw new RuntimeException("ID was not duplicated");
            source = this.source.getById(structureIdx, (sourceID)id, frame, parentTrackHeadId==null?null:(sourceID)parentTrackHeadId);
            if (source != null) {
                return duplicate(source);
            } else throw new RuntimeException("ID was not duplicated");
        }
    }

    @Override
    public List<SegmentedObject> getChildren(SegmentedObject parent, int structureIdx) {
        if (excludeFromDuplicate.contains(structureIdx)) return null;
        SegmentedObject sourceParent = newIdMapSourceObject.get(parent.getStructureIdx()).get(parent.getId());
        if (sourceParent == null) {
            logger.error("Parent not duplicated {} (get children @ ocIdx = {}", parent, structureIdx);
            throw new RuntimeException("Parent not duplicated");
        }
        Stream<SegmentedObject> sourceChildren = sourceParent.getChildren(structureIdx);
        if (sourceChildren == null) return null;
        return getDuplicated(sourceChildren.collect(Collectors.toList())).collect(Collectors.toList());
    }

    @Override
    public void setAllChildren(Collection<SegmentedObject> parentTrack, int structureIdx) {

    }

    @Override
    public void deleteChildren(SegmentedObject parent, int structureIdx) {
        getMasterDAO().getAccess().setChildren(parent, new ArrayList<>(), structureIdx);
    }

    @Override
    public void deleteChildren(Collection<SegmentedObject> parents, int structureIdx) {
        for (SegmentedObject p : parents) deleteChildren(p, structureIdx);
    }

    @Override public void deleteObjectsByStructureIdx(int... structures) {
        for (int s : structures) deleteObjectByStructureIdx(s);
    }

    protected void deleteObjectByStructureIdx(int structureIdx) {
        if (structureIdx==-1) deleteAllObjects();
        int[] pathToRoot = getExperiment().experimentStructure.getPathToRoot(structureIdx);
        if (pathToRoot.length==1) for (SegmentedObject r : getRoots()) deleteChildren(r, structureIdx);
        else {
            for (SegmentedObject r : getRoots()) {
                r.getChildren(pathToRoot[pathToRoot.length-2]).forEach(p-> deleteChildren(p, structureIdx));
            }
        }
    }

    @Override
    public void deleteAllObjects() {
        this.roots = null;
        clearCache();
    }

    @Override
    public synchronized void erase() {
        deleteAllObjects();
    }

    @Override
    public void delete(SegmentedObject o, boolean deleteChildren, boolean deleteFromParent, boolean relabelSiblings) {
        SegmentedObjectAccessor accessor = getMasterDAO().getAccess();
        if (o.getStructureIdx()==-1) {
            roots.remove(o);
            rootMap.remove(o.getFrame());
        } else {
            if (o.getParent()!=null) accessor.getDirectChildren(o.getParent(), o.getStructureIdx()).remove(o);
            if (relabelSiblings && o.getParent()!=null) masterDAO.getAccess().relabelChildren(o.getParent(), o.getStructureIdx(), null);
        }
    }

    @Override
    public void delete(Collection<SegmentedObject> list, boolean deleteChildren, boolean deleteFromParent, boolean relabelSiblings) {
        for (SegmentedObject o : list) delete(o, deleteChildren, deleteFromParent, relabelSiblings);
    }

    @Override
    public void store(SegmentedObject object) {

    }

    @Override
    public void store(Collection<SegmentedObject> objects) {

    }

    @Override
    public List<SegmentedObject> getRoots() {
        if (this.roots == null) {
            synchronized (this) {
                if (this.roots == null) {
                    List<SegmentedObject> roots = source.getRoots();
                    this.roots = getDuplicated(roots).collect(Collectors.toList());
                }
            }
        }
        return this.roots;
    }
    /**
     * @return source object of the duplicated object {@param duplicate}, null if it is not a duplicate (e.g. created after duplication)
     */
    public SegmentedObject getSource(SegmentedObject duplicate) {
        return newIdMapSourceObject.get(duplicate.getStructureIdx()).get(duplicate.getId());
    }

    protected SegmentedObject makeDuplicate(SegmentedObject s) {
        Map<sourceID, SegmentedObject> sourceMapDup = sourceIdMapDupObject.get(s.getStructureIdx());
        SegmentedObject res = sourceMapDup.get(s.getId());
        if (res == null) {
            res = factory.get(s.getStructureIdx()).duplicate(s, this, s.getStructureIdx(), true, true, duplicateAttributes, duplicateMeasurements);
            sourceMapDup.put((sourceID) s.getId(), res);
            newIdMapSourceObject.get(s.getStructureIdx()).put((ID) res.getId(), s);
        }
        return res;
    }
    /**
     * Duplicates {@param source} objects. Objects are first copied, then their track links are assigned (IDs of copies differ from source IDs).
     * Objects linked (previous / next / track head) to duplicated objects are also copied: within the frame range (see {@link #setFrameRange}) this is done transitively and their links are assigned, outside the range only direct neighbors are copied, without their own links.
     */
    protected void duplicate(Stream<SegmentedObject> source) {
        List<SegmentedObject> requested = source.distinct().collect(Collectors.toList());
        if (requested.isEmpty()) return;
        Map<SegmentedObject, SegmentedObject> sourceMapDup = new LinkedHashMap<>(); // all copied objects
        Set<SegmentedObject> toLink = new HashSet<>(); // source objects whose copy gets all its track links in this call
        for (SegmentedObject s : requested) {
            sourceMapDup.put(s, makeDuplicate(s));
            toLink.add(s);
        }
        // copy linked objects
        ArrayDeque<SegmentedObject> queue = new ArrayDeque<>(requested);
        Set<SegmentedObject> expanded = new HashSet<>();
        while (!queue.isEmpty()) {
            SegmentedObject s = queue.poll();
            if (!expanded.add(s)) continue;
            for (SegmentedObject n : new SegmentedObject[]{s.getPrevious(), s.getNext(), s.isTrackHead() ? null : s.getTrackHead()}) {
                if (n == null || sourceMapDup.containsKey(n)) continue;
                boolean existed = sourceIdMapDupObject.get(n.getStructureIdx()).containsKey((sourceID)n.getId());
                SegmentedObject dn = makeDuplicate(n);
                sourceMapDup.put(n, dn);
                if (inFrameRange(n) && (!existed || incompleteDuplicates.contains(dn))) { // follow links within the frame range
                    toLink.add(n);
                    queue.add(n);
                } else if (!existed) incompleteDuplicates.add(dn);
            }
        }
        // ensure parents are duplicated
        duplicate(sourceMapDup.keySet().stream().filter(o -> !o.isRoot()).map(SegmentedObject::getParent));
        // ensure segmentation parents are also duplicated
        duplicate(sourceMapDup.keySet().stream().filter(o -> !o.isRoot()).map(SegmentedObject::getSegmentationParent));
        // set parent, prev, next, trackHead
        sourceMapDup.forEach((s, dup) -> {
            boolean link = toLink.contains(s);
            if (s.getParent()!=null) {
                SegmentedObject dupParent = sourceIdMapDupObject.get(s.getParent().getStructureIdx()).get((sourceID)s.getParentId());
                if (dupParent == null) {
                    logger.error("Parent not duplicated for {} (parent: {})", s, s.getParent());
                    throw new RuntimeException("Parent not duplicated");
                }
                dup.setParent(dupParent);
            }
            Map<sourceID, SegmentedObject> map = sourceIdMapDupObject.get(s.getStructureIdx());
            // objects copied without their own links (outside the frame range) only get links to copied objects whose links are assigned
            if (s.getPrevious() != null) {
                SegmentedObject dupPrevious = map.get((sourceID) s.getPreviousId());
                if (dupPrevious!=null && (link || toLink.contains(s.getPrevious()))) dup.setPrevious(dupPrevious);
            }
            if (s.getNext() != null) {
                SegmentedObject dupNext = map.get((sourceID) s.getNextId());
                if (dupNext!=null && (link || toLink.contains(s.getNext()))) dup.setNext(dupNext);
            }
            if (link) {
                SegmentedObject dupTH = map.get((sourceID)s.getTrackHeadId());
                if (dupTH == null) {
                    logger.error("TrackHead not duplicated for {} (th: {})", s, s.getTrackHead());
                    throw new RuntimeException("TrackHead not duplicated");
                }
                dup.setTrackHead(dupTH);
                incompleteDuplicates.remove(dup);
            }
        });
    }
    private boolean inFrameRange(SegmentedObject o) {
        return frameRange != null && o.getFrame() >= frameRange[0] && o.getFrame() <= frameRange[1];
    }
    protected SegmentedObject duplicate(SegmentedObject source) {
        SegmentedObject res = factory.get(source.getStructureIdx()).duplicate(source, this, source.getStructureIdx(), true, true, duplicateAttributes, duplicateMeasurements);
        sourceIdMapDupObject.get(source.getStructureIdx()).put((sourceID)source.getId(), res);
        newIdMapSourceObject.get(res.getStructureIdx()).put((ID)res.getId(), source);
        if (source.getStructureIdx()>=0 && source.getParent()!=null) {
            SegmentedObject parent = getDuplicated(source.getParent());
            res.setParent(parent);
        }
        if (source.getPrevious()!=null) {
            SegmentedObject previous = getDuplicated(source.getPrevious());
            res.setPrevious(previous);
        }
        if (source.getNext()!=null) {
            SegmentedObject next = getDuplicated(source.getNext());
            res.setNext(next);
        }
        res.setTrackHead(getDuplicated(source.getTrackHead()));
        return res;
    }

    public Stream<SegmentedObject> getDuplicated(Collection<SegmentedObject> source) {
        synchronized (this) {
            duplicate(source.stream());
        }
        return source.stream().map(o -> sourceIdMapDupObject.get(o.getStructureIdx()).get((sourceID)o.getId()));
    }

    protected SegmentedObject getDuplicated(SegmentedObject source) {
        SegmentedObject dup = sourceIdMapDupObject.get(source.getStructureIdx()).get((sourceID)source.getId());
        if (dup == null) {
            synchronized (this) {
                dup = sourceIdMapDupObject.get(source.getStructureIdx()).get((sourceID)source.getId());
                if (dup==null) {
                    dup = duplicate(source);
                }
            }
        }
        return dup;
    }

    @Override
    public void setRoots(List<SegmentedObject> roots) {
        throw new UnsupportedOperationException("Not supported");
    }

    @Override
    public SegmentedObject getRoot(int timePoint) {
        if (this.roots == null) getRoots();
        return rootMap.get(timePoint);
    }

    @Override
    public List<SegmentedObject> getTrack(SegmentedObject trackHead) {
        SegmentedObject sourceTh = newIdMapSourceObject.get(trackHead.getStructureIdx()).get(trackHead.getId());
        if (sourceTh==null) throw new RuntimeException("Object not duplicated");
        List<SegmentedObject> sourceTrack = source.getTrack(sourceTh);
        return sourceTrack.stream().map(this::getDuplicated).collect(Collectors.toList());
    }

    @Override
    public List<SegmentedObject> getTrackHeads(SegmentedObject parentTrackHead, int structureIdx) {
        SegmentedObject sourceTh = newIdMapSourceObject.get(parentTrackHead.getStructureIdx()).get(parentTrackHead.getId());
        if (sourceTh==null) throw new RuntimeException("Object not duplicated");
        List<SegmentedObject> sourceTrack = source.getTrackHeads(sourceTh, structureIdx);
        return sourceTrack.stream().map(this::getDuplicated).collect(Collectors.toList());
    }

    @Override
    public void upsertMeasurements(Collection<SegmentedObject> objects) {
        // measurements are stored in objects...
    }

    @Override
    public void upsertMeasurement(SegmentedObject o) {
        // measurements are stored in objects...
    }

    @Override
    public void retrieveMeasurements(int... structureIdx) {
        // measurements are stored in objects...
    }

    @Override
    public Measurements getMeasurements(SegmentedObject o) {
        return null;
    }

    @Override
    public List<Measurements> getMeasurements(int structureIdx, String... measurements) {
        List<Measurements> res = new ArrayList<Measurements>();
        if (structureIdx==-1) {
            for (SegmentedObject r : getRoots()) {
                if (r!=null && r.getMeasurements()!=null) {
                    res.add(r.getMeasurements());
                }
            }
        } else {
            for (SegmentedObject r : getRoots()) {
                if (r!=null) {
                    r.getChildren(structureIdx).forEach(c-> {
                        if (c.getMeasurements()!=null) res.add(c.getMeasurements());
                    });
                }
            }
        }
        return res;
    }

    @Override
    public void deleteAllMeasurements() {
        SegmentedObjectAccessor accessor = getMasterDAO().getAccess();
        int structureCount = getExperiment().getStructureCount();
        for (SegmentedObject root : getRoots()) {
            for (int sIdx = 0; sIdx<structureCount; ++sIdx) {
                root.getChildren(sIdx).forEach(o-> {
                    accessor.setMeasurements(o,null);
                });
            }
        }
    }

    @Override
    public ObjectDAO setSafeMode(boolean safeMode) {
        throw new UnsupportedOperationException("Not supported");
    }

    @Override
    public void rollback() {
        throw new UnsupportedOperationException("Not supported");
    }

    @Override
    public void commit() {

    }
    private static SegmentedObjectFactory getFactory(int objectClassIdx) {
        try {
            Constructor<SegmentedObjectFactory> constructor = SegmentedObjectFactory.class.getDeclaredConstructor(int.class);
            constructor.setAccessible(true);
            return constructor.newInstance(objectClassIdx);
        } catch (InstantiationException | IllegalAccessException | NoSuchMethodException | InvocationTargetException e) {
            throw new RuntimeException("Could not create track link editor", e);
        }
    }
}
