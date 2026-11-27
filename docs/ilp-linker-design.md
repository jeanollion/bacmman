# ILP Linker — design

DiSTNet2D usage (Linking Method GLOBAL, parameters set by DiSTNet2D): see `docs/distnet2d-tracking.md`.

Status: implemented (compact model with exact LP presolve, column generation, optional tiling). Branch: `dev-ILPLinker` (from `dev`).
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

### Implementation (`TiledSolver`, `Tiling`; `ILPLinker` parameter "Tiling" in the Solver group)

- Hook: `AbstractLinkingSolver.solve()` sends connected components above the target (automatic: candidate links > target / max(1, links per object), default target 200,000; manual: ≥ 100 objects) to a `TiledSolver`, which chooses margins and grid first; a component that fits in one tile goes back to the normal (exact, parallel) path. Each tile is solved by a fresh solver of the same kind (`duplicate`) on a sub-graph (`CandidateGraph.subGraph`), so both methods (compact with its LP presolve, column generation) run unchanged inside tiles.
- Axes: position coordinates (`LinkingProblem.getPositionFunction()`, if set) and time; without positions only time is cut. Grid of equal cores over the bounding box of the component; region = core ± margin.
- Margins: spatial = `marginFactor` (default 2) × longest candidate link; temporal = `marginFactor` × longest frame difference of a link, at least the typical track length (mode of the length distribution / max / min length) with track-level terms. Minimal core = max(margin, 2 × reach): tiles of the same colour are then separated by a core wider than twice the reach of a link, so they never decide links touching the same object (no conflicts in parallel).
- Colours: parity of the grid index on each cut axis (≤ 2^3 = 8 rounds); tiles of a colour are solved in parallel (threads split between them). Decisions are visible to a tile only if made in an earlier round (`decidedRound`), so concurrent writes are never read.
- Tile model: region objects minus discarded ones; links decided absent are removed; kept objects are fixed (`fixedNodes`: x = 1 in CP-SAT and in the LP; cover = 1 in the column-generation master); links decided present are pinned. **Halo**: a decided-present link between a region object and an object outside the region is included with that object, so that the degree / split / merge constraints of region objects are complete (otherwise an object linked across the seam could get a second link).
- Tile borders (`borderInfo` override): an object with a candidate link that leaves the model (and is not decided absent) is a start / end border: no start / end cost, only the too-long part of the length cost (tracks running out of a window are border tracks).
- Inherited track state (`TrackState`: age, start-border flag, high-quality count, quality sum, counts including the object): computed for an object whose decided incoming continuation comes from outside the model, by walking back along decided continuation links; the chain start is a border if it has undecided incoming links. Used by the compact model (initial age state / layer, h and q start values; no low-quality-gap start rule) and by column generation (track length, feasibility, pricing start labels).
- Only core decisions are committed (core objects and their outgoing links). The objective of a tiled component is evaluated with `SolutionEvaluator` (full model, unrounded costs, plus counts of violated structural constraints and hard track rules).
- Optional self-check (automatic mode): the largest first-colour tile is solved with its margin and with a doubled margin; if core decisions differ, margins are enlarged (factor × 2, then × 3).
- Column generation in tiles: tracks of the base solution that contain fixed objects are kept as columns even if they violate a hard rule, with the penalty of a violated pin, so that the base solution stays a feasible hint (otherwise CP-SAT could stall on the integer master) without being selected when a valid alternative exists.
- With track-level terms, decided downstream continuation chains that leave the region are included as fixed objects (up to the longest relevant length: max / min length, saturation of the length cost; whole track with quality rules), so that a tile linking into a track already decided by a later tile sees its decided rest. Without this, tracks joined across seams exceeded the hard maximal length (synthetic test with max 15, windows of 10 frames: 25 violations with the compact model, 28 with column generation → 0). A decided split / merge link leaving the model does not make a border (the track really ends there).

### Column generation fallback (never throws)

When the linear master is not solved, the time limit of the component is reached before any linear master is solved, or the integer master has no solution (UNKNOWN: time limit), the component takes the base compact solution (always available: if it is not found within the time limit, it is solved without limit), repaired for the hard track-level rules (tracks longer than the maximal length are cut at a link that is not pinned, tracks violating another hard rule are removed unless they contain fixed objects, split / merge-only links that became continuations are removed; fixed point), with a warning; counted in the statistics (`getFallbackCount`, also from tile solvers). A phase-2 integer master without solution keeps the phase-1 solution. Track generation stops when the component time limit is reached; the integer master gets the remaining time (at least 1 s). Test `ColumnGenerationFallbackTest` (40 cells × 30 frames, length cost 12 ± 4, min 3, max 15, ≥ 1 HQ object): integer masters with a 1 µs limit (10 of 17 components fall back), component time limit 1 µs (all components with track terms fall back), and inside tiles (30 tiles, 23 fallbacks): no structural or track-rule violation, recorded objective = evaluated cost; fallback cost −2016.53 vs −2023.61 with column generation (20 s per component).

### Results

Synthetic 2D problems (`TilingTest`: random walks with divisions, 5 % missed detections, 5 % low-quality false positives; split distance 1.5 × max distance; tiled vs whole, both evaluated with `SolutionEvaluator`; decisions = objects + links selected in either solution; "near seams" = less than one margin from a seam). No structural or track-rule violation in any tiled solution.

