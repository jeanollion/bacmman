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
package bacmman.data_structure;

import bacmman.data_structure.dao.ObjectDAO;
import bacmman.data_structure.dao.MasterDAO;

import java.awt.Color;
import java.util.*;
import java.util.Map.Entry;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.json.simple.JSONObject;
import bacmman.utils.JSONSerializable;
import bacmman.utils.JSONUtils;
import bacmman.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 *
 * @author Jean Ollion
 */
public class Selection implements Comparable<Selection>, JSONSerializable {
    public final static Logger logger = LoggerFactory.getLogger(Selection.class);
    public static Map<String, Color> colorsImageDisplay = new HashMap<String, Color>() {{
        put("Magenta", new Color(255, 0, 255, 255));
        put("Blue", new Color(0, 0, 255, 255));
        put("Cyan", new Color(0, 255, 255, 255));
        put("Green", new Color(0, 255, 0, 255));
        put("Grey", new Color(192, 192, 192, 120));
        put("Yellow", new Color(204, 204, 0, 255));
        put("Orange", new Color(255, 140, 0, 255));
    }};
    public static Map<String, Color> colors = new HashMap<String, Color>() {{
        put("Magenta", new Color(255, 0, 255));
        put("Blue", new Color(0, 0, 205));
        put("Cyan", new Color(0, 139, 139));
        put("Green", new Color(0, 100, 0));
        put("Grey", new Color(192, 192, 192));
        put("Yellow", new Color(204, 204, 0));
        put("Orange", new Color(255, 140, 0));
    }};


    String name;
    int objectClassIdx;
    Map<String, List<String>> elements; // position maps bar-code stored as list for simplicity
    public final static String indexSeparator ="-";
    Map<String, List<SegmentedObject>> retrievedElements= new HashMap<>();
    MasterDAO mDAO;
    String color="Green";
    boolean tracked = false; // see SelectionTracker
    static final java.util.concurrent.atomic.AtomicLong STAMP = new java.util.concurrent.atomic.AtomicLong();
    volatile long stamp = STAMP.incrementAndGet(); // order of last modification (or loading) among instances, see SelectionTracker
    void touch() {stamp = STAMP.incrementAndGet();}
    // volatile state
    boolean displayingTracks=false;
    boolean displayingObjects=false;
    boolean highlightingTracks=false;
    boolean navigate = false;
    int addObjects = -1;

    public Selection duplicate(String name) {
        Selection dup = new Selection(name, objectClassIdx, mDAO);
        elements.forEach(dup::addElementStrings);
        return dup;
    }

    public void setState(Selection other) {
        if (other == null) return;
        displayingObjects = other.displayingObjects;
        displayingTracks = other.displayingTracks;
        highlightingTracks = other.highlightingTracks;
        navigate = other.navigate;
        addObjects = other.addObjects;
    }
    
    public Selection(String name, MasterDAO mDAO) {
        this(name, -2, mDAO);
    }
    public Selection(String name, int structureIdx, MasterDAO mDAO) {
        this.name=name;
        this.objectClassIdx=structureIdx;
        elements = new HashMap<>();
        this.mDAO=mDAO;
    }
    public void freeMemoryForPositions(String... positions) {
        if (positions.length==0) retrievedElements.clear();
        else for (String p : positions) retrievedElements.remove(p);
    }
    public Set<String> getAllPositions() {
        return elements.keySet();
    }
    public String getNextPosition(String position, boolean next) {
        List<String> p = new ArrayList<>(elements.keySet());
        Collections.sort(p);
        int idx = p.indexOf(position) + (next?1:-1);
        if (idx==-1 || idx==p.size()) return null;
        else return p.get(idx);
    }
    public String getColor() {
        return color;
    }
    public Color getColor(boolean imageDisplay) {
        if (imageDisplay) return colorsImageDisplay.get(color);
        else return colors.get(color);
    }
    
    public boolean isDisplayingTracks() {
        return displayingTracks;
    }
    
    public void setIsDisplayingTracks(boolean displayingTracks) {
        this.displayingTracks=displayingTracks;
    }
    
    public boolean isDisplayingObjects() {
        return displayingObjects;
    }
    
    public void setIsDisplayingObjects(boolean displayingObjects) {
        this.displayingObjects=displayingObjects;
    }

    public boolean isHighlightingTracks() {
        return highlightingTracks;
    }

