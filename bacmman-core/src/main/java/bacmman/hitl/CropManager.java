package bacmman.hitl;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;

import java.util.*;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;

/**
 * Manages the image areas (crops) used as training samples in human-in-the-loop training.
 * <p>
 * Crops are defined in the XY plane, in the landmark of their parent image (origin = 0). All sizes are relative to the training tile size T:
 * <ul>
 *     <li>if the parent is smaller than {@code fullImageMaxFactor} x T along each axis, the whole parent image is a single crop</li>
 *     <li>otherwise, crops are created around annotations (margin: {@code marginFactor} x T), have minimal size {@code minCropFactor} x T. A new annotation is:
 *         <ol>
 *             <li>assigned to an existing crop if it is included in it</li>
 *             <li>merged with nearby crops if the merged crop is not larger than {@code maxCropFactor} x T and its area is not larger than {@code mergeSlack} x the area covered by the separate crops</li>
 *             <li>otherwise a new crop is created, positioned so that its overlap with existing crops is minimal</li>
 *         </ol>
 *     </li>
 *     <li>crops that do not contain any annotation anymore are removed</li>
 * </ul>
 * Each crop has a unique id and a version, incremented each time its content must be re-exported.
 */
public class CropManager {
    public static class Box {
        public final int xMin, xMax, yMin, yMax; // inclusive bounds
        public Box(int xMin, int xMax, int yMin, int yMax) {
            this.xMin = xMin; this.xMax = xMax; this.yMin = yMin; this.yMax = yMax;
        }
        public static Box ofSize(int x, int y, int sizeX, int sizeY) {
            return new Box(x, x + sizeX - 1, y, y + sizeY - 1);
        }
        public int sizeX() {return xMax - xMin + 1;}
        public int sizeY() {return yMax - yMin + 1;}
        public long area() {return isEmpty() ? 0 : (long)sizeX() * sizeY();}
        public boolean isEmpty() {return xMax < xMin || yMax < yMin;}
        public boolean contains(Box o) {return o.xMin >= xMin && o.xMax <= xMax && o.yMin >= yMin && o.yMax <= yMax;}
        public boolean intersects(Box o) {return o.xMin <= xMax && o.xMax >= xMin && o.yMin <= yMax && o.yMax >= yMin;}
        public Box intersection(Box o) {return new Box(Math.max(xMin, o.xMin), Math.min(xMax, o.xMax), Math.max(yMin, o.yMin), Math.min(yMax, o.yMax));}
        public Box union(Box o) {return new Box(Math.min(xMin, o.xMin), Math.max(xMax, o.xMax), Math.min(yMin, o.yMin), Math.max(yMax, o.yMax));}
        public Box dilate(int m) {return new Box(xMin - m, xMax + m, yMin - m, yMax + m);}
        public Box translate(int dx, int dy) {return new Box(xMin + dx, xMax + dx, yMin + dy, yMax + dy);}
        /**
         * @return box enlarged (centered) to have at least the given size, then translated / clamped to fit within {@code bounds}
         */
        public Box ensureSize(int minSizeX, int minSizeY, Box bounds) {
            int sX = Math.min(Math.max(sizeX(), minSizeX), bounds.sizeX());
            int sY = Math.min(Math.max(sizeY(), minSizeY), bounds.sizeY());
            int x = xMin - (sX - sizeX()) / 2, y = yMin - (sY - sizeY()) / 2;
            x = Math.max(bounds.xMin, Math.min(x, bounds.xMax - sX + 1));
            y = Math.max(bounds.yMin, Math.min(y, bounds.yMax - sY + 1));
            return ofSize(x, y, sX, sY);
        }
        public long overlapArea(Box o) {return intersection(o).area();}
        @Override public boolean equals(Object o) {
            if (!(o instanceof Box)) return false;
            Box b = (Box)o;
            return b.xMin == xMin && b.xMax == xMax && b.yMin == yMin && b.yMax == yMax;
        }
        @Override public int hashCode() {return Objects.hash(xMin, xMax, yMin, yMax);}
        @Override public String toString() {return "[x:" + xMin + "-" + xMax + ", y:" + yMin + "-" + yMax + "]";}
        public JSONArray toJSON() {
            JSONArray res = new JSONArray();
            res.add(xMin); res.add(xMax); res.add(yMin); res.add(yMax);
            return res;
        }
        public static Box fromJSON(JSONArray a) {
            ToIntFunction<Integer> get = i -> ((Number)a.get(i)).intValue();
            return new Box(get.applyAsInt(0), get.applyAsInt(1), get.applyAsInt(2), get.applyAsInt(3));
        }
    }

