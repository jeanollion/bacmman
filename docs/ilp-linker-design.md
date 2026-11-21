# ILP Linker — design

Status: design agreed, implementation not started. Branch: `dev-ILPLinker` (from `dev`).
The former `dev-ILPTracking` branch is abandoned (its model is infeasible: see "Lessons from dev-ILPTracking").

## Goals

- Link the whole graph of segmented objects at once (global optimisation), instead of frame-to-frame then segments (LAP).
- Extensible constraints and costs.
- Track length: soft cost (target distribution) and hard min/max.
- Permissive (sensitive) segmentation + selection by the tracker using object quality, so that specificity is recovered by tracking.
- Same usage as `LAPLinker` in `NestedSpotTracker` (custom distance), and usable from `DiSTNet2D` (with its link-multiplicity probabilities and split/merge post-processing).
- Parameters tunable by hand (user-friendly units) and learnable / estimable from curated data, through an interface reusable by other plugins (LAP tracker, `SpotSegmenter`, …).
- Scale target: ~5M objects over 1000 frames (dense 2D), several hours acceptable.

## Reference: motile (Malin-Mayor, Lambert et al.)

Candidate graph (nodes = detections, edges = candidate links, any frame gap); binary selection variables for nodes and edges;
derived event indicators (appear, disappear, split, merge, continuation, split/merge edge, split/merge pairs) coupled by tight linear constraints (no big-M);
linear costs `weight × feature + constant` per variable class; constraints `MaxParents`, `MaxChildren`, `ExclusiveNodes`, `Pin`, expressions;
solved with SCIP or Gurobi (Gurobi ≈ 20× faster on 25k nodes / 253k edges); weights learnable (SSVM, SVM, MLP, grid search: similar results).
Not in motile: track length, track-level rules, block-wise solving (future work).

## Architecture

- **`bacmman-core`** (no new dependency)
  - `Linker` plugin interface: add objects, solve, write links into an `ObjectGraph<S>` (so `setTrackLinks` works as after `LAPLinker`).
  - `TrackingProblem<S extends GraphObject<S>>`: objects, cost function `(S, S, gap) → cost or +∞` (as `squareDistanceTo` today), candidate link generation, node quality, optional providers (see below), enabled constraints.
  - `LAPLinkerPlugin`: wrapper around the existing `LAPLinker` (ignores what it cannot do).
  - `ObjectGraphComparison` engine (see "Comparing object graphs").
  - Parameter estimation / learning interfaces (see "Parameter learning").
- **New module `bacmman-ilp`** (depends on `ortools-java`): `ILPLinker` (CP-SAT backend; MPSolver/Gurobi backend possible later).
- Trackers choose the solver with a `PluginParameter<Linker>`; no compile-time dependency on `bacmman-ilp`.

## Model

Data-structure limits (bacmman): split and merge only between successive frames; no many-to-many links; gaps only on continuation links.
A track = one track head: no split or merge inside, gaps allowed.

Variables (motile formulation): `x_v`, `x_e`; continuation `c_e = x_e ∧ ¬split(src) ∧ ¬merge(tgt)`;
track start at v = `x_v − Σ_in c_e`; track end at v = `x_v − Σ_out c_e`; split / merge indicators; optional per-pair split/merge indicators.

Costs (each = learnable weight × feature):
- link cost from the cost function (+ per-gap penalty);
- quality: hard minimum (objects removed before solving) + soft node cost;
- track start / end / split / merge costs; optional extra cost per child beyond 2 (cells);
- **optional** event probabilities: only when the problem has a provider (e.g. DiSTNet2D link multiplicity: none / one at gap g / several, backward and forward). Cost `−w·log p` on the matching indicator (none backward = start, several backward = merge, one at gap g = Σ continuation edges of gap g). Without a provider these terms do not exist.

### Track length

- Age `a_v` (frames since track start, gaps included): `a_v = 0` at a track start; continuation `u→v` ⇒ `a_v = a_u + gap` (conditional constraint, no big-M); hard max = upper bound of `a_v`; hard min: track end at v ⇒ `a_v ≥ Lmin − 1`.
- Soft cost paid at each track end: `cost(L) = −log p(L) + log p(mode)` (≥ 0, 0 at the most likely length). A 40-frame track pays cost(40); two 20-frame tracks pay 0 + 0 + cut cost.
- **Border tracks** (asymmetric): border defined relative to a border-reference parent object class (parameter; default parent / segmentation parent): an object is a start border if that parent has no previous object, an end border if it has no next object. Start-border tracks: no too-short penalty, no hard min; same for end-border tracks; too-long penalty and hard max always apply.