    public void setHighlightingTracks(boolean highlightingTracks) {
        this.highlightingTracks = highlightingTracks;
    }

    public boolean isNavigate() {
        return navigate;
    }

    public boolean isActive(int selNumber) {
        return addObjects==selNumber;
    }

    public void setNavigate(boolean navigate) {
        this.navigate = navigate;
    }

    public void setActive(int addObjects) {
        this.addObjects = addObjects;
    }
    
    public void setColor(String color) {
        this.color=color;
    }
    
    public MasterDAO getMasterDAO() {return mDAO;}
    
    /**
     * @return whether this selection is tracked: deleted objects are removed from it, index paths are updated when objects are relabeled, and modifications are notified to listeners (see {@link SelectionTracker})
     */
    public boolean isTracked() {
        return tracked;
    }

    public Selection setTracked(boolean tracked) {
        this.tracked = tracked;
        SelectionTracker.register(this);
        return this;
    }

    public void setMasterDAO(MasterDAO mDAO) {
        this.mDAO=mDAO;
    }
    
    public Selection setObjectClassIdx(int objectClassIdx) {
        this.objectClassIdx = objectClassIdx;
        if (retrievedElements!=null) retrievedElements.clear();
        return this;
    }

    public int getObjectClassIdx() {
        return objectClassIdx;
    }
    public boolean contains(SegmentedObject o) {
        if (elements.containsKey(o.getPositionName())) return elements.get(o.getPositionName()).contains(indicesString(o));
        else return false;
    }
    public Set<String> getElementStrings(String position) {
        if (elements.containsKey(position)) return new HashSet<>(this.elements.get(position));
        else return Collections.EMPTY_SET;
    }
    public boolean hasElementsAt(String position) {
        return elements.containsKey(position) && !elements.get(position).isEmpty();
    }
    public void removeAll(String position, Collection<String> toRemove) {
        if (elements.containsKey(position)) {
            elements.get(position).removeAll(toRemove);
            if (elements.get(position).isEmpty()) elements.remove(position);
        }
    }
    public Set<String> getElementStrings(Collection<String> positions) {
        Set<String> res = new HashSet<>();
        for (String f : positions) if (elements.containsKey(f)) res.addAll(elements.get(f));
        return res;
    }
    public Set<String> getAllElementStrings() {
        return Utils.flattenMapSet(elements);
    }
    
    public Set<SegmentedObject> getAllElements() {
        Set<SegmentedObject> res = new HashSet<>();
        for (String f : elements.keySet()) res.addAll(getElements(f));
        return res;
    }

    public Stream<SegmentedObject> getAllElementsAsStream() {
        return getElementsAsStream(elements.keySet().stream());
    }
    
    public List<SegmentedObject> getElements(String position) {
        List<SegmentedObject> res = retrievedElements.get(position);
        if (res==null && elements.containsKey(position)) {
            synchronized(retrievedElements) {
                res = retrievedElements.get(position);
                if (res==null) {
                    Collection<String> indices = get(position, false);
                    if (indices != null) {
                        res = getObjects(position, indices);
                        retrievedElements.put(position, res);
                    } else res = Collections.emptyList();
                }
                else return res;
            }
        }
        return res;
    }

    public List<List<SegmentedObject>> getSortedElements(String position, boolean byTrack) {
        List<SegmentedObject> elems = getElements(position);
        Comparator<SegmentedObject> comp = Comparator.comparing(SegmentedObject::toStringShort);
        if (byTrack) {
            Map<SegmentedObject, List<SegmentedObject>> sortedMap = new TreeMap<>(comp); // alphabetical ordering
            sortedMap.putAll(SegmentedObjectUtils.splitByContiguousTrackSegment(elems));
            return new ArrayList<>(sortedMap.values());
        } else {
            elems = elems.stream().sorted(comp).collect(Collectors.toList());
            return Collections.singletonList(elems);
        }
    }
    
    public Set<SegmentedObject> getElements(Collection<String> positions) {
        Set<SegmentedObject> res = new HashSet<>();
        positions = new ArrayList<>(positions);
        positions.retainAll(elements.keySet());
        for (String f : positions) res.addAll(getElements(f));
        return res;
    }

    public Stream<SegmentedObject> getElementsAsStream(Stream<String> positions) {
        return positions.flatMap(p -> getElements(p).stream());
    }
        