    public static class Crop {
        public final int id;
        Box box;
        int version;
        Crop(int id, Box box, int version) {
            this.id = id; this.box = box; this.version = version;
        }
        public Box getBox() {return box;}
        public int getVersion() {return version;}
        @Override public String toString() {return "Crop#" + id + "v" + version + box;}
    }

    public static class Update {
        public final Set<Crop> changed = new LinkedHashSet<>();
        public final Set<Crop> removed = new LinkedHashSet<>();
        public boolean isEmpty() {return changed.isEmpty() && removed.isEmpty();}
        @Override public String toString() {return "changed=" + changed + " removed=" + removed;}
    }

    public static class Parameters {
        public int tileX = 512, tileY = 512;
        public double fullImageMaxFactor = 2, minCropFactor = 1, maxCropFactor = 2, marginFactor = 0.125, mergeSlack = 1.3, maxOverlap = 0.25;
        public Parameters setTile(int tileX, int tileY) {this.tileX = tileX; this.tileY = tileY; return this;}
        public Parameters setFactors(double fullImageMax, double minCrop, double maxCrop, double margin) {
            this.fullImageMaxFactor = fullImageMax; this.minCropFactor = minCrop; this.maxCropFactor = maxCrop; this.marginFactor = margin;
            return this;
        }
        public Parameters setMerge(double mergeSlack, double maxOverlap) {this.mergeSlack = mergeSlack; this.maxOverlap = maxOverlap; return this;}
        int minX() {return (int)Math.ceil(minCropFactor * tileX);}
        int minY() {return (int)Math.ceil(minCropFactor * tileY);}
        int maxX() {return Math.max(minX(), (int)Math.floor(maxCropFactor * tileX));}
        int maxY() {return Math.max(minY(), (int)Math.floor(maxCropFactor * tileY));}
        int margin() {return (int)Math.round(marginFactor * Math.max(tileX, tileY));}
        boolean isFullImage(Box parent) {return parent.sizeX() <= fullImageMaxFactor * tileX && parent.sizeY() <= fullImageMaxFactor * tileY;}
    }

    final Parameters params;
    final Map<String, List<Crop>> cropsByParent = new LinkedHashMap<>();
    int nextId = 0;

    public CropManager(Parameters params) {
        this.params = params;
    }

    public Parameters getParameters() {return params;}

    public List<Crop> getCrops(String parentKey) {
        return Collections.unmodifiableList(cropsByParent.getOrDefault(parentKey, Collections.emptyList()));
    }

    public Map<String, List<Crop>> getAllCrops() {
        return Collections.unmodifiableMap(cropsByParent);
    }

    public synchronized int cropCount() {
        return cropsByParent.values().stream().mapToInt(List::size).sum();
    }

