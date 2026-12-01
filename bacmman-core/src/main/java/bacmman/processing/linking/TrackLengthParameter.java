package bacmman.processing.linking;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.SegmentedObject;
import bacmman.data_structure.SegmentedObjectEditor;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Expected track length of a linking algorithm: soft cost on the length of tracks, from a distribution of lengths (see {@link TrackLengthDistribution}).
 * The distribution (mean and standard deviations) can be fitted on curated tracks (see {@link #fit}); whether it was fitted is an internal value (not shown)
 */
public class TrackLengthParameter extends ContainerParameterImpl<TrackLengthParameter> {
    public enum DISTRIBUTION {NONE, GAUSSIAN, LOG_NORMAL, GAMMA, SPLIT_GAUSSIAN}
    static final String TRACK_DEF = "<br />A track is a sequence of linked objects without division (split) or fusion (merge): a dividing cell ends its track and each daughter starts a new one";
    final EnumChoiceParameter<DISTRIBUTION> distribution = new EnumChoiceParameter<>("Distribution", DISTRIBUTION.values(), DISTRIBUTION.NONE).setHint("Shape of the distribution of the track lengths. Tracks whose length is far from the typical length are penalized: a track much longer than expected is likely two tracks wrongly joined, a much shorter one is likely a fragment of a longer track.<ul><li>NONE: no cost on the track length</li><li>GAUSSIAN: symmetric</li><li>SPLIT_GAUSSIAN: tolerance set separately for tracks shorter and longer than the mean</li><li>LOG_NORMAL, GAMMA: long tracks are less penalized than short ones, e.g. cell-cycle durations</li></ul>Technical: a track of length L costs weight × (-log p(L) + log p(most likely length)), p being the chosen distribution. Tracks that start at a start border or end at an end border (see <em>Length Borders</em>) are only penalized for being too long" + TRACK_DEF);
    final BoundedNumberParameter mean = new BoundedNumberParameter("Mean Length", 1, 20, 1, null).setEmphasized(true).setHint("Typical track length, in frames (e.g. the duration of the cell cycle for objects inside cells). Can be fitted on curated tracks (right-click, or Parameter Tuning tab).<br />Technical: scale of the track-length cost: the standard deviations are relative to the mean, so the other parameters remain valid when the mean is changed, e.g. for another acquisition frequency");
    final BoundedNumberParameter sd = new BoundedNumberParameter("Relative Standard Deviation", 3, 0.4, 0.01, null).setHint("How much the track lengths vary around the mean, as a fraction of the mean (e.g. 0.4 with a mean of 20 frames: most tracks between 12 and 28 frames). Larger values: more tolerant. SPLIT_GAUSSIAN: tolerance for tracks longer than the mean.<br />Technical: coefficient of variation (standard deviation / mean)");
    final BoundedNumberParameter sdShort = new BoundedNumberParameter("Short-Side Relative Standard Deviation", 3, 0.4, 0.01, null).setHint("Tolerance for tracks shorter than the mean, as a fraction of the mean. Larger values: short tracks are less penalized.<br />Technical: standard deviation below the mean / mean");
    final BoundedNumberParameter weight = new BoundedNumberParameter("Weight", 3, 1, 0, null).setHint("Strength of the track-length cost compared to the other costs. Higher values: track lengths closer to the expected length (more splitting of long tracks, fewer short fragments); 0: no effect.<br />Technical: unit: cost of a link at the distance scale (or start + end costs, see <em>Weight Relative to Start / End Costs</em>)");
    final BoundedNumberParameter maxCost = new BoundedNumberParameter("Max. Cost", 3, 10, 0, null).setHint("Limit of the penalty of a single track, so that a very unusual track is not forbidden.<br />Technical: the track-length cost of a track is capped to this value (in units of the start + end costs if <em>Weight Relative to Start / End Costs</em> is set)");
    final BooleanParameter relative = new BooleanParameter("Weight Relative to Start / End Costs", false).setHint("If set, the strength of the cost does not depend on the track start / end costs: with a weight larger than 1, a track twice as long as the most likely length is split near its middle, whatever the start and end costs.<br />Technical: the weight (and the max. cost) are in units of the start + end costs: a track of twice the most likely length costs weight × (start cost + end cost) more than two tracks of the most likely length. If not set, the weight is in units of the distance cost: high start / end costs can then prevent long tracks from being split");
    final ConditionalParameter<DISTRIBUTION> cond = new ConditionalParameter<>(distribution)
            .setActionParameters(DISTRIBUTION.GAUSSIAN, mean, sd, weight, relative, maxCost)
            .setActionParameters(DISTRIBUTION.LOG_NORMAL, mean, sd, weight, relative, maxCost)
            .setActionParameters(DISTRIBUTION.GAMMA, mean, sd, weight, relative, maxCost)
            .setActionParameters(DISTRIBUTION.SPLIT_GAUSSIAN, mean, sdShort, sd, weight, relative, maxCost);
    /** description of the fit (empty: not fitted) */
    String fitted = "";

    public TrackLengthParameter() {
        this("Expected Track Length");
    }

    public TrackLengthParameter(String name) {
        super(name);
        children = Collections.singletonList(cond);
        initChildList();
        setHint("Soft cost on the length of the tracks: favors tracks whose length is close to a typical length (e.g. the cell-cycle duration). Useful when tracks are wrongly joined or fragmented. The mean and standard deviation can be fitted on curated tracks: right-click on this parameter, or in the Parameter Tuning tab (the distribution is fitted before the other parameters are optimized)." + TRACK_DEF + "<br />Technical: fitted on the complete curated tracks (tracks that do not touch the first or last curated frame), whose lengths are slightly biased toward short tracks when the curated time window is not much longer than the mean length");
    }

    @Override
    protected void initChildList() {
        super.initChildren(children);
    }

    public DISTRIBUTION getDistribution() {
        return distribution.getSelectedEnum();
    }

    public TrackLengthParameter setDistribution(DISTRIBUTION d) {
        distribution.setSelectedEnum(d);
        return this;
    }

    public boolean isActive() {
        return !DISTRIBUTION.NONE.equals(getDistribution()) && weight.getDoubleValue() > 0;
    }

    public double getMean() {
        return mean.getDoubleValue();
    }

    public double getRelativeSD() {
        return sd.getDoubleValue();
    }

    public double getWeight() {
        return weight.getDoubleValue();
    }

    public double getMaxCost() {
        return maxCost.getDoubleValue();
    }

    public boolean isWeightRelative() {
        return relative.getSelected();
    }

    public TrackLengthParameter setWeight(double weight, boolean relative, double maxCost) {
        this.weight.setValue(weight);
        this.relative.setSelected(relative);
        this.maxCost.setValue(maxCost);
        return this;
    }

    public TrackLengthParameter setDistribution(DISTRIBUTION d, double mean, double relativeSD, double relativeSDShort) {
        distribution.setSelectedEnum(d);
        this.mean.setValue(mean);
        sd.setValue(relativeSD);
        sdShort.setValue(relativeSDShort);
        return this;
    }

    /** parameters that can be optimized (mean, relative standard deviation, weight) */
    public BoundedNumberParameter[] tunableParameters() {
        return new BoundedNumberParameter[]{mean, sd, weight};
    }

    /**
     * @param maxLength maximal track length (0: from the distribution)
     * @return the distribution, null if none
     */
    public TrackLengthDistribution getTrackLengthDistribution(int maxLength) {
        double m = mean.getDoubleValue(), s = sd.getDoubleValue() * m;
        int maxL = maxLength > 0 ? maxLength : (int) Math.ceil(m + 10 * s);
        switch (getDistribution()) {
            case GAUSSIAN: return TrackLengthDistribution.gaussian(m, s, maxL);
            case LOG_NORMAL: return TrackLengthDistribution.logNormal(m, s, maxL);
            case GAMMA: return TrackLengthDistribution.gamma(m, s, maxL);
            case SPLIT_GAUSSIAN: return TrackLengthDistribution.splitGaussian(m, sdShort.getDoubleValue() * m, s, maxL);
            default: return null;
        }
    }

    /** @return null if the distribution was fitted on curated tracks (with the current values), otherwise why it is not */
    public String getFitStatus() {
        if (fitted.isEmpty()) return "not fitted on curated tracks (values set by hand)";
        return fitted.equals(describe()) ? null : "modified since it was fitted on curated tracks";
    }

    String describe() {
        return getDistribution() + String.format(Locale.US, " mean=%.1f sd=%.3f", mean.getDoubleValue(), sd.getDoubleValue()) + (DISTRIBUTION.SPLIT_GAUSSIAN.equals(getDistribution()) ? String.format(Locale.US, " short sd=%.3f", sdShort.getDoubleValue()) : ""); // values of the current distribution only (the others are not stored)
    }

    /** a track of the curated data: length (frames) and whether it is complete (its start and its end were observed) */
    public static class Sample {
        public final int length;
        public final boolean complete;
        public Sample(int length, boolean complete) {
            this.length = length;
            this.complete = complete;
        }
    }

    /**
     * Tracks of curated objects (a track: sequence of objects linked without division nor fusion)
     * @param objectsByFrame curated objects (with their track links) by frame
     * @return length of each track; a track is complete if it does not touch the first or last frame of the curated objects, and if its first (last) object has a previous (next) object or none at all (it is not a track cut by the limits of the curated data)
     */
    public static List<Sample> samples(Map<Integer, List<SegmentedObject>> objectsByFrame) {
        List<Sample> res = new ArrayList<>();
        if (objectsByFrame.isEmpty()) return res;
        int minF = Collections.min(objectsByFrame.keySet()), maxF = Collections.max(objectsByFrame.keySet());
        Set<SegmentedObject> all = objectsByFrame.values().stream().flatMap(List::stream).collect(Collectors.toSet());
        for (SegmentedObject o : all) {
            List<SegmentedObject> prev = SegmentedObjectEditor.getPrevious(o).collect(Collectors.toList());
            boolean start = prev.size() != 1 || SegmentedObjectEditor.getNext(prev.get(0)).count() != 1;
            if (!start) continue;
            SegmentedObject last = o;
            while (true) {
                List<SegmentedObject> next = SegmentedObjectEditor.getNext(last).collect(Collectors.toList());
                if (next.size() != 1 || SegmentedObjectEditor.getPrevious(next.get(0)).count() != 1) break;
                last = next.get(0);
            }
            boolean complete = o.getFrame() > minF && last.getFrame() < maxF
                    && prev.stream().allMatch(all::contains) && SegmentedObjectEditor.getNext(last).allMatch(all::contains);
            res.add(new Sample(last.getFrame() - o.getFrame() + 1, complete));
        }
        return res;
    }

    /**
     * Fits the mean and the relative standard deviation(s) of the distribution on the complete tracks of {@param samples} (method of moments; SPLIT_GAUSSIAN: standard deviations below and above the mean). The distribution GAUSSIAN is chosen if it is NONE
     * @return description of the fit
     * @throws IllegalArgumentException if there are less than 5 complete tracks
     */
    public String fit(List<Sample> samples) {
        double[] l = samples.stream().filter(s -> s.complete).mapToDouble(s -> s.length).toArray();
        if (l.length < 5) throw new IllegalArgumentException("Track length: " + l.length + " complete curated tracks (of " + samples.size() + "): at least 5 are needed. Curate longer time windows");
        double m = Arrays.stream(l).average().getAsDouble();
        double v = Arrays.stream(l).map(x -> (x - m) * (x - m)).sum() / Math.max(1, l.length - 1);
        double vLow = semiVariance(l, m, true), vHigh = semiVariance(l, m, false);
        if (DISTRIBUTION.NONE.equals(getDistribution())) distribution.setSelectedEnum(DISTRIBUTION.GAUSSIAN);
        boolean split = DISTRIBUTION.SPLIT_GAUSSIAN.equals(getDistribution());
        double rel = Math.max(0.01, Math.sqrt(split ? vHigh : v) / m), relShort = Math.max(0.01, Math.sqrt(split ? vLow : v) / m);
        mean.setValue(Math.max(1, Math.round(m * 10) / 10.));
        sd.setValue(Math.round(rel * 1000) / 1000.);
        sdShort.setValue(Math.round(relShort * 1000) / 1000.);
        fitted = describe();
        return String.format(Locale.US, "%d complete tracks (of %d): mean length %.1f frames, relative standard deviation %.3f%s", l.length, samples.size(), mean.getDoubleValue(), sd.getDoubleValue(), split ? String.format(Locale.US, " (short side %.3f)", sdShort.getDoubleValue()) : "");
    }

    static double semiVariance(double[] l, double m, boolean below) {
        double s = 0;
        int n = 0;
        for (double x : l) if (below ? x < m : x >= m) {
            s += (x - m) * (x - m);
            ++n;
        }
        return n == 0 ? 0 : s / n;
    }

    @Override
    public void setContentFrom(Parameter other) {
        super.setContentFrom(other);
        if (other instanceof TrackLengthParameter) fitted = ((TrackLengthParameter) other).fitted;
    }

    @Override
    public boolean sameContent(Parameter other) {
        return super.sameContent(other) && other instanceof TrackLengthParameter && fitted.equals(((TrackLengthParameter) other).fitted);
    }

    @Override
    public TrackLengthParameter duplicate() {
        TrackLengthParameter res = new TrackLengthParameter(name);
        res.setContentFrom(this);
        transferStateArguments(this, res);
        return res;
    }

    @Override
    public Object toJSONEntry() {
        JSONObject res = new JSONObject();
        res.put("distribution", cond.toJSONEntry());
        res.put("fitted", fitted);
        return res;
    }

    @Override
    public void initFromJSONEntry(Object jsonEntry) {
        if (!(jsonEntry instanceof JSONObject)) return;
        JSONObject o = (JSONObject) jsonEntry;
        if (o.get("distribution") != null) cond.initFromJSONEntry(o.get("distribution"));
        fitted = o.get("fitted") == null ? "" : o.get("fitted").toString();
    }
}