    protected Collection<String> get(String fieldName, boolean createIfNull) {
        Object indiciesList = elements.get(fieldName);
        if (indiciesList==null) {
            if (createIfNull) {
                synchronized(elements) {
                    indiciesList = elements.get(fieldName);
                    if (indiciesList==null) {
                        indiciesList = new ArrayList<String>();
                        elements.put(fieldName, (List)indiciesList);
                    }
                }
            } else return null;
        }
        else if (indiciesList instanceof Set) { // retro-compatibility
            indiciesList = new ArrayList<String>((Set)indiciesList);
            elements.put(fieldName, (List)indiciesList);
        } else if (indiciesList instanceof String) { // case of one single object stored by R
            ArrayList<String> l = new ArrayList<String>();
            l.add((String)indiciesList);
            elements.put(fieldName, l);
            return l;
        }
        return (Collection<String>)indiciesList;
    }

    private static Map<SegmentedObject, List<int[]>> nextChildren(Map<SegmentedObject, List<int[]>> iByParent, int[] pathToRoot, int idx) {
        Map<SegmentedObject, List<int[]>> res = new HashMap<>(iByParent.size());
        for (Entry<SegmentedObject, List<int[]>> e : iByParent.entrySet()) {
            Stream<SegmentedObject> candidates = e.getKey().getChildren(pathToRoot[idx-1]);
            Map<Integer, List<int[]>> iByFrame = e.getValue().stream().collect(Collectors.groupingBy(i -> i[idx]));
            for (Entry<Integer, List<int[]>> e2 : iByFrame.entrySet()) {
                SegmentedObject parent = getChild(candidates, e2.getKey());
                res.put(parent, e2.getValue());
            }
        }
        return res;
    }

    protected List<SegmentedObject> getObjects(String position, Collection<String> indiciesList) {
        if (position==null) throw new IllegalArgumentException("Position cannot be null");
        if (indiciesList==null)  return Collections.EMPTY_LIST;
        ObjectDAO<?> dao = mDAO.getDao(position);
        int[] pathToRoot = mDAO.getExperiment().experimentStructure.getPathToRoot(objectClassIdx);
        List<SegmentedObject> res = new ArrayList<>(indiciesList.size());
        List<SegmentedObject> roots = dao.getRoots();
        long t0 = System.currentTimeMillis();
        List<int[]> notFound = logger.isWarnEnabled() ? new ArrayList<>() : null;
        for (String s : indiciesList) {
            int[] indicies = parseIndices(s);
            if (indicies.length-1!=pathToRoot.length) {
                logger.warn("Selection: Object: {} has wrong number of indicies (expected: {})", indicies, pathToRoot.length);
                continue;
            }
            SegmentedObject elem = getObject(indicies, pathToRoot, roots);
            if (elem!=null) res.add(elem);
            else if (notFound!=null) notFound.add(indicies);
        }
        long t2 = System.currentTimeMillis();
        logger.debug("Selection: {}, position: {}, #{} elements retrieved in: {}", this.name, position, res.size(), t2-t0);
        if (notFound!=null && !notFound.isEmpty()) logger.debug("Selection: {} objects not found: {}", getName(), Utils.toStringList(notFound, array -> Utils.toStringArray(array)));
        return res;
    }

    protected SegmentedObject getObject(String position, String indices) {
        if (position==null) throw new IllegalArgumentException("Position cannot be null");
        ObjectDAO<?> dao = mDAO.getDao(position);
        int[] pathToRoot = mDAO.getExperiment().experimentStructure.getPathToRoot(objectClassIdx);
        List<SegmentedObject> roots = dao.getRoots();
        int[] indicies = parseIndices(indices);
        if (indicies.length-1!=pathToRoot.length) return null;
        return getObject(indicies, pathToRoot, roots);
    }

    public static SegmentedObject getObject(int[] indices, int[] pathToRoot, List<SegmentedObject> roots) {
        if (roots==null || roots.size()<=indices[0]) return null;
        SegmentedObject elem = roots.get(indices[0]);
        if (elem.getFrame()!=indices[0]) elem = Utils.getFirst(roots, o->o.getFrame()==indices[0]);
        if (elem==null) return null;
        for (int i= 1; i<indices.length; ++i) {
            /*if (elem.getChildren(pathToRoot[i-1]).size()<=indices[i]) {
                logger.warn("Selection: Object: {} was not found @ idx {}, last parent: {}", indices, i, elem);
                return null;
            }
            elem = elem.getChildren(pathToRoot[i-1]).get(indices[i]);*/
            elem = getChild(elem.getChildren(pathToRoot[i-1]), indices[i]); // in case relabel was not performed -> safer method but slower
            if (elem == null) {
                //logger.warn("Selection: Object: {} was not found @ idx {}", indices, i);
                return null;
            }
        }
        return elem;
    }