| test | objects / links | tiles | cost diff | agreement (near seams / elsewhere) |
|---|---|---|---|---|
| compact, space × time (80 px, 10 frames) | 8,476 / 22,247 | 81 | +0.002 % | 0.9992 (0.9982 / 1.0000) |
| compact, time only (no positions, 8 frames) | 7,015 / 19,461 | 85 | +0.006 % | 0.9968 (0.9955 / 0.9986) |
| compact, automatic (small target) + self-check | 7,940 / 20,312 | 10 | 0 | 1.0000 (self-check agreement 1.0) |
| compact, min length 3 + 2 high-quality objects (8 frames) | 921 / 1,162 | 8 | 0 | 1.0000 |
| column generation, length cost (Gaussian 25 ± 8) + max 60 + 1 HQ, space (25 px) | 2,353 / 5,735 | 4 | 0 | 1.0000 |
| same, time windows of 10 frames + 6 margin (< track length) | 2,353 / 5,735 | 18 | −0.14 % (better: CG is heuristic) | 0.9975 (0.9923 / 1.0000) |

NucActin (compact, 75 px, split distance 20 px, 8 threads, automatic tiling):

| frames | objects / links | untiled | tiled | grid (x, y, t) | comparison |
|---|---|---|---|---|---|
| 0–49 | 128,300 / 656,464 | 11.5 s | 7.0 s | 4 × 4 × 5 (cores 836 px / 10 frames, margins 150 px / 2 frames), 8 rounds, overhead 1.61 | same cost (−153,804.98), 0 objects and 10 links differ (equal-cost alternatives) |
| 0–720 (whole movie) | 1,843,011 / 9,388,399 (one component of 1.84M objects / 9.38M links) | 246 s, 21.6 GB heap (LP 243 s, relaxation integral in all 31 parts: optimal) | 80 s, 13.2 GB | 4 × 4 × 66 = 1,056 tiles (cores 837 px / 10.9 frames), 8 rounds, overhead 1.64 | cost diff +0.001 (−2,209,534.37), 0 objects and 72 links differ out of 3.68M decisions (agreement 0.99998) |

Calibration of the target (whole movie, tiled only; target per tile = target / 5.09 links per object; time and heap after solving, 8 threads, machine shared with another job):

| target | tiles (x, y, t) | overhead (Σ region links / links) | time | heap | cost diff vs untiled |
|---|---|---|---|---|---|
| 50,000 | 11 × 12 × 192 = 25,344 | 4.38 | 243 s | 13.1 GB | +0.35 |
| 200,000 (default) | 4 × 4 × 66 = 1,056 | 1.64 | 80 s | 13.2 GB | +0.001 |
| 800,000 | 2 × 2 × 32 = 128 | 1.26 | 70 s | 17.6 GB | ≈ 0 |
| 3,200,000 | 1 × 1 × 17 (time only) | 1.04 | 71 s | 22.1 GB | ≈ 0 |

Conclusions: with the exact LP presolve, NucActin at 75 px is solved optimally without tiles even for the whole movie (4 min, ~22 GB); tiling divides time by ~3 (smaller LPs, parallel tiles) and peak memory by ~1.7 with no measurable loss (differences are equal-cost alternatives). Slow cells and a large search radius → large spatial margins (150 px), so the automatic grid cuts mostly in time. Tiles that are too small (target 50k) pay a large margin overhead. The default target (200,000 / links per object) is kept. Column generation with track-length terms is much slower per object than the compact model; inside tiles it works (inherited states, border tracks) but its integer master can be hard: give it a time limit.

Known limitations / follow-ups:
- Inherited state assumes that decided links into an object stay a continuation (a later merge at that object, decided by another tile, would change it): only relevant when merges are allowed.
- Margin decisions near the outer border of the region use truncated borders (no start / end cost): the self-check measures the effect on core decisions.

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

### Tracking-only evaluation, selection metric, track length revisited (2026-11-22)

Seed thresholds × 0.7, both long datasets, test half; T_ = AOGM against the DETECTED reference (curated spots detected by the segmentation, links bridged across undetected spots, ≤ 3 missing frames); Sel accuracy = share of the segmenter's candidates (minimal quality 0) rightly kept or removed by the tracker; STM = unweighted errors of SegmentationAndTrackingMetrics.

| variant | AOGM | T_AOGM | STM errors | true candidates kept | false candidates removed | Sel accuracy |
|---|---|---|---|---|---|---|
| **ILPESTDR** | **9,953.5** | **7,749.5** | **2,876** | 95.6 % | 94.7 % | 94.95 % |
| ILPESTD | 9,994.5 | 7,800.5 | 2,926 | 95.6 % | 94.5 % | 94.8 % |
| ILPESTGD | 10,016 | 7,822 | 2,969 | 95.7 % | 94.1 % | 94.6 % |
| ILPESTGDR | 10,052 | 7,850.5 | 2,949 | 95.6 % | 94.3 % | 94.7 % |
| ILPESDR | 10,475 | 8,241 | 2,901 | 94.7 % | 95.1 % | 94.96 % |
| ILPESD | 10,528.5 | 8,327 | 2,908 | 94.7 % | 94.9 % | 94.8 % |
| LAP (= LAPR) | 10,759 | 8,557.5 | 3,511 | 96.0 % | 91.1 % | 92.6 % |

