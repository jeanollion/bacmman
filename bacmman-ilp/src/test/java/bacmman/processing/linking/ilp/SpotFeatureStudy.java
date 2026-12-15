package bacmman.processing.linking.ilp;

import bacmman.plugins.plugins.spot_models.LogisticSpotModel;
import bacmman.plugins.plugins.spot_models.LogisticSpotModel.TRANSFORM;
import bacmman.plugins.plugins.trackers.GenericTracker;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.SpotFeatures;
import bacmman.plugins.plugins.trackers.nested_spot_tracker.TrainingDataTable;
import bacmman.processing.optimization.LogisticModel;
import bacmman.processing.optimization.ModelFitting;
import org.junit.Test;

import java.io.FileInputStream;
import java.io.InputStream;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Study of the transformed inputs of the logistic spot model on the default dataset: held-out performance of feature sets (cross-validation by groups of connected candidate spots, i.e. tracks), standardized coefficients and drop-one-family ablations.
 * Run: mvn -f bacmman-ilp/pom.xml test -Dtest=SpotFeatureStudy -Dilp.study=true [-Dilp.study.dataset=file.bin.gz]
 */
public class SpotFeatureStudy {
    static final int FOLDS = 5;

    /** features of the logistic spot model with all statistics (with the signed log of the gaussian scale-space maxima and the square of the log size, as in the default settings) */
    static String[] names(TRANSFORM[] transforms, boolean scaleSpace, double... scales) {
        return names(transforms, scaleSpace, true, scales);
    }

    /** @param extras signed log of the gaussian scale-space maxima and square of the log size */
    static String[] names(TRANSFORM[] transforms, boolean scaleSpace, boolean extras, double... scales) {
        LogisticSpotModel m = new LogisticSpotModel().setFeatures(transforms, LogisticSpotModel.STATISTIC.values(), scales).setScaleSpaceFeatures(scaleSpace);
        SpotFeatures.Config c = m.getFeatureConfig();
        c.logGaussianMax = extras;
        c.sizeSquare = extras;
        return SpotFeatures.featureNames(c);
    }

    /** @return fold of each spot: connected components of the candidate links (whole tracks), assigned to folds by size (balanced) */
    static int[] folds(TrainingDataTable t) {
        int n = t.features.length;
        int[] parent = IntStream.range(0, n).toArray();
        java.util.function.IntUnaryOperator find = new java.util.function.IntUnaryOperator() {
            public int applyAsInt(int i) {
                while (parent[i] != i) {
                    parent[i] = parent[parent[i]];
                    i = parent[i];
                }
                return i;
            }
        };
        for (int l = 0; l < t.source.length; ++l) {
            int a = find.applyAsInt(t.source[l]), b = find.applyAsInt(t.target[l]);
            if (a != b) parent[a] = b;
        }
        if (t.group != null) { // spots of the same curated track (also without links, e.g. spot-only datasets)
            Map<Integer, Integer> first = new HashMap<>();
            for (int i = 0; i < n; ++i) {
                if (t.group[i] < 0) continue;
                Integer f = first.putIfAbsent(t.group[i], i);
                if (f != null) {
                    int a = find.applyAsInt(i), b = find.applyAsInt(f);
                    if (a != b) parent[a] = b;
                }
            }
        }
        Map<Integer, List<Integer>> comp = new HashMap<>();
        for (int i = 0; i < n; ++i) comp.computeIfAbsent(find.applyAsInt(i), k -> new ArrayList<>()).add(i);
        List<List<Integer>> comps = new ArrayList<>(comp.values());
        comps.sort(Comparator.comparingInt((List<Integer> c) -> -c.size()).thenComparingInt(c -> c.get(0)));
        int[] size = new int[FOLDS], res = new int[n];
        for (List<Integer> c : comps) {
            int f = IntStream.range(0, FOLDS).reduce((a, b) -> size[a] <= size[b] ? a : b).getAsInt();
            size[f] += c.size();
            for (int i : c) res[i] = f;
        }
        System.out.println("STUDY groups: " + comps.size() + " components, fold sizes " + Arrays.toString(size));
        return res;
    }

    static class Result {
        double ll, auc;
        double[] llPerDataset; // null if the datasets are unknown
    }

