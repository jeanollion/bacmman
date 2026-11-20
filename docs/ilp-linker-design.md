# ILP Linker — design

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