- R (linking stage tuned on T_AOGM) gives the same parameters as the curated reference on fluo151127 and slightly better ones on fluo160428: during the linking stage the segmentation is fixed, so the errors due to undetected spots are a constant offset; only the gap credit (linking across an undetected spot is correct) changes the ranking. Decorrelation from segmentation errors is therefore already obtained in the linking stage; R mainly adds the gap credit.
- STM only scores links between consecutive frames: gap links are neither rewarded nor penalized. AOGM penalized a correct link across an undetected spot (ED); the DETECTED reference fixes this.
- Curated length estimation: chains (no split / merge, gaps counted) not at a border, excluding chains whose previous / next object is outside the curated scope or that start / end at a split / merge. On these datasets no interior chain touches the scope boundary (one starts at a split): the estimate is unchanged (fluo151127 mode 11, fluo160428 mode 13; about half of the tracks contain a gap).
- Why T did not cut long tracks: with a gaussian, the optimizer moved the mean to 2 × mode (22) to use the short-track side as a fragment / false-track penalty, so tracks up to 22 frames cost nothing and only tracks above about 44 frames would be split. Composition of the result tracks (fluo151127, ILPESTD): all 22 tracks longer than 2 × mode span ≥ 2 curated tracks, but most merged tracks are shorter (79 of 265 tracks of mode..2 mode, 80 of 655 tracks ≤ mode): a length prior cannot separate them from true tracks.
- SPLIT_GAUSSIAN (G, short / long sides independent, mean near the mode): tuned to a narrow distribution (fluo151127: mean 12.9, sd 2.3 above, 1.6 below): long tracks are cut (> 2 × mode: 5 instead of 22; 35 without T) but AOGM is not better: cuts of medium tracks at the wrong place cost missed links. The useful part of T on these data is the penalty of short fragments; the long side helps little because merges are mostly between short tracks (end of a spot followed by the appearance of a nearby spot).
- Maximum gap linking distance often reaches the top of its range (3 µm) when tuned; the frame-to-frame one stays at 0.7.
- Speed: 88 % of the CPU of the linking stage was the band-pass pre-filter, recomputed at each re-segmentation (Min. Spot Quality change, reference candidates, test evaluations). `ProcessingSteps.segment` now reuses the pre-filtered images when the pre-filters did not change: linking stage 1,355 s → 285 s (same scores, up to a solver tie), a full two-dataset run ≈ 30–60 min instead of 2–5 h. Remaining cost: first pre-filtering of each track, spot segmentation (convolutions), CP-SAT (≈ 17 %).

### Secondary spots, STM objective, spot and link probability models (2026-11-22)

Seed thresholds × 0.7, both long datasets (fluo151127v1-22082017corr, fluo160428), test half unless noted. The short dataset is not used for tracking.

**Linking stage without re-segmentation.** The minimal spot quality is applied by the tracker right after segmentation, so changing it used to segment again. `ProcessingOptimizer.setQualityFilter(specs...)` now segments once at the lowest value and filters the cached candidates by quality at restore (same rule as the tracker). Same scores and parameters as before (fluo151127 5,860, fluo160428 2,212 on the training half), linking stage 1,717 s → 923 s on fluo151127 (lower load too).

**Injection of missed curated spots (training option, flag I).** Curated spots missed by the segmentation are added to the training candidates of the linking stage, taken from a permissive segmentation (seed / propagation thresholds × 0.3) so that their region and quality come from the segmenter. Few spots are missed (fluo151127 training half: 118 of 7,176, 79 injected; fluo160428: 150 of 2,746, 124 injected). Worse: AOGM 10,158.5 (I) / 10,163.5 (DI) vs 9,953.5 / 9,994.5: tuned on near-complete candidates, the linker keeps more false spots in real use. Not kept.

**Where are the curated spots missing from the result (diagnostic `ilp.missedDiag`).** ILPESTDR, fluo151127: 443 missing, of which 9 % inside a track that the result bridges, 16 % inside a broken track, 58 % at a track extremity, 17 % whole tracks; 70 % were segmented but removed by the selection (quality above the minimal quality at extremities: the ILP trims ends). fluo160428: 121 missing, 31 % in broken tracks.

**Secondary spots** (`NestedSpotTracker` Secondary Spots, `ILPLinker` Secondary Objects): spots below the minimal quality, never kept alone. GAP_FILL (Y): kept only if linked on both sides; CONTINUATION (A): linked on at least one side, optional continuation bonus on links of low-quality spots; POST_STEP (B): after the optimization, gaps filled and track ends extended greedily with non-kept spots (no ILP cost: track length, start / end costs and rewards are ignored). Pool size set by a ratio to the spots above the minimal quality (all, or the low-quality ones: M), easier to tune than a quality threshold. On fluo160428 the quality formula is L (laplacian at the center) and the seed laplacian threshold is a floor of the quality: no spot below the minimal quality exists unless the seed thresholds are lowered (W, × 0.7, minimal quality at least the former floor).

| variant (AOGM-tuned) | AOGM | STM errors | FN | FP |
|---|---|---|---|---|
| ILPESTDR | 9,953.5 | **2,876** | 564 | 991 |
| Y / YM (gap fill) | 9,930 / 9,916 | 2,958 / 2,915 | 537 / 549 | 1,107 / 1,042 |
| A / AM (continuation) | 9,934.5 / 9,933.5 | 2,963 / 2,917 | 536 / 550 | 1,115 / 1,045 |
| B / BM / BW (post-step) | 9,946 / 9,978 / 9,900.5 | 3,358 / 3,389 / 3,296 | 478 / 477 / 485 | 1,479 / 1,478 / 1,407 |