### Track-level quality rules

Propagated per-object state along continuation links: "has seen a high-quality object" flag (required at track end), or counter ("at least N"); running quality sum (minimum mean quality); "low-quality track start followed by a gap" forbidden (and symmetric at the end).

### Pinning (option)

When re-tracking a partly curated parent track, links marked `EDITED_LINK_PREV` / `EDITED_LINK_NEXT` are fixed.

### Segmentation alternatives (generated on demand)

Replaces DiSTNet2D `SOLVE_SPLIT_MERGE` and `SOLVE_SUCCESSIVE_DIVISIONS` (`mergeContact` stays post-processing).

1. Solve with the base segmentation; merges/splits allowed with costs.
2. For each merge/split in the solution (or above a cost threshold), ask the segmenter's `HypothesisGenerator`: `split(object) → parts`, `merge(objects) → region or null`; each alternative comes **with a cost given by the segmenter** (e.g. EDM interface value, merge criterion), with its own learnable weight.
3. Add alternatives to the graph with conflict constraints (overlapping objects cannot both be selected); their candidate links come from the same cost function (DiSTNet2D: displacement and link probabilities averaged over the new region from the per-pixel predictions).
4. Re-solve the window with the previous solution as hint; repeat until no new alternative (max iterations).
5. Create only the selected new objects (`SegmentedObjectFactory`); alternatives are `Region`s inside the graph until then.

Later: generate alternatives upfront (e.g. merges rejected by a small margin by region merging).

## Scaling

1. Connected components (exact).
2. Time windows (~3× expected track length) with overlap; previous decisions pinned; age and quality state carried over. Track still running at a window edge = border track.
3. Spatial tiles with margins for dense 2D data, solved in alternating order with margins pinned, in parallel.
DiSTNet2D predictions are kept disk-backed for the whole parent track during tracking (confirmed).

## Comparing object graphs

Built from `plugins/plugins/measurements/SegmentationAndTrackingMetrics` (not the legacy one): extract its matching graph and error counting into a core engine `ObjectGraphComparison`; the measurement becomes a thin wrapper; the learner's evaluators use the same engine.

- Inputs: two sets of objects per frame, from any source (e.g. curated dataset vs `Optimization` run).
- Matching (`ObjectMatcher`), distance type chosen: overlap (existing modes: absolute, proportion, both), border to border, centre to centre; one-to-one assignment for distance modes; **separate matching-distance parameter**, default estimated from the curated objects (e.g. median spot radius).
- Errors: FP, FN, over-/under-segmentation (intra / inter), Jaccard; wrong / missing links excluding errors caused only by segmentation; link type (continuation vs division / merge); fully correct tracks; division tolerance ±k frames.
- To add: links across gaps (today only t−1 → t), merge links, single weighted score (CTC weights: NS 5, FN 10, FP 1, delete edge 1, add edge 1.5, change edge type 1) and TRA = 1 − AOGM / AOGM₀.
- Segmentation-only score when links are absent.
- Errors written as measurements and exportable as Selections for review.

## Parameter learning (generic)

- `TunableParameter`: reference to a parameter in a configuration tree (`ParameterUtils.getPath`), range, scale (linear/log), type (number, integer, boolean, choice).
- `EstimableParameter`: a parameter estimates its value from a reference object graph, using the method's own functions. From ground truth alone: max linking distance (high quantile × margin), gap penalty (distance vs gap), max gap, track-length distribution (Kaplan–Meier, border tracks censored), start/end/division costs (−log rates). With permissive candidates (unmatched = negatives): quality threshold, `SpotSegmenter` thresholds (ROC).
- `Evaluator` plugins (tracking, segmentation) on a curated selection: `prepare` caches expensive work (images, predictions, candidate graph), `evaluate(configuration)` returns the comparison score.
- `ParameterLearner` plugins: grid / random search, CMA-ES / Nelder–Mead (any method); for `LinearCostModel` methods (ILP): logistic regression, later structured SVM; distributions estimated from statistics or entered by hand.
- Trials run as `Optimization` runs (separate folders: curated data never overwritten); best values written back into the normal parameters. Missing curated links in the candidate graph are reported.
- Entry points: GUI (next to Optimization) and headless task.