    /**
     * Updates crops of a parent image after annotations were modified.
     * @param parentKey identifier of the parent image
     * @param parentBounds bounds of the parent image (in the landmark of crops, usually origin = 0)
     * @param addedOrModified bounding boxes of added or modified annotations
     * @param removed bounding boxes of removed annotations
     * @param allAnnotations bounding boxes of all current annotations of the parent (after modification)
     * @return crops to (re-)export and removed crops
     */
    public synchronized Update update(String parentKey, Box parentBounds, Collection<Box> addedOrModified, Collection<Box> removed, Collection<Box> allAnnotations) {
        Update res = new Update();
        List<Crop> crops = cropsByParent.computeIfAbsent(parentKey, k -> new ArrayList<>());
        if (params.isFullImage(parentBounds)) {
            if (allAnnotations.isEmpty()) {
                res.removed.addAll(crops);
                crops.clear();
            } else if (!addedOrModified.isEmpty() || !removed.isEmpty()) {
                if (crops.isEmpty()) crops.add(new Crop(nextId++, parentBounds, -1)); // version incremented to 0 below
                else {
                    Crop c = crops.get(0);
                    c.box = parentBounds;
                }
                res.changed.add(crops.get(0));
            }
        } else {
            int margin = params.margin();
            // removed annotations: re-export crops that contain them
            for (Box r : removed) {
                for (Crop c : crops) if (c.box.intersects(r)) res.changed.add(c);
            }
            for (Box a0 : addedOrModified) {
                Box a = a0.dilate(margin).intersection(parentBounds);
                if (a.isEmpty()) continue;
                processAddition(a, parentBounds, crops, res);
            }
            // crops overlapping modified annotations that are not entirely included in them also need to be re-exported
            for (Box a0 : addedOrModified) {
                for (Crop c : crops) if (c.box.intersects(a0)) res.changed.add(c);
            }
            // remove crops without annotation
            Iterator<Crop> it = crops.iterator();
            while (it.hasNext()) {
                Crop c = it.next();
                if (allAnnotations.stream().noneMatch(c.box::intersects)) {
                    it.remove();
                    res.changed.remove(c);
                    res.removed.add(c);
                }
            }
        }
        if (crops.isEmpty()) cropsByParent.remove(parentKey);
        for (Crop c : res.changed) if (!res.removed.contains(c)) c.version++;
        res.changed.removeAll(res.removed);
        return res;
    }

    void processAddition(Box a, Box parentBounds, List<Crop> crops, Update res) {
        // 1) included in existing crop
        for (Crop c : crops) {
            if (c.box.contains(a)) {
                res.changed.add(c);
                return;
            }
        }
        // 2) merge with nearby crops (cascade)
        Box u = a;
        Crop target = null;
        boolean mergedSomething = true;
        while (mergedSomething) {
            mergedSomething = false;
            Box cur = u;
            Crop curTarget = target;
            List<Crop> candidates = crops.stream().filter(c -> c != curTarget && c.box.intersects(cur)).sorted(Comparator.comparingLong((Crop c) -> -c.box.overlapArea(cur))).collect(Collectors.toList());
            for (Crop c : candidates) {
                Box merged = u.union(c.box);
                if (canMerge(u, c.box, merged)) {
                    u = merged;
                    if (target == null) target = c;
                    else if (c != target) { // absorbed crop
                        crops.remove(c);
                        res.removed.add(c);
                    }
                    mergedSomething = true;
                    break;
                }
            }
        }
        if (target != null) {
            target.box = u.ensureSize(params.minX(), params.minY(), parentBounds);
            res.changed.add(target);
            absorbIncluded(target, crops, res);
            return;
        }
        // 3) new crop with minimal overlap
        Box newBox = bestPosition(a, parentBounds, crops);
        // if overlap is still too high: force merge with the most overlapping crop if size allows
        Crop mostOverlapping = crops.stream().max(Comparator.comparingLong(c -> c.box.overlapArea(newBox))).orElse(null);
        if (mostOverlapping != null && mostOverlapping.box.overlapArea(newBox) > params.maxOverlap * newBox.area()) {
            Box merged = mostOverlapping.box.union(a);
            if (merged.sizeX() <= params.maxX() && merged.sizeY() <= params.maxY()) {
                mostOverlapping.box = merged.ensureSize(params.minX(), params.minY(), parentBounds);
                res.changed.add(mostOverlapping);
                absorbIncluded(mostOverlapping, crops, res);
                return;
            }
        }
        Crop c = new Crop(nextId++, newBox, -1); // version incremented to 0
        crops.add(c);
        res.changed.add(c);
    }

    void absorbIncluded(Crop target, List<Crop> crops, Update res) { // crops entirely included in another one are redundant
        Iterator<Crop> it = crops.iterator();
        while (it.hasNext()) {
            Crop c = it.next();
            if (c != target && target.box.contains(c.box)) {
                it.remove();
                res.removed.add(c);
            }
        }
    }