AOGM improves by at most 0.5 % because it weights a missed object 10 × a false one; STM errors increase in all cases (+1.4 % to +17 %): the spots below the minimal quality are mostly false, and the ILP was right to trim track ends. The continuation bonus is always tuned to 0. Not kept.

**Objective: STM.** From now on the linking stage minimizes the unweighted number of errors of SegmentationAndTrackingMetrics (`-Dilp.objective=STM`; AOGM kept for information; missed / false object cost ratio of the calibration 1). STM tuning keeps far fewer uncertain spots (start cost 0.17, gap cost 0.45, minimal quality 1.0 on fluo151127): STM 2,876 → 2,204, AOGM 9,953.5 → 17,500.5.

**Oracle (flag O).** Quality of each candidate = log-odds of 0.99 if it matches a curated spot, 0.01 otherwise; other parameters tuned as usual. STM 1,077 (selection perfect; remaining: 188 curated spots never segmented and link errors, mostly missing links across gaps): half of the errors of the baseline come from spot classification.

**Spot probability model (flag P).** Logistic regression (`LogisticModel`, IRLS, L2 on standardized features) of P(true | features) fitted on the training candidates (label: matched to a curated spot); its log-odds replace the quality (quality threshold 0, slope 1, minimal quality tuned in log-odds). Features (`SpotFeatures`, `NestedSpotTracker.spotFeatures`), normalized by the background of the bacterium (BackgroundEstimation MODE_FIT): gaussian and laplacian at the center at scales 1, 1.5, 2, 2.5, 3 (Feature Scales), median gaussian and laplacian over the spot, maximal gaussian, log size, blob scale (argmax of s² L(s)); temporal: whether a spot can be linked in the previous / next frame (spine distance within the frame-to-frame distance), the best median gaussian of these spots and the distance to the closest. Neither the segmenter quality (the model replaces it) nor position features.

| spot model, fluo151127 test candidates | log-loss | AUC |
|---|---|---|
| segmenter quality alone (logistic) | 0.146 | 0.981 |
| one scale + edge distance + spots per bacterium | 0.125 | 0.988 |
| one scale + segmenter quality as a feature | 0.110 | 0.991 |
| **multi-scale, no quality, no position** | **0.110** | **0.991** |

**Link probability model (flag K).** Logistic regression of P(link | features) on the candidate links of the training tracks (label: the two spots match curated spots linked by curated links, possibly across curated spots missed by the segmentation). Feature sets (Link Features): DISTANCE (spine distance relative to the frame-to-frame maximum, gap penalty included, its square, missing frames), DISTANCE_BRIGHTNESS (+ median gaussian of the two spots), DISTANCE_PROBABILITY (+ log-odds of the two spots from the spot model), DISTANCE_PROBABILITY_VECTOR (+ |difference| of a spot vector: median gaussian / laplacian, max gaussian, log size; a DNN spot model would give its own vector). Test log-loss on fluo151127: distance 0.167 (AUC 0.921), brightness 0.136 (0.946), probability + vector 0.123 (0.953); with the generous fixed distances of Z (134k candidate links): distance 0.100 (0.952), probability 0.079 (0.970).

Two cost forms: added to the distance cost as w × (−log P) (K, PK, PKV): the tuning always sends w to its lower bound (0.05): unused. As log-odds replacing the distance costs (Z): link cost −w × logit P (clipped), distance cost, gap cost and gap distance penalty 0, maximal distances fixed (1.0 / 1.8 µm, the search radius of the candidates): w is used (0.32–0.56) and 5 tuned parameters disappear.

| variant (STM-tuned, both test halves) | STM errors | tuned distance parameters | AOGM |
|---|---|---|---|
| LAP | 2,429 | – | 14,580 |
| ILPESTD (baseline) | 2,204 | 5 | 17,500.5 |
| ILPESTDK (distance link model, additive) | 2,203 | 5 | 17,189 |
| **ILPESTKZ (distance link model, log-odds)** | 2,186 | **0** | 16,987 |
| ILPESTDP (spot model, old features) | 2,168 | 5 | 15,713 |
| ILPESTDP (spot model, multi-scale) | 2,026 | 5 | 14,322 |
| ILPESTDPK / PKV (+ link model, additive) | 2,072 / 2,088 | 5 | 13,213.5 / 13,456 |
| **ILPESTPKZ (spot model + link model, log-odds)** | **2,021** | **0** | 14,178.5 |
| ILPESTDO (oracle spot probabilities) | 1,077 | 5 | 3,791 |

- The spot model gives −8 % STM errors vs the baseline (−17 % vs LAP) and closes 16 % of the gap to the oracle: a DNN spot classifier (planned: crops of the spot, optional temporal channels, calibrated scalar + vector) has a lot of room.
- A distance-only link model fitted in seconds from the curated links replaces the distance costs of the tuning (distance cost, gap cost, gap distance penalty, maximal distances) without loss; with the spot log-odds as link features it is the best variant. In the tuning tab it becomes a calibration step at the start of the linking stage (fit, show coefficients / calibration, store), refitted after each curation round in HITL. A distance-only model can also be set by the user as a motion model (logit P = a − d² / (2σ² (1 + gap))), and a default model scales through the frame-to-frame distance.
- Next: default spot and link models (fitted on both datasets) so that the tracker is usable directly; DNN spot model (separate session, Java side in 2313c06b, Python module `~/Dev/spot_class`); structured learning of the ILP costs.

