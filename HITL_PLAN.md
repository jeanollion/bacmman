# Human-in-the-loop (HITL) training for BACMMAN — analysis & plan (rev. 2)

Worktrees, all on branch `bacmman-hitl` / `hitl`, created from `dev`:
- `~/Dev/bacmman-hitl`
- `~/Dev/pix_mclass-hitl`
- `~/Dev/dataset_iterator-hitl`
- `~/Dev/training_scripts-hitl`

Status: **implemented (phases 0-6)**, see *Implementation status* at the end.

Example data:
- Prediction dataset `/data/Images/LJP/Irshad/IT012P_Jean`: 7 single-frame 8-bit positions, ~948×870, one of 716×692; one class `Disk`, segmented with `ProbabilityMapSegmenter`.
- Training folder `/data/Images/LJP/Irshad/Train_PixM_01`:
  - PixMClass, 2 classes (bck = OC 1, fg = OC 5, parent OC 2), 800×800 images
  - tiles 512×512, contraction 4
  - `RANDOM_CENTILES` scaling
  - batch 24, 8 workers, mixed precision
- I will work on a **copy** of the dataset to add the annotation classes and selections.

Revision 2 changes (from review):
- §3: annotations are carried by **selections** (fg / bck), and the hook is on selection add/remove.
- §3: shortcuts instead of buttons.
- §4: crop sizes are relative to the training tile / input shape.
- §5: no warning for heterogeneous shapes when tiling is on.
- §7: predictions come from the **create-object shortcut** through `ProbabilityMapSegmenter`, and validation = adding the object to the fg selection.

---

## 1. Existing components reused

| Need | Existing component | Use in HITL |
|---|---|---|
| Train in docker | `DockerTrainingWindow`: container, `/data` mount, `train.py`, stdout progress parsing | Same lifecycle; adds a HITL start/stop mode |
| Trainer plugin | `DockerDLTrainer` / `PixMClass` + `TrainingConfigurationParameter` | New optional interface `DockerDLTrainer.HumanInTheLoop` + a HITL parameter section |
| Labels | `MultiClass` feature extractor (label order = class order; 0 = not annotated → weight 0) | Labels built from the **fg/bck selections** |
| Annotation curation | Selection groups 0/1: **Shift+Z / Alt+Z** add/remove group 0, **Shift+E / Alt+E** group 1, Ctrl+Z/E toggle display (`GUI.addToSelectionActionPerformed`, `SelectionUtils`) | fg selection = active in group 0, bck selection = active in group 1 |
| Object creation from points | `CREATE` (**Ctrl+C**) → `ManualEdition.manualSegmentation` → object class manual segmenter | `ProbabilityMapSegmenter` with the HITL engine → model proposals |
| Black line | `RegionPopulation.eraseTouchingContours` (removes contact voxels on both sides = 2 px) | 1-px variant for auto contours |
| Docker prediction protocol | `DockerEngine` ↔ `predict.py` (`bdp_inputs*.h5` + `.lock` → `bdp_outputs*.h5`, `.error`, `model_specs.json`) | Same protocol, served by the training process |
| Crop prediction | `DiSTNet2D.DNManualSegmenterSplitter` (margin + `DLResizeAndScale.getOptimalPredictionBoundingBox` + per-bbox cache) | Extracted into a helper used by `ProbabilityMapSegmenter.manualSegment` |
| Training/prediction scaling consistency | `PixMClass.getDLModelMetadata` (scalers from the training configuration) | Configures the HITL `DLResizeAndScale` |
| Pause loop | `dataset_iterator.keras_callbacks.TimeWindowPause` | Pattern for the idle/pause loop |
| Deletion choke point | `SegmentedObjectEditor.deleteObjects` (core; used by delete, merge, …) | Hook that removes deleted objects from tracked selections |

Limitations found:
- `MultiChannelIterator` forces `batch_size = 1` and warns when shapes differ.
- `ProbabilityMapSegmenter.manualSegment` predicts the whole parent.
- Selections store **index paths** (`Selection.indicesString`). After a deletion with relabel, the indices of the sibling objects shift, and selections then point to the wrong objects. Selections are not updated on deletion today.
- The training script uses cosine LR to a fixed end, a fixed dataset, and export at the end.

---

## 2. Architecture

