package bacmman.plugins.plugins.trackers.nested_spot_tracker;

import java.io.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Training data of the spot and link models of GenericTracker: candidate spots of curated tracks with their intensity features (computed with a superset of the feature settings, see {@link SpotFeatures}) and whether they are curated, and candidate links between them (distance in µm, number of missing frames, whether they are curated links).
 * Temporal spot features are recomputed for the settings of the tracker from the candidate links (spots of the previous / next frame within the maximal linking distance) and from the distance to the closest spot of the previous / next frame.
 * Stored as a gzipped binary file: header (JSON), spots, links. Features and distances are stored as half-precision floats (float16: relative precision 5e-4, about half the size of float32 values, which barely compress)
 */
public class TrainingDataTable {
    /** names of the intensity features */
    public String[] names;
    /** settings of the computation of the features that are not given by their names (see LogisticSpotModel.featureSettings) */
    public String featureSettings = "";
    /** distance used for the links and temporal features (e.g. BACTERIA_SPINE) */
    public String distance = "";
    /** candidate links: maximal distance between successive frames, maximal distance with missing frames (µm), maximal number of missing frames */
    public double maxDistance, maxGapDistance;
    public int maxGap;
    public String description = "";
    /** number of dimensions of the images the features were computed on (scale normalization of the gaussian of scale-space features) */
    public int dimensions = 2;
    // spots
    public float[][] features = new float[0][];
    public boolean[] curated = new boolean[0];
    /** distance (µm) to the closest spot of the previous / next frame; +infinity if none */
    public float[] previousDistance = new float[0], nextDistance = new float[0];
    // links
    public int[] source = new int[0], target = new int[0];
    public float[] linkDistance = new float[0];
    public byte[] gap = new byte[0];
    public boolean[] curatedLink = new boolean[0];
    // optional (null if unknown): group of each spot (e.g. index of its curated track: spots of a group are correlated, e.g. for cross-validation), dataset of each spot (index in datasetNames)
    public int[] group;
    public byte[] dataset;
    public String[] datasetNames;

    public int indexOf(String name) {
        for (int i = 0; i < names.length; ++i) if (names[i].equals(name)) return i;
        return -1;
    }

    /** @return whether feature {@param name} can be read: stored, or computed from stored features (see {@link SpotFeatures#baseDependencies}: blob scale, scale-space features, L and SI at the center from the hessian eigenvalues...) */
    public boolean has(String name) {
        return SpotFeatures.baseDependencies(name, n -> indexOf(n) >= 0) != null;
    }

    /** @return values of feature {@param name} for each spot (see {@link #has}). Scale-space features are always recomputed from the per-scale features, even if they are stored (computed by an older version) */
    public double[] column(String name) {
        List<String> deps = SpotFeatures.baseDependencies(name, n -> indexOf(n) >= 0);
        if (deps == null) throw new IllegalArgumentException("Default dataset: no feature " + name);
        int n = features.length;
        double[] res = new double[n];
        int i = indexOf(name);
        if (i >= 0 && SpotFeatures.derived(name) == null) {
            for (int k = 0; k < n; ++k) res[k] = features[k][i];
            return res;
        }
        Map<String, Integer> idx = new HashMap<>();
        for (String dep : deps) idx.put(dep, indexOf(dep));
        for (int k = 0; k < n; ++k) {
            float[] f = features[k];
            res[k] = SpotFeatures.value(name, idx::containsKey, dep -> f[idx.get(dep)], dimensions);
        }
        return res;
    }

    /** @return names of {@param requested} that are not features of this table (see {@link #has}) */
    public List<String> missing(String[] requested) {
        List<String> res = new ArrayList<>();
        for (String r : requested) if (!has(r)) res.add(r);
        return res;
    }