### Structured learning of the costs (2026-11-24)

`StructuredCostLearner`: structured SVM (subgradient, loss-augmented inference) of the weights of a cost model linear in them: object −(a × log-odds + b) (ObjectReward LINEAR), link −c × logit P(link) + d (log-odds link cost with Link Cost Bias), gap cost, distance weight, start and end costs; no track-length term. The margin is the unweighted number of errors (objects and links of the scope, as STM). Each iteration solves every training problem twice (plain inference for the error count, loss-augmented inference for the subgradient); 30 iterations; the iterate with the fewest training errors is kept. Setting of PKZ (spot model and DISTANCE_PROBABILITY link model fitted on the training half, fixed distances 1.0 / 1.8 µm, gap penalty 0), minimal quality −8 (the object bias selects).

| both test halves | STM errors | time (linking stage) |
|---|---|---|
| initial weights (no learning) | 2,213 | – |
| **structured learning** | **2,016** | **208 s** |
| PKZ (compass search, with track length) | 2,021 | 4,339 s |

fluo151127 1,657 vs 1,658, fluo160428 359 vs 363. The learned weights are close on the two datasets (object weight 0.49–0.55, link weight 0.56–0.59, link bias −0.45 to −0.55, start / end 0.54–0.59, distance weight ≈ 0): the costs are learned in a few minutes instead of a compass search over 8–9 parameters, with as good a result and no track-length term. Next: track-length terms in the learner (features of the length states), learning on the training half then using the default models.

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

### Results: curated nuclei (`Silberzan/CuratedNuclei_ILP`, positions #1 and #2)

Setup: class 0 *Nuclei*, its own DiSTNet2D configuration (model `dn_nuc_2cat_tema_fw5d4f192`, input window 5 + next, 2 additional input channels, link distance tolerance 10 px, no gap, post-processing SOLVE_SPLIT_MERGE with max track length 10). *DefaultEngine* replaced by TF2engine with the same parameters (it needs the user properties); batch size 4 (GPU memory; same predictions). Inference once on the A6000 (`CUDA_DEVICE_ORDER=PCI_BUS_ID CUDA_VISIBLE_DEVICES=2`: without PCI_BUS_ID, index 2 is another card), 6 min for both positions; then everything on CPU from the Prediction Cache (an evaluation of one position: ~20 s). Both positions curated entirely (`CuratedTracks.fromPositions`): `…cropx32y256f300` (129 frames, 5,446 nuclei, 17 divisions) and `New-04_sub10_00` (73 frames, 8,176 nuclei, no division). With two positions, train / test = one position each, and the swapped split. ILP: ILPLinker with the maximal linking distance = the greedy tolerance (10 px), link distance MIN, no gap, *Allow splitting*, time limit 30 s per component, object rewards PROBABILITY calibrated on the training position (missed / false cost ratio 10 from the AOGM weights); tuned = compass search (60 evaluations) over maximal distance, track start / end costs, split cost, event probability weight, object reward weight. Oracle = curated objects matched by a candidate, with their curated links (best AOGM given the segmentation).

AOGM (CTC weights) and unweighted error counts on the test position:

Test `New-04_sub10_00` (trained on `…cropx32y256f300`):
| method | AOGM | TRA | FN | FP | NS | ED | EA | EC |
|---|---|---|---|---|---|---|---|---|
| greedy, configured (+ post-processing) | 5,127.5 | 0.9453 | 408 | 126 | 11 | 166 | 453 | 21 |
| greedy, no post-processing | 5,141.5 | 0.9452 | 408 | 127 | 12 | 168 | 453 | 27 |
| greedy, tuned (tolerance → 0) | 5,128 | 0.9453 | 408 | 126 | 14 | 158 | 448 | 22 |
| ILP, no object selection | 5,114.5 | 0.9455 | 408 | 127 | 12 | 157 | 459 | 2 |
| ILP, calibrated rewards, untuned | **5,104** | **0.9456** | 408 | 121 | 12 | 154 | 458 | 2 |
| ILP, tuned | 5,163.5 | 0.9449 | 414 | 117 | 12 | 153 | 461 | 2 |
| ILP, tuned + post-processing | 5,166 | 0.9449 | 414 | 117 | 12 | 154 | 462 | 2 |
| oracle (perfect selection + linking) | 4,743 | 0.9494 | 408 | 0 | 0 | 0 | 442 | 0 |

Test `…cropx32y256f300` (trained on `New-04_sub10_00`):
| method | AOGM | TRA | FN | FP | NS | ED | EA | EC |
|---|---|---|---|---|---|---|---|---|
| greedy, configured (+ post-processing) | 1,019 | 0.9837 | 82 | 19 | 1 | 23 | 98 | 5 |
| greedy, no post-processing | 1,019 | 0.9837 | 82 | 19 | 1 | 23 | 98 | 5 |
| greedy, tuned (tolerance → 3) | **1,016.5** | **0.9837** | 82 | 19 | 1 | 22 | 97 | 5 |
| ILP, no object selection | 1,021.5 | 0.9836 | 82 | 19 | 1 | 23 | 99 | 6 |
| ILP, calibrated rewards, untuned | 1,019.5 | 0.9837 | 82 | 18 | 1 | 22 | 99 | 6 |
| ILP, tuned | 1,053 | 0.9831 | 82 | 19 | 1 | 23 | 112 | 18 |
| ILP, tuned + post-processing | 1,053 | 0.9831 | 82 | 19 | 1 | 23 | 112 | 18 |
| oracle (perfect selection + linking) | 956.5 | 0.9847 | 82 | 0 | 0 | 0 | 91 | 0 |

