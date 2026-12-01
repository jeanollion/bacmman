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
| ├ Use Single-Link Probability | GLOBAL | Off (default): a link between successive frames costs only its pointing distance; the link multiplicity is used for track starts / ends (no-link probability) and divisions / merges. On: such a link also costs − log of the predicted single-link probability of both objects. Off by default because the single-link probability is unreliable where the displacements are not (image edges, see the comparison below). |
| ├ Edge Object Size | GLOBAL | Edge rule, 0 (default): off. Objects that touch the image edge and are at most this size (pixels) are small edge objects (training removes them from the labels at the crop edges: `erase_edge_cell_size`). The predicted no-link and single-link probabilities of a small edge object, and of the objects linked to it by the displacements (in that direction), are ignored: such a link costs its pointing distance, a track start / end its default cost. Set it to the training value. |
| ├ Calibrated Link Evidence | GLOBAL | Advanced, off by default. Each candidate link costs − weight × log P(true link), P logistic in the pointing distance and the logits of the single-link probabilities; replaces the single-link costs and the distance cost. Coefficients: Pointing Distance, Forward / Backward Single-Link, Intercept (to be fitted on curated links, e.g. with the benchmark), Link Evidence Weight. |
| └ Consistency Probability | GLOBAL | Advanced. Minimal predicted link-multiplicity probability for a greedy link to be kept as it is (pinned) before the global linking. |

### GREEDY
Frame-by-frame matching: objects whose predicted displacements point to each other are linked (single links, then divisions / merges, then links where the predictions are inconsistent), then objects that are still not linked are matched across gaps (Gap Closing), then the post-processing corrects split / merge events.

### GLOBAL
1. The greedy matching is done first (without post-processing).
2. Its consistent links are pinned: continuations, divisions into two and merges whose predicted link multiplicity (≥ Consistency Probability) and displacements agree in both directions, not pointed to by other objects, not split by the backward displacement, not across gaps.
3. The remaining links of the whole parent track are chosen at once by integer linear programming (ILPLinker, module `bacmman-ilp`), from the pointing distances, the link multiplicity (track start / end, division / merge; single link if Use Single-Link Probability is set) and, with Segmentation Alternatives, the split / merge hypotheses of the segmenter (2 rounds by default).

The ILPLinker is configured by DiSTNet2D (not exposed): distances in pixels with scale = Link Distance Tolerance, links up to one scale (also across gaps, with the default gap penalty), maximal gap = Gap Closing, divisions allowed, merges = Allow Merges, all objects kept, time limit 30 s per connected component.

### Which one?
On curated nuclei (`CuratedNuclei_ILP`, see `docs/distnet2d-gap-closing-night-report.md`):
- few gaps: GREEDY and GLOBAL are close (STM without edges: GREEDY 17, GLOBAL with alternatives 15–16); GLOBAL with segmentation alternatives also corrects under-segmented objects (5 of 6) and completes slightly more tracks;
- links whose link multiplicity wrongly predicts no link while the displacements agree (mostly at the image edges, 44 in the test half): GREEDY links 42, GLOBAL with the single-link probability 38 (the predicted no-link probability gives a cheap track end), GLOBAL without it (default) 44, with the same STM (see the comparison below);
- occlusions (objects missing at some frames): GLOBAL bridges more gaps (121–125 vs 105 of 141) with fewer false links;
- GLOBAL is slower (~5 s vs 2 s per 200 frames × 100 nuclei here).

### Link multiplicity at the edges: comparison (CuratedNuclei_ILP, test half, gap 0)
Curated links whose predicted link multiplicity is "no link" while both objects are segmented and the displacements agree: 44 in the test half, 42 near the edge. In most of them both objects touch the edge and the object that predicts no link is the larger one: its partner is a small edge object (median ≈ 95 px).

| Variant (GLOBAL, alternatives, merges) | STM all | STM edges excl. | null-predicted links linked | occlusions bridged (gap 3, of 141) |
|---|---|---|---|---|
| GREEDY (reference) | 241 | 17 | 42 | 105 |
| Use Single-Link Probability on | 242 | 15 | 38 | 119 |
| Use Single-Link Probability off (default) | 237 | 15 | 44 | 118 |
| Edge Object Size 150 | 238 | 15 | 43 | 119 |
| Edge Object Size 100 | 241 | 15 | 40 | – |
| Single-Link Probability off + Edge Object Size 150 | 237 | 15 | 44 | 118 |
| Calibrated Link Evidence (fitted / default coefficients) | 238 / 236 | 17 / 15 | 44 / 44 | 121 / 121 |

With the test pre-filter `FillBlackBorder` (`-Ddn.fillBlackBorder=true`: the first column of `New-04_sub10_00` is black, an acquisition artefact absent from future data; it is filled with the next column so that nuclei touch the image edge): 40 such links in the test half; linked by GREEDY 37, Single-Link Probability on: 34, on + Edge Object Size 150: 39, off (default, with or without the edge rule): 40; STM edges excl. unchanged (17 / 15). Over all frames, 67 such links, 57 with both objects touching the edge, 6 with neither: 3 small nuclei 3–4 px from the edge, and 3 links of occlusions (below).