    public void write(OutputStream os) throws IOException {
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(os)))) {
            org.json.simple.JSONObject h = new org.json.simple.JSONObject();
            org.json.simple.JSONArray n = new org.json.simple.JSONArray();
            n.addAll(Arrays.asList(names));
            h.put("names", n);
            h.put("featureSettings", featureSettings);
            h.put("distance", distance);
            h.put("maxDistance", maxDistance);
            h.put("maxGapDistance", maxGapDistance);
            h.put("maxGap", maxGap);
            h.put("description", description);
            h.put("dimensions", dimensions);
            h.put("precision", "float16");
            if (group != null) {
                h.put("groups", true);
                org.json.simple.JSONArray dn = new org.json.simple.JSONArray();
                if (datasetNames != null) dn.addAll(Arrays.asList(datasetNames));
                h.put("datasetNames", dn);
            }
            out.writeUTF(h.toJSONString());
            out.writeInt(features.length);
            for (int i = 0; i < features.length; ++i) {
                out.writeBoolean(curated[i]);
                for (float v : features[i]) out.writeShort(toHalf(v));
                out.writeShort(toHalf(previousDistance[i]));
                out.writeShort(toHalf(nextDistance[i]));
            }
            out.writeInt(source.length);
            for (int i = 0; i < source.length; ++i) {
                out.writeInt(source[i]);
                out.writeInt(target[i]);
                out.writeShort(toHalf(linkDistance[i]));
                out.writeByte(gap[i]);
                out.writeBoolean(curatedLink[i]);
            }
            if (group != null) for (int i = 0; i < features.length; ++i) {
                out.writeInt(group[i]);
                out.writeByte(dataset == null ? 0 : dataset[i]);
            }
        }
    }

    public static TrainingDataTable read(InputStream is) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(is)))) {
            TrainingDataTable t = new TrainingDataTable();
            org.json.simple.JSONObject h;
            try {
                h = (org.json.simple.JSONObject) new org.json.simple.parser.JSONParser().parse(in.readUTF());
            } catch (org.json.simple.parser.ParseException e) {
                throw new IOException("invalid header", e);
            }
            t.names = ((List<?>) h.get("names")).stream().map(Object::toString).toArray(String[]::new);
            t.featureSettings = (String) h.get("featureSettings");
            t.distance = (String) h.get("distance");
            t.maxDistance = ((Number) h.get("maxDistance")).doubleValue();
            t.maxGapDistance = ((Number) h.get("maxGapDistance")).doubleValue();
            t.maxGap = ((Number) h.get("maxGap")).intValue();
            t.description = (String) h.getOrDefault("description", "");
            t.dimensions = ((Number) h.getOrDefault("dimensions", 2)).intValue();
            boolean half = "float16".equals(h.get("precision"));
            java.util.function.Supplier<Float> rf = () -> {
                try {
                    return half ? fromHalf(in.readShort()) : in.readFloat();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            };
            int n = in.readInt();
            t.features = new float[n][t.names.length];
            t.curated = new boolean[n];
            t.previousDistance = new float[n];
            t.nextDistance = new float[n];
            for (int i = 0; i < n; ++i) {
                t.curated[i] = in.readBoolean();
                for (int j = 0; j < t.names.length; ++j) t.features[i][j] = rf.get();
                t.previousDistance[i] = rf.get();
                t.nextDistance[i] = rf.get();
            }
            int m = in.readInt();
            t.source = new int[m];
            t.target = new int[m];
            t.linkDistance = new float[m];
            t.gap = new byte[m];
            t.curatedLink = new boolean[m];
            for (int i = 0; i < m; ++i) {
                t.source[i] = in.readInt();
                t.target[i] = in.readInt();
                t.linkDistance[i] = rf.get();
                t.gap[i] = in.readByte();
                t.curatedLink[i] = in.readBoolean();
            }
            if (Boolean.TRUE.equals(h.get("groups"))) {
                t.group = new int[n];
                t.dataset = new byte[n];
                for (int i = 0; i < n; ++i) {
                    t.group[i] = in.readInt();
                    t.dataset[i] = in.readByte();
                }
                t.datasetNames = ((List<?>) h.getOrDefault("datasetNames", new ArrayList<>())).stream().map(Object::toString).toArray(String[]::new);
            }
            return t;
        }
    }

    /** @return half-precision (IEEE 754 binary16) bits of {@param f}: rounded, NaN and infinities kept, overflow to infinity */
    public static short toHalf(float f) {
        int bits = Float.floatToIntBits(f);
        int sign = (bits >>> 16) & 0x8000;
        if (Float.isNaN(f)) return (short) (sign | 0x7e00);
        int abs = bits & 0x7fffffff;
        int val = abs + 0x1000; // rounding
        if (val >= 0x47800000) { // overflow or infinity
            return (short) (sign | 0x7c00);
        }
        if (val >= 0x38800000) return (short) (sign | ((val - 0x38000000) >>> 13)); // normal
        if (val < 0x33000000) return (short) sign; // too small: zero
        int e = abs >>> 23; // subnormal
        return (short) (sign | ((((abs & 0x7fffff) | 0x800000) + (0x800000 >>> (e - 102))) >>> (126 - e)));
    }

    /** @return float value of half-precision bits {@param h} */
    public static float fromHalf(short h) {
        int hb = h & 0xffff, mant = hb & 0x03ff, exp = hb & 0x7c00;
        if (exp == 0x7c00) exp = 0x3fc00; // NaN / infinity
        else if (exp != 0) exp += 0x1c000; // normal
        else if (mant != 0) { // subnormal
            exp = 0x1c400;
            do {
                mant <<= 1;
                exp -= 0x400;
            } while ((mant & 0x400) == 0);
            mant &= 0x3ff;
        }
        return Float.intBitsToFloat((hb & 0x8000) << 16 | (exp | mant) << 13);
    }

    /**
     * @param names names of the intensity features (all in this table, see {@link #has})
     * @return features of each spot
     */
    public double[][] spotFeatures(String[] names) {
        int n = features.length;
        double[][] res = new double[n][names.length];
        for (int k = 0; k < names.length; ++k) {
            double[] col = column(names[k]);
            for (int i = 0; i < n; ++i) res[i][k] = col[i];
        }
        return res;
    }
}