    static Result cv(TrainingDataTable t, String[] names, int[] fold) {
        double[][] X = t.spotFeatures(names);
        double llSum = 0;
        int nAll = 0;
        List<double[]> allX = new ArrayList<>();
        List<Boolean> allY = new ArrayList<>();
        double[] pred = new double[X.length];
        for (int f = 0; f < FOLDS; ++f) {
            List<double[]> tx = new ArrayList<>(), vx = new ArrayList<>();
            List<Boolean> ty = new ArrayList<>(), vy = new ArrayList<>();
            List<Integer> vi = new ArrayList<>();
            for (int i = 0; i < X.length; ++i) {
                if (fold[i] == f) {
                    vx.add(X[i]);
                    vy.add(t.curated[i]);
                    vi.add(i);
                } else {
                    tx.add(X[i]);
                    ty.add(t.curated[i]);
                }
            }
            LogisticModel m = LogisticModel.fit(names, tx, ty, ModelFitting.L2);
            llSum += m.meanLogLikelihood(vx, vy) * vx.size();
            nAll += vx.size();
            for (int k = 0; k < vi.size(); ++k) pred[vi.get(k)] = m.logit(vx.get(k));
        }
        Result r = new Result();
        r.ll = llSum / nAll;
        if (t.dataset != null && t.datasetNames != null && t.datasetNames.length > 1) { // held-out log-likelihood per dataset, from the held-out log-odds
            int nd = t.datasetNames.length;
            double[] sum = new double[nd];
            int[] cnt = new int[nd];
            for (int i = 0; i < pred.length; ++i) {
                double z = pred[i];
                double ll = t.curated[i] ? -Math.log1p(Math.exp(-z)) : -Math.log1p(Math.exp(z));
                sum[t.dataset[i]] += ll;
                ++cnt[t.dataset[i]];
            }
            r.llPerDataset = new double[nd];
            for (int d = 0; d < nd; ++d) r.llPerDataset[d] = cnt[d] == 0 ? Double.NaN : sum[d] / cnt[d];
        }
        r.auc = auc(pred, t.curated);
        return r;
    }

    static double auc(double[] score, boolean[] y) {
        Integer[] idx = IntStream.range(0, score.length).boxed().sorted(Comparator.comparingDouble(i -> score[i])).toArray(Integer[]::new);
        double rankSum = 0;
        long pos = 0;
        for (int r = 0; r < idx.length; ) { // average ranks of ties
            int e = r;
            while (e + 1 < idx.length && score[idx[e + 1]] == score[idx[r]]) ++e;
            double avg = (r + e) / 2. + 1;
            for (int k = r; k <= e; ++k) if (y[idx[k]]) {
                rankSum += avg;
                ++pos;
            }
            r = e + 1;
        }
        long neg = idx.length - pos;
        return (rankSum - pos * (pos + 1) / 2.) / (pos * (double) neg);
    }

    /** family of a feature, for coefficient sums and ablations */
    static String family(String name) {
        String c = CANDIDATE_FAMILY.get(name);
        if (c != null) return c;
        SpotFeatures.Derived d = SpotFeatures.derived(name);
        if (d != null) {
            switch (d.kind) {
                case BLOB_SCALE: return "blob scale";
                case RS_SCALE: return "RS scale";
                case AT_RS_SCALE: return d.base.split(" ")[0] + " at RS scale";
                case SCALE_SPACE_MAX: return d.base.split(" ")[0] + " scale-space max";
                default: return d.base.split(" ")[0] + " at blob scale";
            }
        }
        if (name.equals(SpotFeatures.LOG_SIZE)) return "log size";
        return name.split(" ")[0];
    }