```
 BACMMAN (Java)                                                       Docker container (GPU)
 user draws objects / Ctrl+C on points (model proposals)              train.py /data --hitl
   │ curates, then Shift+Z (fg sel.) / Shift+E (bck sel.)             ├─ HITLDataset: hot-reload of samples
   ▼                                                                  ├─ fit(…, callbacks=[HITLCallback])
 Selection events (add / re-add / remove / delete) ── debounce ─┐     │   batch end: serve predictions
 HITLSession                                                    │     │   epoch end: reload samples,
  ├─ CropManager (tile-relative sizes, merge / limit overlap) ◀──┘     │     checkpoint, status.json
  ├─ SampleWriter (crop → h5; labels from selections; auto contours) ─▶ /data/hitl/samples + manifest
  ├─ status (training tab) ◀────────────────────────────────────────── status.json
  └─ HITLEngine (DLEngine) ◀──── /hitl_exchange (inputs*.h5 → outputs*.h5) ────▶ served with current weights
 ProbabilityMapSegmenter(manual seg., crop around seeds) uses HITLEngine
```

### A. The training process serves the predictions
- A Keras callback handles prediction requests in `on_train_batch_end` with the **current** weights.
- No export, no second TF process or GPU allocation, no container start; the wait is about one step plus I/O.
- Training "pauses" implicitly, because requests are handled between two batches.
- An idle loop (not enough annotations yet, paused, or stopped by the user) keeps serving predictions.
- Fallback when no session is running: SavedModel export plus the normal `DockerEngine`, which can run on CPU.

### B. A single continuous training run with a hot-reloaded dataset
- Short epochs (refresh period). New or changed samples are loaded at the end of each epoch.
- Warmup, then **constant LR**.
- Checkpoint `hitl_weights.h5` every N epochs and at stop: allows resume and SavedModel export.
- The multiprocessing enqueuer is restarted only when the dataset changes.

---

## 3. Annotation = selections (revised)

### Setup
- In the HITL section of the training tab, choose a **foreground selection** and a **background selection**.
- At session start, they are created if missing and made **active in group 0 (fg) and group 1 (bck)**, so the existing shortcuts apply:
  - **Shift+Z** = validate as foreground; **Alt+Z** = remove from foreground
  - **Shift+E** = validate as background; **Alt+E** = remove from background
  - **Ctrl+Z / Ctrl+E** = show/hide each selection
- The objects can belong to one or two object classes. Both selections must share the same parent class, which also defines the sample image (ViewField by default).
- The label comes from the selection, not from the object class. Drawn objects that are not added to a selection, and model proposals that are not validated, are **not** used for training. This prevents confirmation bias with no extra mechanism.
- Overlap priority in the labels: contour > fg > bck.

### Events (the hook)
A small `SelectionChangeListener` registry on `SelectionDAO` (core). Events are `(selection, position, objects, ADDED|READDED|REMOVED)`. They are fired by:
1. **The add operations** (`SelectionUtils.addCurrentObjectsToSelections` and the other add paths). Adding an object **already present** fires `READDED`. This is how the user commits an edit made with several actions: edit freely, then re-add (Shift+Z). The object's crop is re-exported.
2. **The remove operations** (Alt+Z / Alt+E, remove all from image, …) fire `REMOVED`.
3. **Deletion:** a hook in `SegmentedObjectEditor.deleteObjects` (core choke point, covers delete / merge).
   - For **tracked** selections only (a new `Selection` flag, set by the HITL session; behaviour of other selections is unchanged), deleted objects are removed from the selection → `REMOVED`.
   - The **index shift caused by relabel** must also be fixed: before the deletion, resolve the tracked selection's elements in the affected parents into object references; after relabel, re-encode their index strings.
   - The same remapping is applied in the other relabel paths (manual segmentation with relabel, split). Otherwise a tracked selection silently points to another object.
4. Modifying an object that is in a selection **without** re-adding it does not trigger anything: re-adding is the explicit "commit". Optional later: a "pending changes" display for the objects modified since their last add.

So yes, **a deleted annotation is removed from the training data**: its crop is re-exported without it, and a crop left with no annotation is dropped on the python side.

### Sync
- Events are **debounced** per parent (configurable delay, e.g. 2 s), so that adding many objects gives a single export.
- No buttons: syncing is automatic.
- The training tab shows the status: # fg / bck objects, # crops, epoch, loss, model version, state (waiting for minimum annotations / training / paused).
- Starting and stopping the session uses the existing training command panel. Optional shortcuts for pause/resume of the active session.

### Start criterion
Training starts once the fg selection has ≥ `minFg` objects and the bck selection has ≥ `minBck` objects. These first annotations are drawn by hand; later ones come from model proposals, validated with Shift+Z.

---

## 4. Crops — sizes relative to the training tile (revised)

The reference size **T** = the tile shape of the training configuration (tiling parameters / `input_shape`, e.g. 512×512). If tiling is off, it is the input size. All sizes are per axis, as factors of T, rounded to the network contraction:

| Parameter | Default | Meaning |
|---|---|---|
| `fullImageMaxFactor` | 2.0 | Parent ≤ 2T on every axis → the whole parent is one sample (example data, ~948×870 with T = 512, → whole images) |
| `minCropFactor` | 1.0 | Minimum crop size = T, so that random tiling with zoom works (zoom range > 1 needs slightly more than T; this is accounted for) |
| `maxCropFactor` | 2.0 | Maximum crop size for merging |
| `marginFactor` | 0.125 | Margin around annotations (64 px for T = 512) |
| `mergeSlack` | 1.3 | Merge only if the union adds ≤ 30 % of area compared with the two separate crops |
| `maxOverlap` | 0.25 | Maximum overlap fraction of a new crop with existing ones |

Algorithm (per parent; crops have an id and a version and are persisted in `hitl/crops.json`), for the bbox `A` of the changed annotations dilated by the margin:
1. A ⊆ an existing crop → re-export that crop (new version).
2. Merge with the crops that intersect A or lie within the margin, if `size(U) <= maxCrop` and `area(U) <= mergeSlack × area(A ∪ C)`. Then cascade.
3. Otherwise, create a new crop covering the uncovered part of A, enlarged to `minCrop`, at the feasible position that minimizes overlap (≤ `maxOverlap`).
4. Clamp to the parent. A parent smaller than T is padded on the python side.
5. A crop with no annotation left → deleted.

This is pure `BoundingBox` geometry, fully unit-tested.

---

## 5. dataset_iterator: heterogeneous sizes (revised)

- When tiling with a fixed tile shape is set, heterogeneous shapes are supported: **no warning, no `batch_size = 1`**.
  - In `_get_batch_by_channel`, the batch indices are grouped by image shape.
  - Augmentation, elastic deform and tiling run per group, then the resulting tiles (all of shape T) are concatenated.
  - The warning and the batch size 1 remain only **without** tiling.
- Images smaller than the tile are padded: inputs in mirror mode; labels/masks with 0 = unannotated → weight 0.
- Dynamic datasets: add/replace/remove groups in the `DatasetIO`, plus `MultiChannelIterator.refresh()`, which recomputes lengths, offsets, the index array and the class counts (loss weights).
- `tile_at_open` is an optional mode only.
- Intensity scaling may follow the growing dataset (OK per review). `RANDOM_CENTILES`, used in the example, is per image anyway.

---

## 6. Automatic contours (unchanged)

- `RegionPopulation`: a 1-px interface between touching instances (contact voxels of one side only).
- Option "contours from instances" in `MultiClass` and in the HITL sample writer: the instances are the objects of the fg selection. Label 3 overwrites fg on the interfaces. Outer border optional, off by default.
- PixMClass: "Automatic contours" boolean → 2 selected classes/selections, `n_classes = 3`.

---

## 7. Predictions → proposals (revised)

- **Trigger:** the user points objects (multipoint tool) and presses **Ctrl+C** (`CREATE`). `ManualEdition.manualSegmentation` calls the manual segmenter of the fg object class.
- **Segmenter:** `ProbabilityMapSegmenter` (no new segmenter unless it proves necessary). Two changes:
  1. **Crop prediction:** new parameter "Manual segmentation margin", **0 = whole parent**, which keeps the old behaviour (legacy).
     - `manualSegment` predicts only on `getOptimalPredictionBoundingBox(bbox(seeds) + margin)`, i.e. at least one tile.
     - It caches the prediction per (parent, bbox, model version), so several clicks in the same area don't predict again.
     - This uses the helper extracted from DiSTNet2D.
  2. **Model output channel:** set to the fg class (e.g. channel 1 with 2 classes: bck, fg). Touching objects are separated by the watershed on the fg probability, which is low on the contours.
- **Engine:** new `DLEngine` plugin `HITLEngine` with the same file protocol as `DockerEngine`. It targets the exchange dir of the active session found through `Core`.
  - Without a session: an error message, or optionally a fallback to the last exported model.
  - At session start, if the fg class manual segmenter is not configured, BACMMAN offers to set it: `ProbabilityMapSegmenter(model = HITLEngine)`, input scaling from `getDLModelMetadata`, output channel = fg.
- **Validation:** the created objects are not in any selection. The user corrects them with the usual tools (split, merge, erase, draw), then presses **Shift+Z** to validate them as foreground. Pointing the background and adding it with Shift+E works the same way.
- Optional later: a "validate crop as dense" shortcut that adds to the bck selection the area of the crop not covered by the fg objects.

---

## 8. Parameters — HITL section of the training tab

Shown only if the trainer implements `DockerDLTrainer.HumanInTheLoop`:
- **Selections:** foreground selection, background selection (+ auto contours, in PixMClass).
- **Start:** min # fg objects, min # bck objects.
- **Crops (factors of T):** full-image max, min crop, max crop, margin, merge slack, max overlap.
- **Training:** steps per epoch (refresh period), constant LR, checkpoint period, workers.
- **Sync:** debounce delay.
- **Prediction:** `IN_TRAINING_PROCESS` (default) | `CPU_CONTAINER`.