    private static SegmentedObject getChild(Stream<SegmentedObject> list, int idx) {
        return list.filter(o->o.getIdx()==idx).findAny().orElse(null);
    }
    
    public static int[] parseIndices(String indicies) {
        String[] split = indicies.split(indexSeparator);
        int[] res = new int[split.length];
        for (int i = 0; i<res.length; ++i) res[i] = Integer.parseInt(split[i]);
        return res;
    }
    
    public static String indicesString(SegmentedObject o) {
        return indicesToString(SegmentedObjectUtils.getIndexTree(o));
    }
    
    public static String indicesToString(int[] indicies) {
        return Utils.toStringArray(indicies, "", "", indexSeparator).toString();
    }
    
    public void addElement(SegmentedObject elementToAdd) {
        if (this.objectClassIdx==-2) objectClassIdx=elementToAdd.getStructureIdx();
        else if (objectClassIdx!=elementToAdd.getStructureIdx()) return;
        if (!retrievedElements.containsKey(elementToAdd.getPositionName())) retrievedElements.put(elementToAdd.getPositionName(), new ArrayList<>());
        List<SegmentedObject> list = getElements(elementToAdd.getPositionName());
        touch();
        if (!list.contains(elementToAdd)) {
            list.add(elementToAdd);
            Collection<String> els = get(elementToAdd.getPositionName(), true);
            els.add(indicesString(elementToAdd));
            if (tracked) SelectionTracker.fire(this, SelectionTracker.CHANGE.ADDED, elementToAdd.getPositionName(), Collections.singletonList(elementToAdd));
        } else if (tracked) SelectionTracker.fire(this, SelectionTracker.CHANGE.READDED, elementToAdd.getPositionName(), Collections.singletonList(elementToAdd));
    }

    public void addElementString(String positionName, String el) {
        Collection<String> els = get(positionName, true);
        if (!els.contains(el)) els.add(el);
        if (this.retrievedElements.containsKey(positionName)) retrievedElements.get(positionName).add(getObject(positionName, el));
    }

    public synchronized Selection addElements(Collection<SegmentedObject> elementsToAdd) {
        if (elementsToAdd==null || elementsToAdd.isEmpty()) return this;
        Map<Integer, List<SegmentedObject>> objectBySIdx = SegmentedObjectUtils.splitByStructureIdx(elementsToAdd, true);
        if (this.getObjectClassIdx()==-2) {
            if (objectBySIdx.size()>1) throw new IllegalArgumentException("Cannot add objects from several structures");
            this.objectClassIdx=objectBySIdx.keySet().iterator().next();
        } else if (objectBySIdx.size()>1) {
            elementsToAdd = objectBySIdx.get(this.objectClassIdx);
            if (elementsToAdd==null) return this;
        } 
        Map<String, List<SegmentedObject>> elByPos = SegmentedObjectUtils.splitByPosition(elementsToAdd);
        touch();
        if (tracked) { // avoid duplicates and notify
            for (String pos : elByPos.keySet()) {
                Set<String> existing = new HashSet<>(get(pos, true));
                List<SegmentedObject> added = new ArrayList<>(), readded = new ArrayList<>();
                for (SegmentedObject o : new LinkedHashSet<>(elByPos.get(pos))) {
                    if (existing.contains(indicesString(o))) readded.add(o);
                    else added.add(o);
                }
                if (!added.isEmpty()) {
                    if (retrievedElements.containsKey(pos)) retrievedElements.get(pos).addAll(added);
                    Collection<String> els = get(pos, true);
                    for (SegmentedObject o : added) els.add(indicesString(o));
                }
                SelectionTracker.fire(this, SelectionTracker.CHANGE.ADDED, pos, added);
                SelectionTracker.fire(this, SelectionTracker.CHANGE.READDED, pos, readded);
            }
            return this;
        }
        for (String pos : elByPos.keySet()) {
            if (!this.retrievedElements.containsKey(pos)) retrievedElements.put(pos, new ArrayList<>());
            retrievedElements.get(pos).addAll(elByPos.get(pos));
            if (elements.containsKey(pos)) {
                Collection<String> els = elements.get(pos);
                for (SegmentedObject o : elByPos.get(pos)) els.add(indicesString(o));
            } else elements.put(pos, Utils.transform(elByPos.get(pos), Selection::indicesString));
        }
        return this;
    }
    