    boolean canMerge(Box a, Box b, Box merged) {
        if (merged.sizeX() > params.maxX() || merged.sizeY() > params.maxY()) return false;
        // area covered by the 2 separate crops: each one at least of minimal size
        Box parentInf = new Box(Integer.MIN_VALUE / 4, Integer.MAX_VALUE / 4, Integer.MIN_VALUE / 4, Integer.MAX_VALUE / 4);
        Box aa = a.ensureSize(params.minX(), params.minY(), parentInf);
        Box bb = b.ensureSize(params.minX(), params.minY(), parentInf);
        double separate = aa.area() + bb.area() - aa.overlapArea(bb);
        return merged.ensureSize(params.minX(), params.minY(), parentInf).area() <= params.mergeSlack * separate;
    }

    /**
     * @return box of minimal size containing {@code a}, within {@code parentBounds}, whose overlap with existing crops is minimal
     */
    Box bestPosition(Box a, Box parentBounds, List<Crop> crops) {
        int sX = Math.min(Math.max(a.sizeX(), params.minX()), parentBounds.sizeX());
        int sY = Math.min(Math.max(a.sizeY(), params.minY()), parentBounds.sizeY());
        // feasible origins: box must contain a (when possible) and be within parent
        int xLo = Math.max(parentBounds.xMin, a.xMax - sX + 1), xHi = Math.min(parentBounds.xMax - sX + 1, a.xMin);
        int yLo = Math.max(parentBounds.yMin, a.yMax - sY + 1), yHi = Math.min(parentBounds.yMax - sY + 1, a.yMin);
        if (xLo > xHi) {xLo = xHi = Math.max(parentBounds.xMin, Math.min(a.xMin, parentBounds.xMax - sX + 1));}
        if (yLo > yHi) {yLo = yHi = Math.max(parentBounds.yMin, Math.min(a.yMin, parentBounds.yMax - sY + 1));}
        Box centered = a.ensureSize(sX, sY, parentBounds);
        if (crops.isEmpty()) return centered;
        Box best = centered;
        long bestOverlap = totalOverlap(centered, crops);
        int steps = 8;
        for (int i = 0; i <= steps; ++i) {
            int x = xLo + (int)Math.round((xHi - xLo) * i / (double)steps);
            for (int j = 0; j <= steps; ++j) {
                int y = yLo + (int)Math.round((yHi - yLo) * j / (double)steps);
                Box b = Box.ofSize(x, y, sX, sY);
                long o = totalOverlap(b, crops);
                if (o < bestOverlap) {
                    bestOverlap = o;
                    best = b;
                }
            }
        }
        return best;
    }

    static long totalOverlap(Box b, List<Crop> crops) {
        long s = 0;
        for (Crop c : crops) s += c.box.overlapArea(b);
        return s;
    }

    public synchronized void removeParent(String parentKey) {
        cropsByParent.remove(parentKey);
    }

    public synchronized JSONObject toJSON() {
        JSONObject res = new JSONObject();
        res.put("nextId", nextId);
        JSONObject parents = new JSONObject();
        cropsByParent.forEach((k, crops) -> {
            JSONArray a = new JSONArray();
            for (Crop c : crops) {
                JSONObject o = new JSONObject();
                o.put("id", c.id);
                o.put("version", c.version);
                o.put("box", c.box.toJSON());
                a.add(o);
            }
            parents.put(k, a);
        });
        res.put("crops", parents);
        return res;
    }

    public synchronized void initFromJSON(JSONObject json) {
        cropsByParent.clear();
        nextId = ((Number)json.getOrDefault("nextId", 0)).intValue();
        JSONObject parents = (JSONObject)json.get("crops");
        if (parents == null) return;
        for (Object k : parents.keySet()) {
            List<Crop> crops = new ArrayList<>();
            for (Object o : (JSONArray)parents.get(k)) {
                JSONObject jo = (JSONObject)o;
                crops.add(new Crop(((Number)jo.get("id")).intValue(), Box.fromJSON((JSONArray)jo.get("box")), ((Number)jo.get("version")).intValue()));
            }
            cropsByParent.put((String)k, crops);
        }
    }
}