    static void coefficients(TrainingDataTable t, String label, String[] names) {
        double[][] X = t.spotFeatures(names);
        List<Boolean> y = new ArrayList<>();
        for (boolean b : t.curated) y.add(b);
        LogisticModel m = LogisticModel.fit(names, Arrays.asList(X), y, ModelFitting.L2);
        double[] c = m.getCoefficients();
        Map<String, Double> fam = new LinkedHashMap<>();
        Integer[] order = IntStream.range(0, names.length).boxed().sorted(Comparator.comparingDouble(i -> -Math.abs(c[i + 1]))).toArray(Integer[]::new);
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < Math.min(25, order.length); ++k) sb.append(String.format("%s=%+.2f; ", names[order[k]], c[order[k] + 1]));
        for (int i = 0; i < names.length; ++i) fam.merge(family(names[i]), Math.abs(c[i + 1]), Double::sum);
        System.out.println("STUDY COEF " + label + " (standardized, largest |coef| first): " + sb);
        System.out.println("STUDY COEF " + label + " per family (sum |coef|): " + fam.entrySet().stream().sorted(Map.Entry.comparingByValue(Comparator.reverseOrder())).map(e -> String.format("%s %.2f", e.getKey(), e.getValue())).collect(Collectors.joining(", ")));
    }

    static void print(String label, String[] names, Result r, Result ref) {
        StringBuilder pd = new StringBuilder();
        if (r.llPerDataset != null) {
            pd.append(" | per dataset:");
            for (int d = 0; d < r.llPerDataset.length; ++d) pd.append(String.format(" %.4f", r.llPerDataset[d])).append(ref != null && ref.llPerDataset != null ? String.format(" (%+.4f)", r.llPerDataset[d] - ref.llPerDataset[d]) : "");
        }
        System.out.println(String.format("STUDY %-48s %3d features: held-out log-lik %.4f AUC %.4f%s%s", label, names.length, r.ll, r.auc, ref == null ? "" : String.format(" (Δ log-lik %+.4f, Δ AUC %+.4f)", r.ll - ref.ll, r.auc - ref.auc), pd));
    }

    /** candidate transformed input -> its family (see {@link #candidates}) */
    static final Map<String, String> CANDIDATE_FAMILY = new HashMap<>();

    static double curatedQuantile(TrainingDataTable t, String name, double q) {
        double[] col = t.column(name);
        double[] v = IntStream.range(0, col.length).filter(i -> t.curated[i] && !Double.isNaN(col[i])).mapToDouble(i -> col[i]).sorted().toArray();
        return Math.round(v[(int) Math.min(v.length - 1, Math.floor(q * v.length))] * 100) / 100.;
    }

    /** @return candidate transformed inputs by family (ordered), for scales {@param S} */
    static LinkedHashMap<String, List<String>> candidates(TrainingDataTable t, double[] S) {
        String bs = SpotFeatures.blobScale(S), gs = SpotFeatures.gScale(S), ls = SpotFeatures.LOG_SIZE;
        String[] stats = {"", " median", " max"};
        LinkedHashMap<String, List<String>> res = new LinkedHashMap<>();
        java.util.function.BiConsumer<String, String> add = (fam, n) -> res.computeIfAbsent(fam, k -> new ArrayList<>()).add(n);
        SpotFeatures.OP slog = SpotFeatures.OP.slog;
        for (String st : stats) {
            add.accept("slog G scale-space max", SpotFeatures.op(slog, SpotFeatures.scaleSpaceMax("G" + st, S)));
            add.accept("slog L scale-space max", SpotFeatures.op(slog, SpotFeatures.scaleSpaceMax("L" + st, S)));
            add.accept("slog G at blob scale", SpotFeatures.op(slog, SpotFeatures.atBlobScale("G" + st, S)));
        }
        add.accept("size squares", SpotFeatures.op(SpotFeatures.OP.sq, ls));
        add.accept("size squares", SpotFeatures.op(SpotFeatures.OP.sq, SpotFeatures.op(SpotFeatures.OP.diff, ls, SpotFeatures.op(SpotFeatures.OP.log, bs), t.dimensions)));
        add.accept("SI x L", SpotFeatures.op(SpotFeatures.OP.prod, SpotFeatures.atBlobScale("SI", S), SpotFeatures.scaleSpaceMax("L", S)));
        add.accept("SI x L", SpotFeatures.op(SpotFeatures.OP.prod, SpotFeatures.atBlobScale("SI median", S), SpotFeatures.atBlobScale("L median", S)));
        for (String st : new String[]{"", " median"}) {
            add.accept("at RS scale", SpotFeatures.atRSScale("G" + st, S));
            add.accept("at RS scale", SpotFeatures.atRSScale("SI" + st, S));
            add.accept("at RS scale", SpotFeatures.atRSScale(SpotFeatures.H_RATIO + st, S));
        }
        add.accept("Hratio at blob scale", SpotFeatures.atBlobScale(SpotFeatures.H_RATIO, S));
        add.accept("Hratio at blob scale", SpotFeatures.atBlobScale(SpotFeatures.H_RATIO + " median", S));
        // scale-space extrema of the curvatures: weak curvature (Hw, region minimum) minimum over scales: round at every scale; strong curvature maximum over scales
        for (String st : new String[]{"", " median", " min"}) add.accept("Hw scale-space min", SpotFeatures.scaleSpaceMin(SpotFeatures.H_WEAK + st, S));
        for (String st : new String[]{"", " median", " max"}) add.accept("Hs scale-space max", SpotFeatures.scaleSpaceMax(SpotFeatures.H_STRONG + st, S));
        for (String st : new String[]{"", " median"}) {
            add.accept("Hratio scale-space max/min", SpotFeatures.scaleSpaceMax(SpotFeatures.H_RATIO + st, S));
            add.accept("Hratio scale-space max/min", SpotFeatures.scaleSpaceMin(SpotFeatures.H_RATIO + st, S));
            add.accept("SI scale-space max/min", SpotFeatures.scaleSpaceMax("SI" + st, S));
            add.accept("SI scale-space max/min", SpotFeatures.scaleSpaceMin("SI" + st, S));
        }
        // matched-filter scale (argmax of the scale-normalized gaussian at the center)
        add.accept("G scale", SpotFeatures.op(SpotFeatures.OP.log, gs));
        add.accept("G scale", SpotFeatures.op(SpotFeatures.OP.abs, SpotFeatures.op(SpotFeatures.OP.diff, SpotFeatures.op(SpotFeatures.OP.log, gs), SpotFeatures.op(SpotFeatures.OP.log, bs))));
        add.accept("at G scale", SpotFeatures.atGScale(SpotFeatures.H_RATIO, S));
        add.accept("at G scale", SpotFeatures.atGScale(SpotFeatures.H_RATIO + " median", S));
        add.accept("at G scale", SpotFeatures.atGScale("SI", S));
        add.accept("at G scale", SpotFeatures.atGScale("L", S));
        for (Map.Entry<String, List<String>> e : res.entrySet()) for (String n : e.getValue()) CANDIDATE_FAMILY.put(n, "+" + e.getKey());
        return res;
    }

    static String[] concat(String[] base, Collection<String> extra) {
        LinkedHashSet<String> res = new LinkedHashSet<>(Arrays.asList(base));
        res.addAll(extra);
        return res.toArray(new String[0]);
    }

    /** per-fold standardized coefficients: mean ± sd and sign agreement */
    static void foldStability(TrainingDataTable t, String label, String[] names, int[] fold, Collection<String> show) {
        double[][] X = t.spotFeatures(names);
        double[][] coef = new double[FOLDS][];
        for (int f = 0; f < FOLDS; ++f) {
            List<double[]> tx = new ArrayList<>();
            List<Boolean> ty = new ArrayList<>();
            for (int i = 0; i < X.length; ++i) if (fold[i] != f) {
                tx.add(X[i]);
                ty.add(t.curated[i]);
            }
            coef[f] = LogisticModel.fit(names, tx, ty, ModelFitting.L2).getCoefficients();
        }
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < names.length; ++k) {
            if (show != null && !show.contains(names[k])) continue;
            final int kk = k + 1;
            double m = Arrays.stream(coef).mapToDouble(c -> c[kk]).average().getAsDouble();
            double sd = Math.sqrt(Arrays.stream(coef).mapToDouble(c -> (c[kk] - m) * (c[kk] - m)).sum() / (FOLDS - 1));
            long same = Arrays.stream(coef).filter(c -> Math.signum(c[kk]) == Math.signum(m)).count();
            sb.append(String.format("%n   %-70s %+.2f ± %.2f  sign %d/%d", names[k], m, sd, same, FOLDS));
        }
        System.out.println("STUDY FOLDS " + label + ":" + sb);
    }

    static void printQuantiles(TrainingDataTable t, String name) {
        double[] col = t.column(name);
        StringBuilder sb = new StringBuilder();
        for (boolean cur : new boolean[]{true, false}) {
            double[] v = IntStream.range(0, col.length).filter(i -> t.curated[i] == cur && !Double.isNaN(col[i])).mapToDouble(i -> col[i]).sorted().toArray();
            long nan = IntStream.range(0, col.length).filter(i -> t.curated[i] == cur && Double.isNaN(col[i])).count();
            sb.append(cur ? " curated:" : " | other:");
            for (double q : new double[]{0.05, 0.25, 0.5, 0.75, 0.95}) sb.append(String.format(" %.2f", v.length == 0 ? Double.NaN : v[(int) Math.min(v.length - 1, q * v.length)]));
            if (nan > 0) sb.append(" NaN:").append(nan);
        }
        System.out.println("STUDY DIST " + name + sb);
    }

    /** candidate families on top of {@param base}: one at a time, greedy forward selection, drop-one from base + all */
    static void candidateStudy(TrainingDataTable t, String label, String[] base, LinkedHashMap<String, List<String>> cand, int[] fold) {
        Result rBase = cv(t, base, fold);
        print(label + " base", base, rBase, null);
        Map<String, Result> single = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : cand.entrySet()) {
            String[] n = concat(base, e.getValue());
            if (n.length == base.length) continue;
            Result r = cv(t, n, fold);
            single.put(e.getKey(), r);
            print(label + " + " + e.getKey(), n, r, rBase);
        }
        // greedy forward selection of families
        List<String> chosen = new ArrayList<>();
        String[] cur = base;
        Result rCur = rBase;
        while (true) {
            String best = null;
            Result rBest = null;
            for (String fam : cand.keySet()) {
                if (chosen.contains(fam)) continue;
                String[] n = concat(cur, cand.get(fam));
                if (n.length == cur.length) continue;
                Result r = cv(t, n, fold);
                if (rBest == null || r.ll > rBest.ll) {
                    rBest = r;
                    best = fam;
                }
            }
            if (best == null || rBest.ll - rCur.ll < 0.0005) break;
            chosen.add(best);
            cur = concat(cur, cand.get(best));
            print(label + " FORWARD + " + best, cur, rBest, rCur);
            rCur = rBest;
        }
        System.out.println("STUDY " + label + " forward selection: " + chosen);
        // drop-one from base + all candidates
        List<String> allC = cand.values().stream().flatMap(List::stream).collect(Collectors.toList());
        String[] full = concat(base, allC);
        Result rFull = cv(t, full, fold);
        print(label + " + all candidates", full, rFull, rBase);
        for (String fam : Arrays.stream(full).map(SpotFeatureStudy::family).distinct().collect(Collectors.toList())) {
            String[] sub = Arrays.stream(full).filter(n -> !family(n).equals(fam)).toArray(String[]::new);
            print(label + " + all candidates without " + fam, sub, cv(t, sub, fold), rFull);
        }
        foldStability(t, label + " + all candidates", full, fold, allC);
        coefficients(t, label + " + forward", cur);
    }

    /** @return spots and links of the tables {@param ts} (features: those of the first table, all must have them), datasets and groups kept distinct */
    static TrainingDataTable merge(List<TrainingDataTable> ts) {
        if (ts.size() == 1) return ts.get(0);
        if (ts.stream().map(t -> t.distance + " " + t.maxDistance + " " + t.maxGapDistance + " " + t.maxGap).distinct().count() > 1 && ts.stream().filter(t -> t.source.length > 0).count() > 1) throw new IllegalArgumentException("merge: tables with links computed with different settings");
        TrainingDataTable r = new TrainingDataTable();
        TrainingDataTable f0 = ts.get(0);
        r.names = f0.names;
        r.featureSettings = f0.featureSettings;
        r.dimensions = f0.dimensions;
        r.distance = f0.distance;
        r.maxDistance = f0.maxDistance;
        r.maxGapDistance = f0.maxGapDistance;
        r.maxGap = f0.maxGap;
        r.description = ts.stream().map(t -> t.description).collect(Collectors.joining("; "));
        List<Float> PD = new ArrayList<>(), ND = new ArrayList<>(), LD = new ArrayList<>();
        List<Byte> GAP = new ArrayList<>();
        List<Boolean> LY = new ArrayList<>();
        List<float[]> F = new ArrayList<>();
        List<Boolean> Y = new ArrayList<>();
        List<Integer> G = new ArrayList<>(), DS = new ArrayList<>(), src = new ArrayList<>(), tgt = new ArrayList<>();
        List<String> dn = new ArrayList<>();
        int gOff = 0;
        for (TrainingDataTable t : ts) {
            int[] idx = Arrays.stream(r.names).mapToInt(t::indexOf).toArray();
            if (Arrays.stream(idx).anyMatch(i -> i < 0)) throw new IllegalArgumentException("merge: missing features");
            int off = F.size(), dOff = dn.size();
            if (t.datasetNames != null) dn.addAll(Arrays.asList(t.datasetNames));
            else dn.add("table " + ts.indexOf(t));
            int maxG = 0;
            for (int i = 0; i < t.features.length; ++i) {
                float[] x = new float[idx.length];
                for (int k = 0; k < idx.length; ++k) x[k] = t.features[i][idx[k]];
                F.add(x);
                Y.add(t.curated[i]);
                PD.add(i < t.previousDistance.length ? t.previousDistance[i] : Float.POSITIVE_INFINITY);
                ND.add(i < t.nextDistance.length ? t.nextDistance[i] : Float.POSITIVE_INFINITY);
                int g = t.group == null ? -1 : t.group[i];
                G.add(g < 0 ? -1 : g + gOff);
                maxG = Math.max(maxG, g + 1);
                DS.add(dOff + (t.dataset == null ? 0 : t.dataset[i]));
            }
            gOff += maxG;
            for (int l = 0; l < t.source.length; ++l) {
                src.add(t.source[l] + off);
                tgt.add(t.target[l] + off);
                LD.add(t.linkDistance[l]);
                GAP.add(t.gap[l]);
                LY.add(t.curatedLink[l]);
            }
        }
        int n = F.size();
        r.features = F.toArray(new float[0][]);
        r.curated = new boolean[n];
        r.group = new int[n];
        r.dataset = new byte[n];
        for (int i = 0; i < n; ++i) {
            r.curated[i] = Y.get(i);
            r.group[i] = G.get(i);
            r.dataset[i] = (byte) (int) DS.get(i);
        }
        r.datasetNames = dn.toArray(new String[0]);
        r.source = src.stream().mapToInt(Integer::intValue).toArray();
        r.target = tgt.stream().mapToInt(Integer::intValue).toArray();
        r.previousDistance = new float[n];
        r.nextDistance = new float[n];
        for (int i = 0; i < n; ++i) {r.previousDistance[i] = PD.get(i); r.nextDistance[i] = ND.get(i);}
        int nl = r.source.length;
        r.linkDistance = new float[nl];
        r.gap = new byte[nl];
        r.curatedLink = new boolean[nl];
        for (int l = 0; l < nl; ++l) {r.linkDistance[l] = LD.get(l); r.gap[l] = GAP.get(l); r.curatedLink[l] = LY.get(l);}
        return r;
    }

    @Test
    public void study() throws Exception {
        org.junit.Assume.assumeTrue(Boolean.getBoolean("ilp.study"));
        String path = System.getProperty("ilp.study.dataset");
        TrainingDataTable t;
        if (path != null) {
            List<TrainingDataTable> ts = new ArrayList<>();
            for (String f : path.split(",")) try (InputStream is = new FileInputStream(f)) {
                ts.add(TrainingDataTable.read(is));
            }
            t = merge(ts);
        } else try (InputStream is = GenericTracker.class.getResourceAsStream("nested_spot_tracker/default_dataset.bin.gz")) {
            t = TrainingDataTable.read(is);
        }
        long pos = 0;
        for (boolean b : t.curated) if (b) ++pos;
        System.out.println("STUDY dataset: " + t.features.length + " spots (" + pos + " curated), " + t.names.length + " stored features" + (t.datasetNames == null ? "" : ", datasets " + Arrays.toString(t.datasetNames)));
        if (t.dataset != null && t.datasetNames != null) for (int d = 0; d < t.datasetNames.length; ++d) {
            final int dd = d;
            System.out.println("STUDY   " + t.datasetNames[d] + ": " + IntStream.range(0, t.features.length).filter(i -> t.dataset[i] == dd).count() + " spots, " + IntStream.range(0, t.features.length).filter(i -> t.dataset[i] == dd && t.curated[i]).count() + " curated");
        }
        int[] fold = folds(t);
        double[] scales = {1, 1.5, 2, 2.5, 3, 3.5, 4};
        if (System.getProperty("ilp.study.scales") != null) scales = Arrays.stream(System.getProperty("ilp.study.scales").split(",")).mapToDouble(Double::parseDouble).toArray();
        TRANSFORM G = TRANSFORM.GAUSSIAN, L = TRANSFORM.LAPLACIAN, SI = TRANSFORM.HESSIAN_SHAPE_INDEX, RS = TRANSFORM.RADIAL_SYMMETRY, E = TRANSFORM.HESSIAN_EIGENVALUES, P = TRANSFORM.HESSIAN_PRODUCT, R = TRANSFORM.HESSIAN_RATIO;
        LinkedHashMap<String, String[]> sets = new LinkedHashMap<>();
        sets.put("G L (previous default: no slog G, no sq size)", names(new TRANSFORM[]{G, L}, true, false, scales));
        sets.put("G L (no scale-space)", names(new TRANSFORM[]{G, L}, false, scales));
        sets.put("G L (default)", names(new TRANSFORM[]{G, L}, true, scales));
        sets.put("G L SI", names(new TRANSFORM[]{G, L, SI}, true, scales));
        sets.put("G Hs Hw", names(new TRANSFORM[]{G, E}, true, scales));
        sets.put("G Hs Hw (no scale-space)", names(new TRANSFORM[]{G, E}, false, scales));
        sets.put("G L Hs Hw", names(new TRANSFORM[]{G, L, E}, true, scales));
        sets.put("G Hs Hw product", names(new TRANSFORM[]{G, E, P}, true, scales));
        sets.put("G Hs Hw ratio", names(new TRANSFORM[]{G, E, R}, true, scales));
        sets.put("G Hs Hw product ratio", names(new TRANSFORM[]{G, E, P, R}, true, scales));
        sets.put("G L SI RS", names(new TRANSFORM[]{G, L, SI, RS}, true, scales));
        sets.put("G Hs Hw RS", names(new TRANSFORM[]{G, E, RS}, true, scales));
        sets.put("G Hs Hw product ratio RS", names(new TRANSFORM[]{G, E, P, R, RS}, true, scales));
        sets.put("all", names(TRANSFORM.values(), true, scales));
        String parts = System.getProperty("ilp.study.parts", "sets,candidates");
        Result ref = null;
        Map<String, Result> res = new LinkedHashMap<>();
        if (parts.contains("sets")) {
        for (Map.Entry<String, String[]> e : sets.entrySet()) {
            List<String> missing = t.missing(e.getValue());
            if (!missing.isEmpty()) {
                System.out.println("STUDY " + e.getKey() + ": not in the dataset: " + missing);
                continue;
            }
            Result r = cv(t, e.getValue(), fold);
            res.put(e.getKey(), r);
            print(e.getKey(), e.getValue(), r, ref);
            if (e.getKey().equals("G L (default)")) ref = r; // differences relative to the default settings
        }
        // how the model uses the hessian inputs
        for (String k : new String[]{"G L (default)", "G Hs Hw product ratio", "all"}) if (res.containsKey(k)) coefficients(t, k, sets.get(k));
        // drop-one-family ablations from the full set
        String[] all = sets.get("all");
        Result rAll = res.get("all");
        if (rAll != null) {
            for (String fam : Arrays.stream(all).map(SpotFeatureStudy::family).distinct().collect(Collectors.toList())) {
                String[] sub = Arrays.stream(all).filter(n -> !family(n).equals(fam)).toArray(String[]::new);
                print("all without " + fam, sub, cv(t, sub, fold), rAll);
            }
        }
        }
        if (parts.contains("proposal")) { // candidate default sets
            Map<String, String[]> PS = new LinkedHashMap<>();
            java.util.function.Function<double[], String[]> base = sc -> names(new TRANSFORM[]{G, E, R}, true, false, sc);
            java.util.function.Function<double[], List<String>> slogG = sc -> Arrays.stream(new String[]{"", " median", " max"}).map(st -> SpotFeatures.op(SpotFeatures.OP.slog, SpotFeatures.scaleSpaceMax("G" + st, sc))).collect(Collectors.toList());
            String sqSize = SpotFeatures.op(SpotFeatures.OP.sq, SpotFeatures.LOG_SIZE);
            java.util.function.Function<double[], List<String>> slogL = sc -> Collections.singletonList(SpotFeatures.op(SpotFeatures.OP.slog, SpotFeatures.scaleSpaceMax("L", sc)));
            double[] s13 = {1, 1.5, 2, 2.5, 3}, s125 = {1, 1.5, 2, 2.5};
            PS.put("P0 G Hs Hw ratio", base.apply(scales));
            PS.put("P1 P0 + slog G ss max", concat(base.apply(scales), slogG.apply(scales)));
            List<String> p2 = new ArrayList<>(slogG.apply(scales)); p2.add(sqSize);
            PS.put("P2 P1 + sq(log size)", concat(base.apply(scales), p2));
            List<String> p3 = new ArrayList<>(p2); p3.addAll(slogL.apply(scales));
            PS.put("P3 P2 + slog L ss max (center)", concat(base.apply(scales), p3));
            PS.put("P4 P2 + RS", concat(names(new TRANSFORM[]{G, E, R, RS}, true, false, scales), p2));
            PS.put("P5 P2 + product", concat(names(new TRANSFORM[]{G, E, P, R}, true, false, scales), p2));
            String[] p6 = Arrays.stream(concat(base.apply(scales), p2)).filter(n -> !(n.startsWith("G") && n.contains(SpotFeatures.SCALE_SPACE_MAX))).toArray(String[]::new);
            PS.put("P6 P2, raw G ss max removed (slog only)", p6);
            List<String> p7 = new ArrayList<>(slogG.apply(s13)); p7.add(sqSize);
            PS.put("P7 P2 scales 1..3", concat(base.apply(s13), p7));
            List<String> p8 = new ArrayList<>(slogG.apply(s125)); p8.add(sqSize);
            PS.put("P8 P2 scales 1..2.5", concat(base.apply(s125), p8));
            List<String> p9 = new ArrayList<>(p2); p9.addAll(slogL.apply(scales));
            PS.put("P9 G L + slog G ss max + sq(log size) + slog L", concat(names(new TRANSFORM[]{G, L}, true, false, scales), p9));
            PS.put("P10 G L + slog G ss max + sq(log size)", concat(names(new TRANSFORM[]{G, L}, true, false, scales), p2));
            PS.put("P11 G L SI + slog G ss max + sq(log size)", concat(names(new TRANSFORM[]{G, L, SI}, true, false, scales), p2));
            Result r0 = null;
            for (Map.Entry<String, String[]> e : PS.entrySet()) {
                List<String> missing = t.missing(e.getValue());
                if (!missing.isEmpty()) {
                    System.out.println("STUDY " + e.getKey() + ": not in the dataset: " + missing);
                    continue;
                }
                Result r = cv(t, e.getValue(), fold);
                print(e.getKey(), e.getValue(), r, r0);
                if (r0 == null) r0 = r;
            }
            String[] best = PS.get("P2 P1 + sq(log size)");
            foldStability(t, "P2", best, fold, null);
        }
        if (parts.contains("candidates")) {
            LinkedHashMap<String, List<String>> cand = candidates(t, scales);
            for (Iterator<Map.Entry<String, List<String>>> it = cand.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, List<String>> e = it.next();
                List<String> missing = t.missing(e.getValue().toArray(new String[0]));
                if (!missing.isEmpty()) {
                    System.out.println("STUDY candidate " + e.getKey() + ": not in the dataset: " + missing);
                    it.remove();
                }
            }
            for (String n : cand.values().stream().flatMap(List::stream).collect(Collectors.toList())) printQuantiles(t, n);
            for (String b : System.getProperty("ilp.study.bases", "G L (default),G L SI RS").split(",")) {
                String[] base = sets.get(b);
                if (base == null || !t.missing(base).isEmpty()) continue;
                candidateStudy(t, b, base, cand, fold);
            }
        }
    }
}