    public synchronized Selection addElementStrings(String position, Collection<String> elementsToAdd) {
        if (elementsToAdd==null || elementsToAdd.isEmpty()) return this;
        touch();
        List<String> els = this.elements.get(position);
        if (els==null) elements.put(position, new ArrayList<>(elementsToAdd));
        else {
            els.addAll(elementsToAdd);
            Utils.removeDuplicates(els, false);
        }
        if (retrievedElements.containsKey(position)) retrievedElements.get(position).addAll(getObjects(position, elementsToAdd));
        return this;
    }
    
    public synchronized Selection removeElementStrings(String position, Collection<String> elementsToRemove) {
        if (elementsToRemove==null || elementsToRemove.isEmpty()) return this;
        touch();
        List<String> els = this.elements.get(position);
        if (tracked && els != null) {
            List<String> removed = elementsToRemove.stream().filter(els::contains).collect(Collectors.toList());
            if (!removed.isEmpty()) {
                List<SegmentedObject> removedObjects = getObjects(position, removed).stream().filter(Objects::nonNull).collect(Collectors.toList());
                els.removeAll(removed);
                if (retrievedElements.containsKey(position)) retrievedElements.get(position).removeIf(o -> removed.contains(indicesString(o)));
                SelectionTracker.fire(this, SelectionTracker.CHANGE.REMOVED, position, removedObjects);
            }
            return this;
        }
        if (els!=null) els.removeAll(elementsToRemove);
        if (retrievedElements.containsKey(position)) retrievedElements.get(position).removeIf(o -> elementsToRemove.contains(indicesString(o)));
        return this;
    }    
  
    public boolean removeElement(SegmentedObject elementToRemove) {
        String position = elementToRemove.getPositionName();
        if (elements.containsKey(position)) {
            touch();
            boolean rem = elements.get(position).remove(indicesString(elementToRemove));
            if (rem && retrievedElements.containsKey(position)) retrievedElements.get(position).remove(elementToRemove);
            if (rem && tracked) SelectionTracker.fire(this, SelectionTracker.CHANGE.REMOVED, position, Collections.singletonList(elementToRemove));
            return rem;
        }
        return false;
    }

    public synchronized void removeElements(Collection<SegmentedObject> elementsToRemove) {
        if (elementsToRemove==null || elementsToRemove.isEmpty()) return;
        Map<String, List<SegmentedObject>> elByPos = SegmentedObjectUtils.splitByPosition(elementsToRemove);
        elByPos.forEach(this::removeElements);
    }

    protected synchronized void removeElements(String position, Collection<SegmentedObject> elementsToRemove) {
        if (elementsToRemove==null || elementsToRemove.isEmpty()) return;
        Collection<String> els = get(position, false);
        if (els == null) return;
        touch();
        List<SegmentedObject> objects = retrievedElements.get(position);
        if (tracked) {
            List<SegmentedObject> removed = new ArrayList<>();
            for (SegmentedObject o : elementsToRemove) {
                if (els.remove(indicesString(o))) removed.add(o);
                if (objects != null) objects.remove(o);
            }
            SelectionTracker.fire(this, SelectionTracker.CHANGE.REMOVED, position, removed);
            return;
        }
        if (objects != null ) {
            for (SegmentedObject o : elementsToRemove) {
                if (objects.remove(o)) els.remove(indicesString(o));
            }
        } else {
            for (SegmentedObject o : elementsToRemove) els.remove(indicesString(o));
        }
    }

    /**
     * Replaces index paths (used when objects are relabeled, see {@link SelectionTracker}). Removal is performed before addition so that permutations are handled. Cached objects are unchanged as they are the same instances.
     */
    synchronized void remapElementStrings(String position, List<String> oldIndices, List<String> newIndices) {
        List<String> els = elements.get(position);
        if (els == null) return;
        els.removeAll(oldIndices);
        for (String n : newIndices) if (!els.contains(n)) els.add(n);
    }