Divisions on `…cropx32y256f300` (17 curated): greedy 14, ILP untuned 14, ILP tuned on `New-04` (no division) 0.

### Conclusions of the first iteration (DiSTNet2D)

- **The ILP does not beat DiSTNet2D's greedy matching + post-processing in a meaningful way.** Untuned with calibrated rewards it is marginally better on one test position (−0.5 % AOGM: 5 fewer false nuclei, 12 fewer wrong links) and equal on the other (1,019.5 vs 1,019; tuned greedy 1,016.5). Without object selection it reproduces the greedy result (nuclei and bacteria). The greedy matching is already near the optimum of the linking model built from the same predictions: when the displacement predictions are good, a mutual "translated center falls into the object" test leaves few ambiguities, and the post-processing changes almost nothing (≤ 14 AOGM).
- **The segmentation limits the score, not the linking**: the oracle is 7.5 % (New-04) / 6 % (crop) below greedy, i.e. a linker could at most save 385 / 62.5 AOGM; 408 / 82 curated nuclei are never segmented (FN × 10 = 80 % / 80 % of the AOGM), and most EA are links of these nuclei. Linking-only errors that are reachable: ED ≈ 150–170 and part of the EA on New-04, ≈ 25 on the crop.
- **Tuning on one position does not transfer**: with a single training position, tuned ILP parameters overfit (New-04 test: 5,164 vs 5,104 untuned; the crop position test: split cost raised to 3.65 on New-04, which has no division, so no division is made on the crop position: EA +13, EC +12). Defaults + calibration are more robust here. The training set must contain the events (divisions) of the test data; with two curated movies, a frame-based split of each movie would be more representative than a movie-based split.
- **What the predictions give the ILP**: displacement (link distance), link multiplicity (event probabilities) and EDM (quality). All three are used; the event probability weight and the start / end costs were the parameters that moved in tuning, the maximal linking distance had no effect (with MIN, links are 0 px or far).
- **Engineering lessons**: the link distance must be MIN (one-way pointing, as the greedy matching) for divisions; whole movies are single connected components (thousands of objects) whose relaxation is fractional in a few places: the bundled MIP solver (SCIP) solves them (0.5–23 s), the relaxation branch-and-bound alone does not; a fallback must keep the best solution when CP-SAT finds none within the time limit (fixed: one 7,867-object component).

### Comparison with spots (mutation foci)

| | spots (NestedSpotTracker) | DiSTNet2D (cells / nuclei) |
|---|---|---|
| link cost | hand-made spine distance, ambiguous (many candidates, gaps) | learned displacement: 0 px when the prediction is right, few candidates (~1.2 per object) |
| objects | permissive segmentation, quality discriminates (P = 0.5 at quality 2.5–3, 72 % of the remaining error is unsegmented spots) | segmentation by the network, 98–99 % of candidates are true (P = 0.5 at max EDM 3.9–6.3) |
| events | no split / merge | divisions (needs MIN distance, split cost, link-multiplicity probabilities) |
| ILP vs heuristic | calibrated ILP (ILPES) beats the tuned LAP | ILP ≈ greedy; no gain beyond noise |
| where the gain is | object selection with track context (keeping faint true spots) | none from linking; gains need better segmentation (FN), e.g. segmentation alternatives generated on demand (design section "Segmentation alternatives") or a more sensitive segmentation + ILP selection |

Shared lessons: calibrated object rewards (PROBABILITY, missed / false ratio from the AOGM weights) are a safe default; compass search on few curated tracks overfits; the oracle given the segmentation tells whether a linker can help at all and should be computed first.

Next steps for DiSTNet2D: more permissive segmentation (lower *Min Max EDM Threshold* / *EDM Threshold*) with ILP object selection to recover the never-segmented nuclei (the spot case suggests this is where an ILP helps), and segmentation alternatives (split / merge hypotheses from the EDM) in the ILP instead of the SOLVE_SPLIT_MERGE post-processing.

### Second iteration: object states (split / merge), calibrated evidences, STM

What was missing in the first iteration: the ILP could only keep or discard the objects of the segmentation, while the greedy SOLVE_SPLIT_MERGE post-processing changes the segmentation; tuning on one movie and testing on the other did not transfer; only AOGM was reported.