## Datasets and computing

Computations run on `jollionA6` (ssh, 16 cores, 125 GB, A6000); code in `~/Dev`, data in `/storage/Images`.

| Dataset | Object class | Scope |
|---|---|---|
| `Muse/SpotTrainingSet/long/fluo151127v1-22082017corr` | Spots | selection `curated_bacteria` |
| `Muse/SpotTrainingSet/long/fluo160428` | Spots | selection `curated_bacteria` |
| `Muse/SpotTrainingSet/short/63ME121R-221208` | Spots | whole dataset |
| `Silberzan/CuratedNuclei2` | Nuclei | last 2 positions (`…cropx32y256f300`, `New-04_sub10_00`) |
| big dense uncurated dataset (~5M objects) | — | to be provided |

## Benchmarks of the compact model (step 3, synthetic, jollionA6 CPU)

Base model (selection, gaps, links, start/end; no track-level terms): 1,600 objects / 14,000 candidate links (10 close tracks × 160 frames) in 0.6 s, proven optimal.

Track length with age states (`ILPSolver.addTrackLengthStates`), Gaussian expected length 20 ± 3:
- one isolated track: LP bound exact at the root once the LP is complete from the start (`linearization_level 2`, `add_lp_constraints_lazily false`); 40 / 80 / 160 objects in 0.9 / 2.1 / 5.3 s, time spent in presolve and model loading.
- 3 close tracks (links between tracks possible) × 40 frames = 120 objects: 55 s (1 worker), 70 s (8 workers) to prove optimality. A hard maximum alone: 18 s. With a 10 s limit (8 workers) solutions are far from optimal (3×40: −128 vs −141; 10×40: −116 vs ≈ −470); with 2 s, no solution.
- Cause: when tracks can exchange links, the linear relaxation mixes "young" and "old" tracks fractionally, so the bound is weak and the search explodes. The previous formulation (integer age + element table) was worse (> 10 min for one track of 40 frames).

Conclusion: the compact model is kept for problems without track-level terms (fast, exact) and for small unambiguous components. Track-level terms need a formulation where a track is a variable: see "Proposed: column generation".

## Proposed: column generation for track-level terms

A track (no split or merge inside, gaps allowed) becomes a column whose cost is computed exactly: links, object rewards, length cost (with border asymmetry), event probabilities of its continuation links. Hard rules (min/max length, high-quality count, mean quality, low-quality extremities with gap) are simply which tracks may be generated.
- Master (per component / window): choose tracks (each object in at most one track) plus split/merge links between track ends and track starts, track start / end costs, split / merge costs.
- Pricing: shortest path over (object, age[, rule state]) in the DAG of candidate continuation links with reduced costs, all starts at once: O(links × ages) per round.
- Price-and-branch: solve the linear master with GLOP until no negative-reduced-cost track exists, then the integer master over the generated tracks with CP-SAT (warm-started with the compact base solution).
- The linear relaxation of a track formulation cannot mix ages within a track, so it is much tighter than the age-state model.

## Real data: Silberzan/NucActin (last position, Nuclei, uncurated: stored links from DiSTNet2D)

1.84M nuclei, 721 frames, ~2,550 per frame. Stored links: median displacement 0 px, q99.9 ≈ 4–6 px, max 73 px (most cells barely move, some move fast; faster in other conditions). Divisions: mother–daughter distance 9–17 px.

| max distance | frames | candidate links / object | compact time |
|---|---|---|---|
| 5–6 px (q99.9 × 1.2) | 0–720 (1.84M objects) | ≈ 1.0 | 36 s, 9.6 GB, TRA 0.9998 vs stored |
| 15 / 25 px | 0–49 | 1.04 / 1.11 | 3 s |
| 50 px | 0–49 | 2.5 (3 large components) | 24 s |
| 75 px | 0–49 | — | > 28 min (killed) |

LAP (6 px, frames 0–99): 84 s vs 5.6 s compact; it over-detects divisions (78 vs 21 stored). Column generation without track-level terms had a large per-component overhead (1,099 s): it now returns the compact solution directly in that case.
Divisions need a split/merge distance larger than the motion (`LinkingProblem.setSplitMergeDistance`: pairs between the two distances can only be split / merge links) and tuned costs.