    /**
     * Removes objects without notification (used by {@link SelectionTracker} to keep all instances of a tracked selection consistent). Must be called before objects are relabeled.
     * @return removed objects (that were contained in this selection)
     */
    synchronized List<SegmentedObject> removeElementsQuietly(String position, Collection<SegmentedObject> objects) {
        List<String> els = elements.get(position);
        if (els == null || objects.isEmpty()) return Collections.emptyList();
        List<SegmentedObject> removed = new ArrayList<>();
        for (SegmentedObject o : objects) if (els.remove(indicesString(o))) removed.add(o);
        List<SegmentedObject> cached = retrievedElements.get(position);
        if (cached != null) cached.removeAll(objects);
        if (!removed.isEmpty()) touch();
        return removed;
    }

    /**
     * Adds objects without notification (used by {@link SelectionTracker} to keep all instances of a tracked selection consistent)
     * @return added objects (that were not already contained in this selection)
     */
    synchronized List<SegmentedObject> addElementsQuietly(String position, Collection<SegmentedObject> objects) {
        Collection<String> els = get(position, true);
        List<SegmentedObject> added = new ArrayList<>();
        for (SegmentedObject o : objects) {
            String idx = indicesString(o);
            if (!els.contains(idx)) {
                els.add(idx);
                added.add(o);
            }
        }
        List<SegmentedObject> cached = retrievedElements.get(position);
        if (cached != null) for (SegmentedObject o : added) if (!cached.contains(o)) cached.add(o);
        if (!added.isEmpty()) touch();
        return added;
    }

    public synchronized void removeChildrenOf(List<SegmentedObject> parents) { 
        if (objectClassIdx==-2) return;
        Map<String, List<SegmentedObject>> parentsByPosition = SegmentedObjectUtils.splitByPosition(parents);
        for (String position : parentsByPosition.keySet()) {
            List<SegmentedObject> posParents = parentsByPosition.get(position);
            int parentSIdx = objectClassIdx==-1 ? -1 : this.mDAO.getExperiment().getStructure(objectClassIdx).getParentStructure();
            Map<Integer, List<SegmentedObject>> parentsBySIdx = SegmentedObjectUtils.splitByStructureIdx(posParents, true);
            for (int parentSIdxToRemove : parentsBySIdx.keySet()) {
                List<SegmentedObject> parentsToRemove = parentsBySIdx.get(parentSIdxToRemove);
                if (parentSIdxToRemove == parentSIdx) { // direct children, most common case
                    Set<String> elements = getElementStrings(position);
                    if (elements.isEmpty()) continue;
                    Map<String, List<String>> parentToChildrenMap = elements.stream().collect(Collectors.groupingBy(Selection::getParent));
                    Set<String> curParents = new HashSet<>(Utils.transform(parentsToRemove, Selection::indicesString));
                    curParents.retainAll(parentToChildrenMap.keySet()); // intersection
                    if (curParents.isEmpty()) continue;
                    List<String> toRemove = new ArrayList<>();
                    for (String p : curParents) toRemove.addAll(parentToChildrenMap.get(p));
                    this.removeElementStrings(position, toRemove);
                } else if (parentSIdxToRemove == objectClassIdx) { // same object class
                    removeElements(parentsToRemove);
                } else {
                    Set<SegmentedObject> parentSet = new HashSet<>(parentsToRemove);
                    removeElements(getElements(position).stream().filter(o -> parentSet.contains(o.getParent(parentSIdxToRemove))).collect(Collectors.toList()));
                }
            }
        }
    }
    
    public synchronized void clear() {
        touch();
        if (tracked && mDAO != null) {
            for (String position : new ArrayList<>(elements.keySet())) {
                List<SegmentedObject> removed = getElements(position);
                removed = removed == null ? Collections.emptyList() : new ArrayList<>(removed);
                elements.remove(position);
                SelectionTracker.fire(this, SelectionTracker.CHANGE.REMOVED, position, removed);
            }
        }
        elements.clear();
        if (retrievedElements!=null) retrievedElements.clear();
    }

