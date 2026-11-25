package bacmman.plugins.plugins.trackers.nested_spot_tracker;

import java.io.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Training data of the spot and link models of DistanceTracker: candidate spots of curated tracks with their intensity features (computed with a superset of the feature settings, see {@link SpotFeatures}) and whether they are curated, and candidate links between them (distance in µm, number of missing frames, whether they are curated links).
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

    public int indexOf(String name) {
        for (int i = 0; i < names.length; ++i) if (names[i].equals(name)) return i;
        return -1;
    }

    /** @return names of {@param requested} that are not features of this table */
    public List<String> missing(String[] requested) {
        Set<String> n = new HashSet<>(Arrays.asList(names));
        List<String> res = new ArrayList<>();
        for (String r : requested) if (!n.contains(r)) res.add(r);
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
            h.put("precision", "float16");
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
     * @param names names of the intensity features (all in this table)
     * @param temporal whether the temporal features are added (see DistanceTracker.TEMPORAL_FEATURES)
     * @param maxDistance maximal distance (µm) between spots of successive frames for the brightness of the previous / next spot
     * @param unit unit of the distances of the temporal features (µm)
     * @param cap maximal value of the distances of the temporal features (in units of {@param unit})
     * @return features of each spot
     */
    public double[][] spotFeatures(String[] names, boolean temporal, double maxDistance, double unit, double cap) {
        int[] idx = Arrays.stream(names).mapToInt(this::indexOf).toArray();
        for (int k = 0; k < idx.length; ++k) if (idx[k] < 0) throw new IllegalArgumentException("Default dataset: no feature " + names[k]);
        int brightness = indexOf(SpotFeatures.G_MEDIAN) >= 0 && Arrays.asList(names).contains(SpotFeatures.G_MEDIAN) ? indexOf(SpotFeatures.G_MEDIAN) : indexOf(SpotFeatures.L_MEDIAN);
        int n = features.length, nI = names.length;
        double[][] res = new double[n][nI + (temporal ? 6 : 0)];
        for (int i = 0; i < n; ++i) for (int k = 0; k < nI; ++k) res[i][k] = features[i][idx[k]];
        if (!temporal) return res;
        double[] bestPrev = new double[n], bestNext = new double[n];
        Arrays.fill(bestPrev, Double.NaN);
        Arrays.fill(bestNext, Double.NaN);
        for (int l = 0; l < source.length && brightness >= 0; ++l) { // spots of successive frames within the maximal distance
            if (gap[l] != 0 || !(linkDistance[l] <= maxDistance)) continue;
            int a = source[l], b = target[l];
            double qa = features[a][brightness], qb = features[b][brightness];
            if (Double.isNaN(bestPrev[b]) || qa > bestPrev[b]) bestPrev[b] = qa;
            if (Double.isNaN(bestNext[a]) || qb > bestNext[a]) bestNext[a] = qb;
        }
        for (int i = 0; i < n; ++i) {
            res[i][nI] = Double.isNaN(bestPrev[i]) ? 0 : 1;
            res[i][nI + 1] = bestPrev[i];
            res[i][nI + 2] = Float.isFinite(previousDistance[i]) && unit > 0 ? Math.min(cap, previousDistance[i] / unit) : cap;
            res[i][nI + 3] = Double.isNaN(bestNext[i]) ? 0 : 1;
            res[i][nI + 4] = bestNext[i];
            res[i][nI + 5] = Float.isFinite(nextDistance[i]) && unit > 0 ? Math.min(cap, nextDistance[i] / unit) : cap;
        }
        return res;
    }
}