## Exact LP presolve of the compact model (no track-level terms)

CP-SAT alone cannot prove optimality even on ~95-object ambiguous problems (60 s, its own bound stays far from the optimum), while the linear relaxation (GLOP) is tight: its bound equals the optimum, and its solution is usually integral.
`ILPSolver.solveWithReducedCostFixing` (components ≥ 30 objects):
1. Relaxation with GLOP (costs rounded as in CP-SAT, so that bounds are exact): bound LB and reduced cost rc_e of each link.
2. Phase 1: keep links with x_e > 0 or rc_e ≤ 0.5; split into connected parts. A part where the relaxation is integral is optimal as is. Other parts: CP-SAT for 2 s with the part's relaxation bound as a constraint on the objective, then branch-and-bound on the relaxation (GLOP, most fractional variable, pruning with the incumbent), CP-SAT as fallback.
3. Phase 2: links with rc_e ≤ UB - LB that were excluded are added back and solved again. Result optimal.

Results: random problems (~95 objects): 10–256 ms instead of 4–60+ s; one fractional case: 99 branch-and-bound nodes (0.6 s). Dense 797 objects / 3,930 links: proven optimal in 3–4 s (CP-SAT alone: 60 s, worse). NucActin 50 frames at 75 px (128k objects, 656k links): 11 s instead of > 28 min; the relaxation was integral in all parts (largest component 105k objects / 578k links: LP 9.5 s).

## Curated spots (NestedSpotTracker distance, curated_bacteria selection, all spots kept, track-length distribution from the curated tracks' histogram)

| dataset | spots | LAP | compact + length | column generation + length |
|---|---|---|---|---|
| fluo160428 | 4,098 | 0.27 s, TRA 0.9870 | 2.8 s, TRA 0.9836 | 0.58 s, TRA 0.9836 |
| fluo151127v1 | 14,509 | 1.3 s, TRA 0.9842 | 7.6 s, TRA 0.9809 | 1.8 s, TRA 0.9808 |

Curated tracks: mean length ≈ 10 frames (sd 4.5), no spot split. Column generation: ~60 tiny components per parent track; base solution from the LP presolve and integral linear masters (348 / 349 components) remove most CP-SAT calls. The ILP models are still below LAP in accuracy (more missing gap links): costs need calibration (parameter learning). Normalizing gap links by the gap distance made it worse (TRA 0.972). With a Gaussian length cost and object selection, curated spots were discarded (TRA 0.915): object selection must be off when objects are curated.

## Cost learning on curated spots (`ILPCostLearner`, `LinkingTrainingSet`, `CompassSearch`)

Both long datasets (curated_bacteria), parent tracks split in halves (train / test), CTC-weighted AOGM on the test half (8,530 spots, 7,550 links).
- With the tracker's limits (0.4 µm FTF, 0.75 µm gap closing): ~9 % of curated links are not candidates (1,191 beyond the max distance, median 1.15× the limit; curated FTF links: q99 0.56–0.60 µm, max 0.75–1.08 µm). LAP 1392, compact default 1807.5 → learned 1400, column generation + length default 1724.5 → learned 1412.5: all methods capped by candidates.
- Limits estimated from curated distances (0.7 / 1.1 µm, max gap 3; 115 curated links not candidates): LAP 641 (TRA 0.9934); compact default 666 → learned **590.5** (TRA 0.9939, learned in 10 s: start 2.19, end 0.78, gap 0.41); column generation + length default 764.5 → learned 604.5 (better on the training half: 847.5 vs 900; 286 s).
- Candidate limits matter most: they must be estimated from curated link distances with the tracker's own distance (estimable parameters).

## Joint optimization: segmentation + quality + linking with object selection (`JointSegTrackBenchmark`)

Curated parent tracks duplicated in memory (test-mode mechanism), re-segmented with the configured pre / post filters and SpotSegmenter, linked with the ILP (object selection, spot quality as reward), matched to curated spots by center distance (3 px). Both long datasets, train / test halves, limits 0.7 / 1.1 µm, max gap 3. Compass search over 3 segmentation thresholds, 2 quality thresholds, 5 linking costs: 101 evaluations, 2.5 h (each segmentation change re-segments 32 parent tracks and recomputes spines).