Occlusions among them (`-Ddn.inspect`, position `cropx32y256f300`, gap 3): 56-11, hidden at frame 57 by 57-33: the predictions are correct (no link at gap 0, single link at gap 1 pointing exactly to 58-33, and conversely) and all variants link 56-11 → 58-33; the "no link" is predicted for the link of the occluder 56-33 → 57-33, both under-segmented where the nuclei overlap (78 / 77 px vs 369 / 410 curated). 67-17, hidden by 68-0: also missing from the segmentation at frame 69 (inside the object of 69-26), so the gap is 2 frames; the gap-2 displacements point 3 px from the partner, but the gap-0 / gap-1 displacements point into the object of 69-26: no variant recovers 67-17 → 70-17 (greedy links it to 71-15 and creates a false division of 69-26; GLOBAL ends it or links it to 69-26). Errors of occlusions come from the segmentation of overlapping nuclei, not from the gap predictions.

Differences of a few STM errors are within run noise (±4). On this dataset, not using the single-link probability is enough (hence the default); the edge rule alone recovers most of these links. The rows other than off / off + Edge Object Size have the single-link probability on. An object is a small edge object if its bounding box touches the image edge.

## Configurations saved before the Linking Method parameter
Post-processing and Post-processing Range were directly in the Tracking group: they are loaded into the GREEDY branch (GREEDY is selected). Configurations of the development branch with a Linking Algorithm (ILPLinker) select GLOBAL. Their Segmentation Alternatives and Calibrated Link Evidence are kept; Use Single-Link Probability takes its default (off), whereas they used the single-link probability. The parameters Linking Algorithm, Link Distance, Greedy Consistent Links and Gap Closing Before Inconsistent Links no longer exist (ignored).

## Fixes in this version
- Post-processing: the parameters of the post-processing elements (e.g. Max Track Length, Solve Split events) were ignored: each element used the default values (`TrackPostProcessing.duplicate` replaced the parameters referenced by its fields). They are now applied as configured: results of configurations whose post-processing parameters differ from the defaults change.
- Greedy tolerance linking: a candidate is linked only if it points back to the source (it was linked if it pointed into any source object).
- Gap closing with post-processing: links across gaps that tracks cannot represent are ignored with a warning (they made the post-processing fail); frames missing in a track are skipped by the contact tests; `TrackAssigner` no longer loops forever when segment linking fails.
- STM (SegmentationAndTrackingMetrics): links across gaps are not evaluated by the frame-to-frame link errors (the link errors of such frames were missing).

## Benchmark and diagnostics (`DiSTNet2DLinkingBenchmark`, test sources of `bacmman-ilp`)
Variants (the GLOBAL variants use the single-link probability unless flag `S`, as before the default changed): `G` greedy, `G0` greedy without post-processing, `ILP` global linking, flags `A` (segmentation alternatives), `M` (merges), `S` (single-link probability not used), `E` (edge rule, Edge Object Size = `-Ddn.edgeSize`, default 150), `L` (calibrated link evidence fitted on the train half), `D` (calibrated link evidence with the default coefficients), `T` (tuned on the train half). Diagnostics: `MISSED` (curated objects not segmented: border, contacts, overlap, intensity), `DIV` (curated divisions: segmentation of mother / daughters, link multiplicity, pointing distances), `CALIB` (calibration of the link multiplicity: reliability, ECE, log-loss, temperature), `ORACLE`, `DIFF:A:B`, `STMDIFF:A:B`. Options: `-Ddn.maxIntensity` (bright objects, e.g. dead nuclei, not evaluated), `-Ddn.divOverlap` (divisions matched when the result object is mostly inside the curated one), `-Ddn.occlusion=F [-Ddn.occlusionImage=true]` (synthetic one-frame occlusions: objects removed from the segmentation, or erased from the input images by the test pre-filter `SyntheticOcclusion`; bridged gaps reported), `-Ddn.nullLinks=true` (curated links predicted as no link: linked by each variant), `-Ddn.inspect=position:frame:index[:n]` (curated objects, optionally followed along their track: predicted link multiplicity and displacement targets at each gap, links made by each variant), `-Ddn.fillBlackBorder=true` (test pre-filter `FillBlackBorder`, dedicated `dn.cache`).

## Ideas (not implemented)

- **Edge features in the calibrated link evidence.** The link multiplicity is biased near the image edges: training removes small objects that touch the edges of the crops (`erase_edge_cell_size` of the distnet2d iterator), so a nucleus whose partner is a small edge object is labeled "no link". The logistic model of the Calibrated Link Evidence could include, for each object of a candidate link, its size and its edge status, or a continuous metric such as the edge contact normalized by the Feret diameter (`EdgeContact`, normalization FERET_DIAMETER), possibly interacting with the logits of the single-link probabilities. The fit would then learn to discount the link multiplicity of edge objects instead of a hand-set rule. Caveat: the model can only learn the difference between "no link because of the edge bias" and "true track end" if the curated data contain true track ends away from the edges (e.g. cell death, tracks ending in the middle of the image); without them, any edge feature is confounded with track ends in general. The same features could also enter the track start / end costs (the no-link probability), which the calibrated link evidence does not cover today.