    @Override 
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append(name).append(" (");
        if (objectClassIdx==-2) sb.append("NO OBJECT CLASS");
        else if (objectClassIdx==-1) sb.append("Viewfield");
        else if (mDAO==null || mDAO.getExperiment().getStructureCount()<=objectClassIdx) sb.append("oc=").append(objectClassIdx);
        else sb.append(mDAO.getExperiment().getStructure(objectClassIdx).getName());
        sb.append("; n=").append(count()).append(")");
        if (isNavigate()) sb.append("[NAV]");
        if (isDisplayingObjects()) sb.append("[O]");
        if (isDisplayingTracks()) sb.append("[T]");
        if (isHighlightingTracks()) sb.append("[H]");
        if (isActive(0)) sb.append("[A:0]");
        if (isActive(1)) sb.append("[A:1]");
        return sb.toString();
    }
    public boolean isEmpty() {
        for (List l : elements.values()) if (!l.isEmpty()) return false;
        return true;
    }
    public int count() {
        int c = 0;
        for (String k : elements.keySet()) c+=get(k, true).size();
        return c;
    }
    public int count(String position) {
        return get(position, true).size();
    }
    public String getName() {
        return name;
    }

    @Override public int compareTo(Selection o) {
        return this.name.compareTo(o.name);
    }

    @Override
    public int hashCode() {
        return name.hashCode();
    }

    @Override
    public boolean equals(Object obj) {
        if (obj instanceof Selection) {
            return ((Selection)obj).name.equals(name);
        } else return false;
    }
    // morphium
    public Selection() {}

    public static Selection generateSelection(String name, int structureIdx, Map<String, List<String>> elements) {
        Selection res= new Selection();
        if (name==null) name="current";
        res.name=name;
        res.objectClassIdx=structureIdx;
        res.elements=elements;
        return res;
    }
    public static Selection generateSelection(String name, MasterDAO mDAO, Map<String, List<SegmentedObject>> elements) {
        Selection res= new Selection();
        if (name==null) name="current";
        res.name=name;
        res.mDAO = mDAO;
        List<String> positions = new ArrayList<>(elements.keySet());
        for (String p : positions) if (elements.get(p).isEmpty()) elements.remove(p);
        if (elements.isEmpty()) res.objectClassIdx = -1;
        else {
            res.objectClassIdx=elements.entrySet().iterator().next().getValue().get(0).getStructureIdx();
            for (List<SegmentedObject> l : elements.values()) {
                if (!Utils.objectsAllHaveSameProperty(l, o->o.getStructureIdx()==res.objectClassIdx)) {
                    throw new IllegalArgumentException("All elements should have same object class index");
                }
            }
        }

        res.elements=new HashMap<>(elements.size());
        elements.forEach((p, e) -> res.elements.put(p, e.stream().map(Selection::indicesString).collect(Collectors.toList())));
        return res;
    }
    public static String getParent(String idx) {
        int[] i = parseIndices(idx);
        if (i.length==1) {
            return idx;
        } else {
            int[] ii = new int[i.length-1];
            System.arraycopy(i, 0, ii, 0, ii.length);
            return indicesToString(ii);
        }
    }
    public static String getParent(String idx, int n) {
        if (n==0) return idx;
        int[] i = parseIndices(idx);
        if (false && i.length==2) {
            i[1]=0;
            return indicesToString(i);
        } else {
            n = Math.min(i.length-1, n);
            int[] ii = new int[i.length-n];
            System.arraycopy(i, 0, ii, 0, ii.length);
            return indicesToString(ii);
        }
    }

    @Override
    public JSONObject toJSONEntry() {
        JSONObject res= new JSONObject();
        res.put("objects", JSONUtils.toJSONObject(elements));
        res.put("name", name);
        res.put("objectClassIdx", objectClassIdx);
        res.put("color", color);
        if (tracked) res.put("tracked", true);
        /*res.put("displayingTracks", displayingTracks);
        res.put("displayingObjects", displayingObjects);
        res.put("highlightingTracks", highlightingTracks);*/
        return res;
    }

    @Override
    public void initFromJSONEntry(Object jsonEntry) {
        JSONObject jo = (JSONObject)jsonEntry;
        elements = (Map<String, List<String>>)JSONUtils.get(jo, "objects", "elements");
        name = (String)JSONUtils.get(jo,"name", "_id");
        objectClassIdx = ((Number)JSONUtils.get(jo, "objectClassIdx", "structureIdx", "structure_idx")).intValue();
        if (jo.containsKey("color")) color = (String)jo.get("color");
        if (jo.containsKey("tracked")) setTracked((Boolean)jo.get("tracked"));
        touch();
        /*if (jo.containsKey("displayingTracks")) displayingTracks = (Boolean)jo.get("displayingTracks");
        if (jo.containsKey("displayingObjects")) displayingObjects = (Boolean)jo.get("displayingObjects");
        if (jo.containsKey("highlightingTracks")) highlightingTracks = (Boolean)jo.get("highlightingTracks");*/
    }
}