Test half (8,677 curated spots, 7,629 links):
| pipeline | AOGM | TRA | FN | FP | ED | EA |
|---|---|---|---|---|---|---|
| current (configured segmentation, NestedSpotTracker LAP + LQ logic) | 13802.5 | 0.8595 | 949 | 726 | 1386 | 1467 |
| current tracker, learned segmentation / quality | 11580 | 0.8821 | 672 | 1192 | 1799 | 1246 |
| learned segmentation + ILP compact with object selection | **10777.5** | **0.8903** | 626 | 1161 | 1408 | 1299 |

Learned: Seed Laplacian Threshold 2.15 → 0.5, Seed Threshold 1.2 → 0.3, Propagation Threshold 1.75 (unchanged), Min. Spot Quality −1.25, Spot Quality Threshold 2.75 (unchanged; 4.7 collapses TRA to 0.61), start cost 0.39, gap cost 0.15. Selection reward and quality weight were not improved by the search (search budget spent mostly on segmentation). Next: cache spines across segmentations, tune linking costs at each segmentation (nested search), column generation with track length in the joint search.

## OR-Tools 9.9 vs 9.14 (protobuf 3.25 vs 4.31.1, same machine, back to back)

Same results and timings for the LP presolve (dense 797 objects: ~4 s) and on NucActin 75 px (11 s). CP-SAT alone is slightly better with 9.14 (dense 797, 60 s: −866.05 vs −865.54, optimum −866.26, neither proven; compact with track length, 10 s: −129.8 vs −120.1, optimum −140.7). Column generation 0–17 % faster. No decisive gain: 9.9 is kept (compatible with protobuf 3.25 used by Fiji / tensorflow-java ≤ 1.1; tensorflow-java 1.2 and OR-Tools 9.14 both use protobuf 4.31.1).

## Decomposition (optional): tiles with margins and pinning

- Exact first: connected components; merge unambiguous chains (single candidate in both directions).
- Tiles (space × time) with a core and a margin ≥ the interaction range; every object / link belongs to the core of exactly one tile (link: tile of its earlier object), so every candidate link of a core object is visible in its tile. Only core decisions are kept.
- Tiles are coloured (checkerboard); same-colour tiles are solved in parallel; decisions of already-solved neighbours are pinned in the margin (objects kept / discarded, links present / absent), so a link across a seam is decided once. Pinned objects carry their track state (age, high-quality count…) for track-level terms; tracks running out of a window end are border tracks.
- Not globally optimal: measure against whole-problem solutions where possible; optional repair pass on seams.
- Automatic dimensions: only components above a target size (in candidate links, decreasing with candidates per object, calibrated by benchmarks) are tiled. Spatial margin = c × longest candidate link; temporal margin = maxGap + 1, and windows ≥ 2–3 × expected / max track length with track-length terms. Cut the axis with the lowest overhead (L + 2·margin) / L until tiles are below the target: fast cells → cut in time; slow cells / long movies / track-length terms → cut in space. Optional self-check: solve a sample tile with a doubled margin and compare core decisions.
- Modes: none (default) / automatic / manual.

## Lessons from dev-ILPTracking

- Link-category bounds written `Σ edges + y ≤ 1` instead of `Σ edges ≤ 1 + M(1−y)`: any category other than "none" is infeasible, then `source + sink ≤ 1` makes every object infeasible.
- Length constraints missing the object frame in the constant term; too-long constraint reversed.
- Start frame propagated along every selected edge: merges force equal start frames; daughters inherit the mother's start.
- Many big-M constraints and one-hot variables per object; graph tied to DiSTNet2D outputs.

## Order of work

1. Interfaces in core, `LAPLinkerPlugin`, `ObjectGraphComparison` engine.
2. `bacmman-ilp` with the CP-SAT core model (selection, continuation, split/merge, start/end, gaps, quality, optional probabilities).
3. Track length and track-level rules; pinning.
4. Components, windows, tiles; benchmark.
5. Integration in `NestedSpotTracker` and `DiSTNet2D` (alternatives on demand).
6. Parameter estimation and learning.

## Two-stage processing optimization (generic, GUI-reusable)