---

## 9. Generic interface

```java
interface DockerDLTrainer.HumanInTheLoop {
  int[] getHITLSelectionsObjectClasses();      // fg/bck selections' OC, same parent class
  void writeSample(SegmentedObject parent, BoundingBox crop, Map<String, Selection> labelSelections, IHDF5Writer w);
  void configureManualSegmenter(Experiment xp, DLModelMetadata md);   // ProbabilityMapSegmenter + HITLEngine
  boolean canStartTraining(HITLStats s);
}
```

- Python: the generic HITL code (dataset watcher, callback, exchange, status/control files) goes in `training_core` / `dataset_iterator`.
- `training_pixmclass.py --hitl` provides only `init_iterator` and the model.

Exchange in the working dir:
- `hitl/samples/crop_<id>_v<k>.h5` + `manifest.json` (written to tmp, then renamed)
- `status.json`
- `control.json`
- `/hitl_exchange` (bind mount of `/dev/shm/<uuid>` when available)

---

## 10. Phases

0. **dataset_iterator** (`hitl` branch): heterogeneous shapes with tiling (no warning), padding, dynamic add/remove + `refresh()`. Tests on `train_dataset_frontier.h5` + synthetic crops of various sizes.
1. **Auto contours** (Java): 1-px interface + `MultiClass` option + PixMClass parameter. Unit test.
2. **Selection events + tracked selections:** listener registry, READDED, deletion hook, **index remapping after relabel**. Unit tests on an in-memory dataset.
3. **CropManager** (tile-relative) + SampleWriter. Unit tests.
4. **Python HITL mode** (`training_scripts` / `dataset_iterator` `hitl` branches): watcher, `HITLCallback`, idle loop, constant LR. Dev dockerfile with `pip install -e` of the mounted repos. Tested with a fake producer.
5. **Java HITLSession + HITLEngine + parameter section + status in the training tab.**
6. **`ProbabilityMapSegmenter` crop prediction** (helper extracted from DiSTNet2D) + configuration offer at session start. End-to-end test on a copy of IT012P_Jean.
7. Resume, SavedModel export, CPU fallback, docs.

## 11. Risks / to check
- Relabel paths other than deletion (manual seg. with relabel, split, merge): all of them must remap tracked selections (phase 2 inventories them).
- TF retracing with variable crop sizes: pad to a few size buckets (multiples of the contraction).
- Class weights and `NonVoidIterator` recomputed on refresh; extreme imbalance at the start.
- No validation set by default in HITL (optional hold-out later).
- 8 workers + shared memory: restarting the enqueuer on each refresh must stay cheap. Otherwise, refresh less often or use fewer workers in HITL.

---

## Implementation status (rev. 3)

Decisions from review: predictions use `ProbabilityMapSegmenter.manualSegment` with a margin (DiSTNet2D-like), and the engine is a `DockerEngine` in *human-in-the-loop* mode, set automatically on the foreground class manual segmenter when a session starts (no separate engine plugin). The example dataset is modified in place.

| Phase | Where | What |
|---|---|---|
| 0 | dataset_iterator `hitl` | heterogeneous shapes with fixed-shape tiling (no warning, batch kept, per-shape groups), padding of small images, `MultiChannelIterator.refresh()`, NaN stride fix when image == tile |
| 1 | bacmman | `RegionPopulation.drawInterfaceContours` (1 px, one side), `MultiClass` "Contours from instances", PixMClass "Automatic Contours" |
| 2 | bacmman core | `SelectionTracker`: tracked selections (persisted flag), ADDED / READDED / REMOVED events, deleted objects removed (before relabel), index-path remapping in `SegmentedObject.relabelChildren` |
| 3 | bacmman core / dl | `CropManager` (tile-relative), `HITLSession` (debounced sync, one .h5 per crop version, atomic manifest) |
| 4 | dataset_iterator / training_scripts `hitl` | `dataset_iterator.hitl` (HITLDatasetIO, PredictionServer, HITLControl, callback); `training_pixmclass.py --hitl` |
| 5 | bacmman dl / gui | `HumanInTheLoopTrainer` (PixMClass), `HITLParameters` section, `DockerEngine` HITL mode, training tab: right-click on *Start* → *Start Human-in-the-loop training*, *Stop* = graceful stop (weights saved) |
| 6 | bacmman dl | `ProbabilityMapSegmenter`: *Manual Segmentation Margin* (0 = legacy whole-image prediction), `configure(...)` |

Dev image: `training_scripts-hitl/dockerfiles/build_hitl_dev.sh [tf version]` builds `pixmclass:hitldev-<tf>` from the local hitl worktrees; select it as *Docker Image* in the training configuration.