New in the framework:
- **Object states as exclusive alternatives** (`LinkingProblem.addCoverGroup`, `setObjectCostModifiers`): an object can be absent, present as segmented, split into parts, or merged with a neighbor. A cover group is a minimal region (an atom: a part of a split object, or an unsplit object) with all the objects that contain it; at most one object of each group is kept (exactly one without object selection). Reward scale per object (a merge covers two objects, a part a fraction of one) so that alternatives covering the same region get comparable rewards; cost offset per object (cost of the hypothesis). Components contain whole groups; components with groups are solved with SCIP (CP-SAT fallback). Unit test `ILPLinkerTest.segmentationAlternatives`.
- **The tracker asks the segmenter** whether a split / merge is possible and its cost (`SegmenterSplitAndMerge`; `EDMCellSegmenter.splitInterfaceValue` / `mergeInterfaceValue`: raw normalized EDM interface value, 1 = inside a cell). DiSTNet2D *Segmentation Alternatives*: after a first linking, hypotheses around objects with a split, merge, track start or end: split of the object by the segmenter, merges with connected objects (objects in contact by the *Contact Criterion* but separated by background: the segmenter is asked to split their union), merges of the objects linked to a split / merge object; plus the **displacement split**: the pixels of an object grouped by the previous object their backward displacement points into (an under-segmented object made of two cells points into two objects; the daughters of a division all point into the mother). Rounds until no hypothesis is chosen.
- **Calibrated costs** (estimated on the training frames, `QualityCalibration` logistic fit): hypothesis cost = *Alternative Cost* − *Segmenter Cost Weight* × log-odds(correct | interface value) for splits / merges, | fraction of the smallest part for displacement splits; correct = the parts mostly overlap distinct curated objects (split), both objects overlap the same curated object (merge).
- **Calibrated link evidence** (DiSTNet2D *Calibrated Link Evidence*, `LinkingProblem.setLinkCostOffset`, `LogisticRegression` in core): P(curated link | candidate) logistic in the smallest pointing distance and the logits of the predicted single-link probabilities (forward of the source, backward of the target), fitted on candidate links of the training frames; each link costs −w·log P (never a reward: with log-odds, links became rewards and the solver added divisions and cut objects to collect them: 22 divisions for 11 curated, 17 over-segmentations). It replaces the single-link event costs; no-link / several-links probabilities remain event costs.
- **Link distance CENTER** (translated center to the center of the other object): no better than MIN here.
- Benchmark: STM metrics (`SegmentationAndTrackingMetricsObjective`, from the bacmman-ilp checkout), division precision / recall (±0 / 1 frame), tracking time, **frame split** (`CuratedTracks.splitFrames`: first halves of both movies to calibrate / tune, second halves to test), `ORACLE`, `DIFF` and `STMDIFF` diagnostics (links realized by one variant and not the other, per frame for STM).
- `CompassSearch.setMinRelativeImprovement` (0.3 %): a move must beat the noise level of the evaluation.

Findings (test = second halves of both movies, 7,125 curated nuclei, 11 divisions):
- **Segmentation first**: *EDM Threshold* 1 → 0 lowers the AOGM of both linkers by 20 % (greedy 2,774 → 2,232; oracle 2,606 → 2,121): objects are larger and match the curated ones (FN 225 → 184). *Min Max EDM*, *Laplacian Threshold*, *Min Object Size* have no effect.
- **Links**: greedy and ILP realize the same curated links but 3 (`DIFF`). The STM link difference comes from frames where the predicted link multiplicity says "no link" while the displacement points into an object: the greedy matching links (it explicitly overrides the multiplicity), the ILP paid −log P(single) on both sides and ended the tracks. The link calibration shows that, given the pointing distance, the single-link probabilities carry no information (coefficients 0.003 vs −2.0 per pixel of distance): continuations should be decided by the displacement, the multiplicity is useful for events (without its weight, no division is made).
- **Under-segmentation**: ~9 places where two nuclei are one object for a frame; the displacement split repairs about half (UnderSegmentationInter 9 → 4); the segmenter's EDM split rarely applies (single EDM maximum: 6 / 46 proposed splits correct); there is no over-segmentation to merge in these movies (merge calibration: no positive).

Untuned (calibrations only), test halves:
| method | AOGM | TRA | FN | FP | NS | ED | EA | EC | STM errors | complete tracks | divisions correct / made | tracking time |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| greedy + post-processing (EDM Threshold 0) | 2,232 | 0.9726 | 184 | 15 | 9 | 19 | 195 | 20 | 198 | 168 | 9 / 14 | 2–5 s |
| ILP, no selection | 2,221 | 0.9728 | 184 | 15 | 8 | 15 | 203 | 6 | 203 | 170 | 9 / 11 | 3–7 s |
| ILP + alternatives + merges + calibrated links, no selection (ILPANML) | 2,232 | 0.9726 | 186 | 19 | 4 | 24 | 202 | 6 | **195** | **171** | 9 / 10 | 19 s |

Tuned on the first halves (compass search, 40 evaluations, minimal relative improvement 0.3 %), test halves:
| method | tuning objective | AOGM | STM errors | STM false negative links | complete tracks | divisions correct / made |
|---|---|---|---|---|---|---|
| greedy + post-processing | – | 2,232 | 198 | 10 | 168 | 9 / 14 |
| greedy, tolerance tuned | AOGM / STM | 2,232 / 2,231 | 198 / 198 | 10 / 11 | 168 | 9 / 14 |
| ILPANML | – (2 runs) | 2,230 / 2,232 | 193 / 195 | 12 / 13 | 172 / 171 | 9 / 10 |
| ILPANML tuned | AOGM | 2,232 (defaults kept) | 195 | 13 | 171 | 9 / 10 |
| ILPANML tuned | STM | 2,234 (Track End Cost 0.55 → 3.1) | **193** | **9** | 170 | 9 / 10 |
| ILPANML tuned + post-processing | AOGM / STM | same as tuned | | | | |

The same configuration differs by ±2 AOGM / STM between runs (time-limited solves of large components): this is the noise level of the comparison.

### Conclusions of the second iteration (DiSTNet2D)