`bacmman.processing.optimization` (core):
- `ParameterSpec`: a parameter of the processing pipeline chosen by the user, identified by the names on its path (stable across conditional parameters, JSON). Numerical (optional range, log scale), choice (all or a subset of choices tried), or derived (`setRelativeTo(source, ratio)`: e.g. propagation threshold = ratio × the seed threshold of the map it propagates on). Non-optimized parameters keep their configured value.
- `CuratedTracks`: curated scope from a selection (parent objects, ancestors, or a non-hierarchical class such as bacteria for spots: an object belongs to the object it overlaps most) or positions; parent tracks duplicated in memory (the dataset is never modified); `excludeFrames` (e.g. frames without images); train / test split.
- `ProcessingSteps` (data_structure) and `TrackerSegmenterSteps` (plugins): segmentation and tracking run separately (NestedSpotTracker implements it).
- `ProcessingOptimizer`: works on a copy of the pipeline, `apply` copies it back. Stage 1: segmentation parameters for a `SegmentationObjective`. Stage 2: segmentation fixed (snapshot restored before each evaluation; parameters flagged `resegment`, e.g. min. spot quality, trigger a new segmentation), linking / selection parameters for a `TrackingObjective`. Search: every combination of choices (choices only active under previous choices are skipped), compass search over the numerical parameters active in it.
- Objectives are plugins (`bacmman.plugins.plugins.optimization`), defaults given by the segmenter or tracker (`OptimizationObjectiveProvider`), user can choose another one:
  - `SpotDetectionObjective` (SpotSegmenter, NestedSpotTracker): miss weight × (1 − sensitivity) + FP weight × (1 − precision above the quality threshold keeping 95 % of detected curated spots) + discrimination weight × (1 − discrimination). Discrimination = ROC AUC between detected curated spots and false positives above that threshold (adding easily discriminated false positives does not change it; rank-based, so quality formulas are comparable).
  - `SegmentationAccuracyObjective` (cells): missed, false positive, over-segmentation (curated object split), under-segmentation (curated objects merged), contour (1 − SEG); optional quality discrimination.
  - `AOGMObjective`: AOGM with configurable matching and weights (CTC by default).

Results (`ProcessingOptimizationBenchmark`; both long curated datasets, curated_bacteria, frame 0 excluded (no pre-processed image in 4 positions), alternate parent tracks train / test, 40 evaluations per search; stage 1: quality post-filter removed, min. spot quality 0, search over Quality Formula × Seed Laplacian Threshold [1; 6] × Seed Threshold [0.5; 5], Propagation Threshold tied to Seed Laplacian Threshold at the configured ratio; stage 2: ILPLinker (0.7 / 1.1 µm, gap 3), min. spot quality [0; 3], start / end / gap costs, selection reward, quality weight; spots matched by center distance 3 px; ~4 h on 16 cores).

Test half (8,664 curated spots):
| pipeline | AOGM | TRA | FN | FP | ED | EA |
|---|---|---|---|---|---|---|
| configured (LAP + low-quality logic, quality post-filter) | 27,445 | 0.720 | 2,229 | 103 | 597 | 2,970 |
| configured with limits 0.7 / 1.1 µm, gap 3 | 27,679.5 | 0.718 | 2,229 | 103 | 890 | 2,931 |
| optimized segmentation + ILP default costs | 13,989 | 0.857 | 766 | 2,380 | 1,639 | 1,540 |
| optimized segmentation + optimized ILP | **13,292.5** | **0.865** | 852 | 1,379 | 842 | 1,701 |

Per dataset: fluo151127 22,844 → 10,521 (GL, Seed Laplacian 1.16, Seed 1.67, min. quality 2.1); fluo160428 4,601 → 2,772 (L, Seed Laplacian 2.77, Seed 1.2, min. quality 1.0). The gain comes mostly from keeping curated spots (FN 2,229 → 852; CTC weights an FN 10 × an FP). Segmentation scores are flat (fluo151127: 0.2373 configured → 0.2336); the Gaussian quality formula is clearly worse. Caveat: the spot objective does not measure spot size, so a low Seed Laplacian Threshold with a tied propagation threshold (0.84 on fluo151127) may give larger spots; a minimal value for derived parameters or a size term would guard against it. With 2 test parent tracks, fluo160428 is a small test set.

### Linker comparison on the same segmentation (`-Dilp.linkers=LAP,ILP`, segmentation fixed by `-Dilp.segmentation.DBNAME`)

