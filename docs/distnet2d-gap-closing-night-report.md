# DiSTNet2D: greedy vs ILP, gap closing (night of 2026-11-26/27)

**Correction (2026-11-27):** in the benchmark of that night, variant flags were parsed letter by letter and `L` meant *Calibrated Link Evidence*: the variants named ILPNML, ILPANML and ILPANMLK had it enabled (and "ILPANMLL" was the same variant as ILPANML). So the differences attributed below to merges (`M`: ILPN vs ILPNML, ILPANK vs ILPANMLK) are differences of merges + calibrated link evidence, and the comparison "calibrated link evidence: no gain" compared a variant with itself. Re-run without calibrated link evidence (new parameters): merges change almost nothing (STM without edges 16 vs 15); the calibrated link evidence is what links the curated links predicted as no link (44 / 44 vs 38 / 44), with the same STM.

Dataset `CuratedNuclei_ILP` (positions #1 and #2, train/test split by frames), model `dn_nuc_spy650_lmp05f0_nonorm_lm-relu32_initw` (re-exported with gaps 0..3), config saved with Coverage Factor 3, EDM Threshold 0, Min Max EDM Threshold 1, Min Object Size 20. All numbers are on the test half; dead (hyper-fluorescent, mean intensity >= 5000) nuclei are excluded from the evaluation. "edges excluded": STM without objects whose edge contact is >= 25 % of their Feret diameter. Run noise is about ±4 STM errors.

Variant names: G greedy (+ post-processing), G0 greedy without post-processing, ILP… global linking with: N no object selection, A segmentation alternatives, M merges allowed, K greedy-first (consistent greedy links pinned).

## Bugs found and fixed

All on the greedy gap-closing path (Gap Closing > 0), which explains why greedy gap closing did not work:

1. **Track post-processing failed with links across gaps** (`Track.getTracks`): a gap link to an object in the middle of another track, or next tracks starting at different frames (a daughter reached across a gap), threw an exception. Such links are now ignored with a warning (`Track.canLink`).
2. **Infinite loop** in `TrackAssigner.assign` (used by the post-processing and by STM): it repeated segment linking while objects were unassigned; when linking failed (LAP "duplicate assignment") nothing changed. It now stops on failure or after 10 iterations (partial assignment, warning). A run wrote 2.8 GB of the same error before this fix.
3. **Post-processing assumed no gap inside a track**: `gapBetweenTracks`, `tracksInContact` (DiSTNet2D) and the fragment merging of `Track` called `getObject(f).getRegion()` on frames missing in a track (NullPointerException). Missing frames are skipped.
4. **STM failed on frames with gap links**: its frame-to-frame link errors built graphs that included the other object of a gap link, outside the two frames; the link errors of the frame were then not computed (logged, silently missing from the score). Links across gaps are now excluded from the frame-to-frame link errors. Earlier gap-closing STM numbers were biased by this.
5. **Greedy tolerance linking bug** (affects gap 0 too): when the center of a source translated by its displacement fell near a candidate (within Link Distance Tolerance), the candidate was linked if its own backward displacement fell into *any* source object, even another one. It now requires the candidate to point back to the source. Gap 0, edges excluded: STM 22 → 17 (missed links 10 → 6, false links 3 → 2).

Tests: TrackPostProcessingTest, TrackGraphComparisonTest, ILPLinkerTest, DistanceTrackerPipelineTest pass.

## Synthetic occlusion test

`-Ddn.occlusion=0.03 -Ddn.occlusionImage=true`: 3 % of the eligible curated nuclei (single previous and next at adjacent frames, > 20 px from the edges, not adjacent to another occluded nucleus) are erased from the input images (painted with the 20 % quantile of the image, test-only track pre-filter `SyntheticOcclusion`) before prediction: the network does not see them, as in a real occlusion. 141 occlusions in the test half, none segmented. "Bridged": the object of the curated previous nucleus is linked to the object of the curated next nucleus. (Without `occlusionImage`, only the segmented object is removed and the network still sees the nucleus: greedy 134/140, ILP 139/140 at gap 1.)

## Option: Gap Closing Before Inconsistent Links (greedy; removed afterwards, see docs/distnet2d-tracking.md)

Consistent links between successive frames, then gap closing, then the remaining links among the objects that are still unlinked. On occlusions it bridges a few more gaps (105 → 111 with the tolerance fix) with fewer false links, but on the real data it misses more links between successive frames (gap 3, edges excluded: 19 → 22). Removed.

## ILP gap parameters (occlusions, gap 3)

Defaults are best: Max. Gap Distance 2 scales (instead of 1): 125 → 121 bridged; no gap penalty / gap cost: ILPNML prefers skipping frames (154 missed successive links, 114 bridged); Track Start / End Cost: no effect (the link multiplicity replaces them). Merges off (ILPN, ILPANK): slightly fewer bridged on occlusions (123 / 119 vs 125 / 121) but better on the real data (see final table).

## Edges

- Link errors at the edges are few (all objects vs edges excluded: greedy 9 vs 6 missed links).
- The edge error is segmentation: ~222 curated edge nuclei are never segmented. A permissive segmentation (Min Object Size 5, Min Max EDM Threshold 0) gives no candidate for them either (489 vs 491 curated nuclei with no overlapping object): the model predicts no foreground there, so the ILP cannot select them. This comes from training (small edge-touching objects removed from the labels): it would need the training to keep them, or to exclude them from the loss rather than label them background.
- Link multiplicity at the edges: of the curated single links predicted "no link" (133 backward, 124 forward), 70 % have a partner that is not segmented (the case above); in 30 % (35 / 33) the partner is segmented and the displacements point exactly to it: the ILP (and greedy) link these anyway, link errors at the edges stay low.

## Link multiplicity calibration and how to calibrate at training

Away from the edges the new model is nearly calibrated (ECE ≈ 0.001, log-loss 0.0046 → 0.0033 with temperature T = 1.7); with the edges T ≈ 2.3 (the null-link errors above). The loss is a focal cross-entropy (γ = 2) with automatic class balancing (max weight 50): both depart from plain cross-entropy, the only one of the three that is calibrated in expectation. To get calibrated probabilities at training:
- class weights shift the learned posterior: p'_k ∝ w_k p_k, so p_k ∝ p'_k / w_k (exact for cross-entropy): either train without class weights, or divide by the weights at inference (can be done in DiSTNet2D Java if the weights are exported);
- focal loss under-weights confident examples: γ = 0 (plain cross-entropy) for the link multiplicity head, or a temperature fitted on a validation set after training (one scalar, can be stored with the model);
- label noise at the edges (partners removed from the labels): mask the loss near crop / image borders, or compute the labels before removing small edge objects;
- the pinning ("greedy consistent links") then works with a meaningful Consistency Probability.

## Final results (all fixes)

Real data, test half. STM errors (all objects / edges excluded), false / missed links with edges excluded, complete tracks with edges excluded, divisions matched (of 11, ±1 frame), splits by tracking (correct / total; 7 under-segmented objects):

| Gap 0 | time | STM all | STM edges excl. | false / missed links | complete tracks | divisions | splits |
|---|---|---|---|---|---|---|---|
| G | 1.9 s | 243 | 17 | 2 / 6 | 95 / 102 | 10 (10) | 0 / 0 |
| ILPN | 2.6 s | 251 | 21 | 2 / 10 | 94 / 102 | 10 (11) | 0 / 0 |
| ILPNML | 2.7 s | 246 | 22 | 3 / 10 | 94 / 102 | 10 (11) | 0 / 0 |
| ILPANK | 6.7 s | 243 | **16** | 4 / 6 | 97 / 102 | 10 (11) | 5 / 6 |
| ILPANMLK | 6.5 s | **238** | 17 | 5 / 6 | 97 / 102 | 10 (11) | 5 / 6 |

| Gap 3 | time | STM all | STM edges excl. | false / missed links | complete tracks | divisions | splits |
|---|---|---|---|---|---|---|---|
| G | 3.4 s | 243 | **17** | 2 / 6 | 95 / 102 | 10 (10) | 0 / 0 |
| ILPN | 6.4 s | 254 | 25 | 1 / 15 | 94 / 102 | 10 (11) | 0 / 0 |
| ILPNML | 6.8 s | 247 | 23 | 2 / 12 | 94 / 102 | 10 (11) | 0 / 0 |
| ILPANK | 10.3 s | 247 | 20 | 3 / 10 | 95 / 102 | 10 (11) | 4 / 5 |
| ILPANMLK | 10.3 s | **240** | 19 | 4 / 8 | 95 / 102 | 10 (11) | 4 / 5 |

Synthetic occlusions in the images (141, gap 3). Bridged / previous linked elsewhere / next linked from elsewhere; STM counts the erased nuclei as missed, complete tracks are therefore low:

| Occlusions, gap 3 | STM all | STM edges excl. | false / missed links | bridged | prev. elsewhere | next elsewhere |
|---|---|---|---|---|---|---|
| G | 409 | 182 | 24 / 11 | 105 | 18 | 22 |
| ILPN | 419 | 190 | 19 / 25 | 123 | 10 | 13 |
| ILPNML | 408 | 185 | 16 / 23 | **125** | 10 | 11 |
| ILPANK | 415 | 185 | 18 / 21 | 119 | 11 | 14 |
| ILPANMLK | 404 | **181** | 15 / 20 | 121 | 11 | 12 |

Before the fixes, greedy on the same occlusions: 100 bridged, STM 205 (edges excluded), 37 false links.

## Conclusions

- Greedy gap closing works now (it failed in the post-processing, looped in TrackAssigner, and its tolerance linking was wrong); on the real data gap closing changes nothing for greedy (few gaps), on occlusions it bridges 105 / 141.
- On the real data (few gaps), greedy with the tolerance fix is as good as the ILP away from the edges (17 vs 16–17); the ILP with segmentation alternatives (A) adds correct splits of under-segmented objects (5 / 6) and complete tracks (97 vs 95); ILPANMLK has the fewest errors with all objects (238). At gap 3 the ILP loses a little (more missed links between successive frames): gap closing should only be enabled when gaps are expected.
- With occlusions the ILP bridges more gaps (121–125 vs 105) and makes fewer false links (15–19 vs 24); its default gap parameters are the best tested.
- Edges: the ILP cannot recover the nuclei that the model does not segment at the edges (training labels); link errors at the edges are already low.

## Possible next steps

- Remaining ILP occlusion failures (~10 neighbors linked to another object): inspect them (pointing distances of the wrong link vs the gap link).
- Training: calibrated link multiplicity (see above), small edge objects kept or excluded from the loss.
- Gap Closing Before Inconsistent Links: not useful as is (kept off); could be restricted to objects whose link multiplicity predicts a gap.