- With object states (split / merge alternatives asked to the segmenter and to the displacement maps, calibrated on curated data) and calibrated link evidence, the ILP **beats greedy matching + post-processing on STM** (193–195 vs 198 errors; under-segmentations 4 vs 9; complete tracks 170–172 vs 168; division precision 9 / 10 vs 9 / 14, same recall) and **ties it on AOGM** (2,230–2,234 vs 2,232, within the noise). The post-processing is not needed after the ILP (no change).
- The remaining error is the segmentation (184 never-segmented nuclei: 82 % of the AOGM; oracle 2,121): a linker can at most save ~110 AOGM on these movies, and the ILP already saves the reachable link errors (ED 19 → 24 / EC 20 → 6 / EA 195 → 202, NS 9 → 4).
- Tuning: with a minimal relative improvement, tuned = untuned when the objective is flat (AOGM), and a real gain is found when it is not (STM: higher track end cost). Without it, compass search moved parameters on noise and tuned was worse than untuned.
- Use of the predicted maps: displacement for links (calibrated pointing distance), for under-segmentation splits (pixel votes); link multiplicity for events only (divisions need it; for continuations it is uninformative given the displacement and, where it says "no link" against the displacement, it breaks tracks); EDM for the segmenter's split / merge interface values and the object quality.
- Speed: greedy 2–5 s, ILP 3–8 s, ILP with alternatives 8–20 s per evaluation of both test halves (2 rounds of hypotheses + SCIP on components with groups).
- Object selection is not useful here (98–99 % of the candidates are true; it removes a few small true objects that STM matches) — unlike spots.
- Next: recover the never-segmented nuclei (more permissive EDM segmentation + selection by track context, or alternatives from the EDM below the segmentation threshold); divisions into 3 (one curated case; Max. Children 2).

### Preliminary: mother machine, phase contrast (stopped; the user chose the nuclei dataset)

Setup: `Muse/DatasetMotherMachinePhaseConstrast/*_DN` (phase contrast, mother machine, curated class 1 *Bacteria*, splits allowed): held-out selection `ds_noError_eval` (`ds_noError_test` contains the same tracks; the network was trained on `ds_noError(_ext)`), 13 microchannel tracks with curated bacteria in 5 datasets (MutH_150120_DN: its eval track has no curated bacteria, skipped). Model `distnet2d_mm_phase_D3ASA16_der2` with the DiSTNet2D configuration of MutH_140115_DN class 7 (input window 5 + next, link distance tolerance 10 px, no gap, no post-processing), applied in memory to class 3 in every dataset (parent: extended microchannel crops, selection `ds_noError_eval_ext`). CPU only (TensorFlow without GPU): ~1 s / frame on the loaded machine, i.e. ~14 min per 1,000-frame track, once (Prediction Cache); re-segmenting a track from the cache takes ~20 s. AOGM with CTC weights, overlap matching.

Observations on MutH_140115_DN (1 test track of 991 frames, 4,085 curated bacteria, 403 divisions):

| linker | AOGM | TRA | FN | FP | NS | ED | EA | EC |
|---|---|---|---|---|---|---|---|---|
| greedy (configured) | 484.5 | 0.9897 | 3 | 58 | 29 | 70 | 17 | 156 |
| ILP, link distance MEAN (forward + backward) / 2 | 1,183 | 0.9748 | 10 | 38 | 29 | 29 | 338 | 364 |
| ILP, link distance MIN, calibrated object rewards | 525 | 0.9888 | 9 | 42 | 29 | 56 | 24 | 156 |
| ILP, MIN, no object selection | 484 | 0.9897 | 3 | 58 | 29 | 69 | 18 | 155 |

- **Link distance**: with MEAN, the ILP missed most divisions (EA ≈ EC ≈ 340): the forward displacement of a dividing cell (median over the mother) points into one daughter only, so the link to the other daughter is far in the forward direction. MIN (a link is possible when one of the two objects points into the other) is what the greedy matching does (one-way links), and gives the right number of divisions (419 vs 403 curated): it is the default.
- **Without object selection, the ILP reproduces the greedy result** (AOGM 484 vs 484.5): with these predictions the greedy matching is already near the optimum of the linking model; remaining errors come from the segmentation. Of the greedy AOGM, ~233 come from objects (FN × 10 + FP + NS × 5) and ~250 from links, of which EC (156, identical for all linkers) are link-type changes caused by segmentation errors around divisions (under-segmented daughters, division one frame off). Only ED + EA (~90) can be changed by the linker.
- **Object selection** (calibrated PROBABILITY reward, quality = max EDM; calibration: P = 0.5 at max EDM 6.3, slope 3.0, 99 % of candidates are true) removes 16 false objects but also 6 true ones; with CTC weights (FN = 10 FP) this is a loss on the test track, a gain on the training tracks (659 vs 706).
- **Solver**: a microchannel track is one connected component (up to ~7,000 objects, ~1.2 candidate links per object with MIN). The LP relaxation is integral except in a few places, but the fractional part is the whole component; the relaxation-based branch-and-bound re-solved the whole LP at each node (~2 s) and did not finish (> 1 h without time limit, incomplete at 30 s, CP-SAT fallback gap up to 17.6). The MIP solver bundled with OR-Tools 9.9 (SCIP, `ILPSolver.mipSolver`) now runs first on fractional parts: optimal in 0.5–23 s on these components (one reached the 30 s limit with a feasible solution). Same AOGM as the fallback here, but exact. No OR-Tools upgrade needed.