Optimized segmentation of the previous run fixed, linking limits 0.7 / 1.1 µm, gap 3 for both, 40 evaluations each; both optimize Min. Spot Quality and Gap Distance Penalty; LAP (NestedSpotLAPLinker: LAP + low-quality rule) also the Spot Quality Threshold, ILP start / end / gap costs, selection reward, quality weight. Test half (8,664 curated spots):
| linker | AOGM | TRA | FN | FP | ED | EA |
|---|---|---|---|---|---|---|
| LAP, initial | 14,031 | 0.857 | 939 | 885 | 1,503 | 1,502 |
| ILP, default costs | 13,991.5 | 0.857 | 766 | 2,380 | 1,640 | 1,541 |
| **LAP, optimized** | **13,011** | **0.867** | 856 | 947 | 1,242 | 1,508 |
| ILP, optimized | 13,258 | 0.865 | 852 | 1,379 | 935 | 1,616 |

Tuned LAP is slightly better (−1.9 %): the ILP makes 25 % fewer wrong links but keeps 46 % more false spots. LAP's low-quality rule (a low-quality spot is kept only if linked to a high-quality one) is a strong selection; the ILP equivalent (Min. High-Quality Objects = 1 with the Quality Threshold) was not enabled, and selection reward / quality weight were never moved by the search (7 parameters, 40 evaluations). Gap Distance Penalty hit its upper bound (1.0) on fluo160428 for both linkers. Most of the improvement over the configured pipeline (27,445) comes from segmentation and quality settings, not from the linker.

### Spot selection in the ILP (calibrated object rewards)

Why the ILP above did not select spots: its Quality Threshold stayed at the ILPLinker default 0 (the benchmark replaces the linker), so every spot of quality ≥ 1 got a reward ≥ 1.2 + 1 × quality, more than the start + end costs of an isolated spot (1.1): all candidates were kept, and Selection Reward / Quality Weight had no effect on the score (identical object counts in all evaluations). Compass search moves one parameter at a time, so it never reached a combination where a spot is dropped.

Quality calibration (`QualityCalibrationDiagnostic`, optimized segmentation, all spots, center matching 3 px): P(spot matches a curated spot | quality) is close to a logistic in quality: P = 0.5 at quality 2.51 (fluo151127, slope 4.1 per unit) and 3.04 (fluo160428, slope 2.0); a logistic on log(quality) is only marginally better. These are close to the Spot Quality Thresholds found by tuning LAP (2.56, 2.75). With CTC weights a missed spot costs 10 false spots, so the cost-optimal cut for an isolated spot is P(true) > 1 / 11, not 0.5.

New in `ILPLinker` (Select Objects → Object Reward; `QualityCalibrated` plugin interface, `QualityCalibration` logistic fit, `ProcessingOptimizer.calibrateQuality` fits on the candidates of the training tracks and sets q50 = Quality Threshold, slope, and the missed / false object cost ratio of the objective):
- QUALITY (previous): Selection Reward + Quality Weight × (quality − Quality Threshold).
- LOG_ODDS: weight × (slope × (quality − q50) + log(Missed Object Cost Ratio)), clipped to ± Max. Log-Odds.
- PROBABILITY (expected error): weight × ((1 + ratio) × P(true) − 1): expected decrease of AOGM-like errors when the spot is kept; bounded.
Only the Object Reward Weight is left to tune (link-cost units); q50 and slope are estimated, the ratio comes from the objective (intuitive: how much worse a missed spot is than a false one).

Same fixed segmentation, test half; the "initial" rows use default costs, calibration only (no search):
| linker | AOGM fluo151127 | AOGM both | FP (both) | ED (both) |
|---|---|---|---|---|
| LAP, optimized | 10,233 | 13,011 | 947 | 1,242 |
| ILP QUALITY, threshold 0 (above) | 10,480.5 | 13,258 | 1,379 | 935 |
| ILP QUALITY, Quality Threshold + Quality Weight optimized (ILPQ) | 10,103.5 | **12,863.5** | 867 | 1,206 |
| ILP LOG_ODDS calibrated, no search | 10,077 | | 959 (fluo151127) | 1,012 (fluo151127) |
| ILP PROBABILITY calibrated, no search | 10,128.5 | | 1,091 (fluo151127) | 1,030 (fluo151127) |

