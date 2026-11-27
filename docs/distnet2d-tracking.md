# DiSTNet2D tracking: greedy and global linking

## Parameters (group Tracking)

| Parameter | Used by | Description |
|---|---|---|
| Link Distance Tolerance | both | Two objects are linked when the center of one, translated by its predicted displacement, falls into the other (within this distance, in pixels). GLOBAL: distance scale of the linking costs; candidate links up to this distance, also across gaps. |
| Gap Closing | both | Maximal number of missing frames in a track. The model must be exported with at least this number of gaps. Leave 0 if no gaps are expected. |
| Contact Criterion | both | Contact between two objects (post-processing, segmentation alternatives). |
| Growth Rate range | both | Size ratio range used by the greedy matching and the post-processing. |
| **Linking Method** | | **GREEDY** (default, unchanged behavior) or **GLOBAL**. |
| ├ Post-processing, Post-processing Range | GREEDY | Correction of split / merge inconsistencies after the matching (SOLVE_SPLIT_MERGE, SOLVE_SUCCESSIVE_DIVISIONS). |
| ├ Allow Merges | GLOBAL | Two objects can be linked to the same next object (e.g. under-segmentation at the next frame). Divisions are always allowed. Default: yes. |
| ├ Segmentation Alternatives | GLOBAL | The global linking can split an object or merge it with a neighbor (hypotheses from the segmenter, costs from calibrated interface values). Replaces the post-processing. Default: yes. Advanced: Alternative Cost, Segmenter Cost Weight, Calibration, Rounds. |
| └ Consistency Probability | GLOBAL | Advanced. Minimal predicted link-multiplicity probability for a greedy link to be kept as it is (pinned) before the global linking. |

### GREEDY
Frame-by-frame matching: objects whose predicted displacements point to each other are linked (single links, then divisions / merges, then links where the predictions are inconsistent), then objects that are still not linked are matched across gaps (Gap Closing), then the post-processing corrects split / merge events.

### GLOBAL
1. The greedy matching is done first (without post-processing).
2. Its consistent links are pinned: continuations, divisions into two and merges whose predicted link multiplicity (≥ Consistency Probability) and displacements agree in both directions, not pointed to by other objects, not split by the backward displacement, not across gaps.
3. The remaining links of the whole parent track are chosen at once by integer linear programming (ILPLinker, module `bacmman-ilp`), from the pointing distances, the link multiplicity (track start / end, single link, division / merge) and, with Segmentation Alternatives, the split / merge hypotheses of the segmenter (2 rounds by default).

The ILPLinker is configured by DiSTNet2D (not exposed): distances in pixels with scale = Link Distance Tolerance, links up to one scale (also across gaps, with the default gap penalty), maximal gap = Gap Closing, divisions allowed, merges = Allow Merges, all objects kept, time limit 30 s per connected component.

### Which one?
On curated nuclei (`CuratedNuclei_ILP`, see `docs/distnet2d-gap-closing-night-report.md`):
- few gaps: GREEDY and GLOBAL are close (STM without edges: GREEDY 17, GLOBAL with alternatives 15–16); GLOBAL with segmentation alternatives also corrects under-segmented objects (5 of 6) and completes slightly more tracks;
- links whose link multiplicity wrongly predicts no link while the displacements agree (mostly at the image edges, 44 in the test half): GREEDY links 42, GLOBAL 38 (the predicted no-link probability gives a cheap track end). The removed option Calibrated Link Evidence (link cost from a logistic model of the pointing distance, fitted on curated links, which gave almost no weight to the single-link probabilities) linked all 44, with the same STM;
- occlusions (objects missing at some frames): GLOBAL bridges more gaps (121–125 vs 105 of 141) with fewer false links;
- GLOBAL is slower (~5 s vs 2 s per 200 frames × 100 nuclei here).

## Configurations saved before the Linking Method parameter
Post-processing and Post-processing Range were directly in the Tracking group: they are loaded into the GREEDY branch (GREEDY is selected). Configurations of the development branch with a Linking Algorithm (ILPLinker) select GLOBAL. The parameters Linking Algorithm, Link Distance, Calibrated Link Evidence, Greedy Consistent Links and Gap Closing Before Inconsistent Links no longer exist (ignored).

## Fixes in this version
- Post-processing: the parameters of the post-processing elements (e.g. Max Track Length, Solve Split events) were ignored: each element used the default values (`TrackPostProcessing.duplicate` replaced the parameters referenced by its fields). They are now applied as configured: results of configurations whose post-processing parameters differ from the defaults change.
- Greedy tolerance linking: a candidate is linked only if it points back to the source (it was linked if it pointed into any source object).
- Gap closing with post-processing: links across gaps that tracks cannot represent are ignored with a warning (they made the post-processing fail); frames missing in a track are skipped by the contact tests; `TrackAssigner` no longer loops forever when segment linking fails.
- STM (SegmentationAndTrackingMetrics): links across gaps are not evaluated by the frame-to-frame link errors (the link errors of such frames were missing).

## Benchmark and diagnostics (`DiSTNet2DLinkingBenchmark`, test sources of `bacmman-ilp`)
Variants: `G` greedy, `G0` greedy without post-processing, `ILP` global linking, flags `A` (segmentation alternatives), `M` (merges), `T` (tuned on the train half). Diagnostics: `MISSED` (curated objects not segmented: border, contacts, overlap, intensity), `DIV` (curated divisions: segmentation of mother / daughters, link multiplicity, pointing distances), `CALIB` (calibration of the link multiplicity: reliability, ECE, log-loss, temperature), `ORACLE`, `DIFF:A:B`, `STMDIFF:A:B`. Options: `-Ddn.maxIntensity` (bright objects, e.g. dead nuclei, not evaluated), `-Ddn.divOverlap` (divisions matched when the result object is mostly inside the curated one), `-Ddn.occlusion=F [-Ddn.occlusionImage=true]` (synthetic one-frame occlusions: objects removed from the segmentation, or erased from the input images by the test pre-filter `SyntheticOcclusion`; bridged gaps reported), `-Ddn.nullLinks=true` (curated links predicted as no link: linked by each variant).