The ILPQ search shows why calibration matters: the score is very sharp in Quality Threshold and Quality Weight (±1.2 on the threshold or ×2.4 on the weight costs 15–160 %), so a wide range with compass steps wastes most of the budget; calibration removes both parameters.

Upper bound given the segmentation (`OracleBound`: candidates matching a curated spot kept with the curated links, i.e. perfect selection and linking), test half:
| segmentation | candidates | curated spots without candidate | best AOGM | best TRA |
|---|---|---|---|---|
| optimized (×1) | 8,937 | 766 | 9,242 | 0.906 |
| seed thresholds × 0.85 | 11,343 | 401 | 4,864 | 0.950 |
| seed thresholds × 0.7 | 17,643 | 188 | 2,287 | 0.977 |
About 72 % of the remaining error of the best pipeline (12,863.5) comes from spots never segmented; the minimal spot quality does not change the bound. A more permissive segmentation lowers the bound a lot, but the recovered spots are faint (≈ 5 % of the new candidates are curated on fluo151127), so they can only be kept through track context.

Curated tracks (`CuratedLinkStats`): no splits or merges; 11 % of curated links cross gaps (mostly 1 frame: the annotator skipped frames where the spot is not visible); about 8 spots per track.

## DiSTNet2D: global linking from the network predictions (bacteria, mother machine)

### Method

DiSTNet2D predicts, per pixel and for each frame pair (and gap): EDM / GCDM (segmentation), backward and forward displacement, and link multiplicity (no link / one link / several links), backward and forward. Its tracking is greedy, frame by frame (`assignV2`): objects whose translated centers point to each other are linked first, then one-way links in a fixed order of link-multiplicity cases, then optional greedy post-processing (`SOLVE_SPLIT_MERGE`: removes split / merge events by merging or splitting objects).

Global linking (`DiSTNet2D` → *Linking Algorithm*, any `Linker` plugin, e.g. `ILPLinker`; no selection = greedy) builds one `LinkingProblem` for the whole parent track from the same predictions (`DiSTNet2DLinking`):
- **Link distance = the greedy matching criterion**, made continuous: the center of an object translated by its predicted displacement (median over the object, parent offsets as in `assignV2`) gives distance 0 if it falls into the other object, otherwise its distance to the contour of the other object (the *Link Distance Tolerance* test of the greedy matching). Computed forward (source → target) and backward (target → source), combined by *Link Distance* (MEAN / MIN / MAX; one direction only at the first / last frame). The linker's maximal linking distance plays the role of the tolerance (pixels).
- **Event probabilities** (`EventProbabilityProvider`): predicted link multiplicity (median over the object, as in DiSTNet2D): no link backward / forward → track start / end, one link at gap g → continuation, several links forward → division (split), backward → merge. Costs `−w·log p` (*Event Probability Weight*).
- **Object quality** = maximal predicted EDM value of the object (the segmentation criterion of *Min Max EDM Threshold*), calibrated on curated candidates as for spots (`QualityCalibration`, ObjectReward PROBABILITY with the missed / false cost ratio of the AOGM weights).
- Splits / merges as set in the linker (*Allow splitting* for dividing cells), maximal gap limited by the predicted gaps (*Gap Closing*); objects discarded by the linker are removed; post-processing (if configured) runs on the whole parent track after global linking.

Infrastructure:
- `DiSTNet2D` implements `TrackerSegmenterSteps` (segmentation and tracking as separate steps, for `ProcessingOptimizer`).
- *Prediction Cache* (DiSTNet2D, Prediction group): predicted maps stored once per parent object as persistent disk-backed images (`DiskBackedImageManager.createPersistentDiskBackedImage` / `openPersistentDiskBackedImage`: written once, never deleted by detach / clear), keyed by a hash of the prediction parameters and *Gap Closing*; later runs re-open them instead of running the network (segmentation / tracking tests and optimizations). Track pre-filters are not part of the key.
- `CuratedTracks.fromSelections`: curated objects of one class (bacteria in microchannels) evaluated against another processed class whose parent class differs (bacteria in the extended microchannel crops the network was trained on), compared in absolute coordinates.
- `bacmman.tmpDir` system property: temporary disk-backed files outside the dataset (datasets opened read-only).
- Benchmark: `DiSTNet2DLinkingBenchmark` (bacmman-ilp tests).
