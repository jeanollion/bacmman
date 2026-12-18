package bacmman.configuration.experiment;

import bacmman.configuration.parameters.*;
import bacmman.data_structure.dao.ZarrImageDAO;

import java.util.function.Consumer;

/**
 * Storage of the pre-processed images of ONE position: TIFF (one file per channel and frame, default) or Zarr (one
 * sharded array per channel, see {@link ZarrImageDAO}) with a chunk layout preset and an optional compression.
 * Part of the pre-processing chain ({@link PreProcessingChain}): it belongs to the pre-processing template, is
 * copied with it to the positions, and each position can have its own storage.
 * Any change frees the images of the OWNING position, so that its image DAO is re-created with the new storage
 * (nothing is freed for the template).
 */
public class PreProcessedImageStorage extends GroupParameterAbstract<PreProcessedImageStorage> {
    public final static String STORAGE_TIF = "TIFF (one file per frame)";
    public final static String STORAGE_ZARR = "Zarr (one file per channel)";
    public final static String LAYOUT_KYMOGRAPH = "Kymograph (SSD)";
    public final static String LAYOUT_KYMOGRAPH_SLOW_DISK = "Kymograph (slow disk)";
    public final static String LAYOUT_TILES = "Tiles";
    public final static String LAYOUT_FRAME = "Whole frames";
    public final static String LAYOUT_CUSTOM = "Custom";
    public final static String COMPRESSION_NONE = "NONE";
    public final static String COMPRESSION_GZIP = "GZIP";
    public final static String COMPRESSION_ZSTD = "ZSTD";

    ChoiceParameter imageStorageFormat = new ChoiceParameter("Format", new String[]{STORAGE_TIF, STORAGE_ZARR}, STORAGE_TIF, false)
        .setChoiceHints(item -> STORAGE_TIF.equals(item)
            ? "One TIFF file per (channel, frame) in &lt;position&gt;/pre_processed (default)"
            : "One Zarr v3 sharded array per channel in &lt;position&gt;/pre_processed.zarr. Regions of the images (e.g. microchannels for kymographs) can be read without reading whole frames (partial reads)")
        .setHint("Format of the pre-processed images stored by the pre-processing pipeline.<br />"
            + "Pre-processing a position writes its images in the selected format (the images stored in the other format are deleted).<br />"
            + "Existing images are not converted automatically: if the selected format has no images but the other one has, the existing images are read; to convert existing images without pre-processing again, use the \"Convert Pre-processed Images to Selected Storage\" action in the right-click menu of the positions list");
    ChoiceParameter zarrChunkLayout = new ChoiceParameter("Chunk layout", new String[]{LAYOUT_KYMOGRAPH, LAYOUT_KYMOGRAPH_SLOW_DISK, LAYOUT_TILES, LAYOUT_FRAME, LAYOUT_CUSTOM}, LAYOUT_KYMOGRAPH, false)
        .setChoiceHints(item -> {
            if (LAYOUT_KYMOGRAPH.equals(item)) return "1 x full height x 16: microchannel kymographs / narrow full-height regions, best on SSD";
            if (LAYOUT_KYMOGRAPH_SLOW_DISK.equals(item)) return "8 x full height x 16: hard disk, fewer seeks for kymographs, slower isolated frames";
            if (LAYOUT_TILES.equals(item)) return "1 x 128 x 128: regions anywhere in the frame";
            if (LAYOUT_FRAME.equals(item)) return "1 x full height x full width: whole frames only (no partial reads), like TIFF";
            return "frames per chunk, chunk height and chunk width set manually (initialized from the previously selected preset)";
        })
        .setHint("Chunk layout of the Zarr arrays (how pre-processed images are chunked on disk). Each preset defines a chunk shape: frames x height x width");
    IntegerParameter zarrFramesPerChunk = new IntegerParameter("Frames per chunk", 1).setLowerBound(1)
        .setHint("Number of frames stored in one inner chunk (CUSTOM layout)");
    IntegerParameter zarrChunkHeight = new IntegerParameter("Chunk height (0 = full)", 0).setLowerBound(0)
        .setHint("Height in pixels of the inner chunks (CUSTOM layout); 0 = full image height");
    IntegerParameter zarrChunkWidth = new IntegerParameter("Chunk width (0 = full)", 0).setLowerBound(0)
        .setHint("Width in pixels of the inner chunks (CUSTOM layout); 0 = full image width");
    ChoiceParameter zarrCompression = new ChoiceParameter("Compression", new String[]{COMPRESSION_NONE, COMPRESSION_GZIP, COMPRESSION_ZSTD}, COMPRESSION_ZSTD, false)
        .setChoiceHints(item -> {
            if (COMPRESSION_GZIP.equals(item)) return "GZIP (RFC 1952), level 1-9 (default 1): portable alternative to ZSTD";
            if (COMPRESSION_ZSTD.equals(item)) return "ZSTD, level 1-19 (default 3, recommended): smaller files, faster reads on hard disk";
            return "No compression: raw little endian chunks";
        })
        .setHint("Compression of the Zarr chunks");
    IntegerParameter zarrGzipLevel = new IntegerParameter("GZIP level", 1).setLowerBound(1).setUpperBound(9);
    IntegerParameter zarrZstdLevel = new IntegerParameter("ZSTD level", 3).setLowerBound(1).setUpperBound(19);
    IntegerParameter zarrFramesPerFile = new IntegerParameter("Frames per file", 0).setLowerBound(0)
        .setHint("Number of frames stored in one shard file; 0 = all frames of a channel in one file (default). > 0 bounds the size of each shard file (e.g. for N5 readers that load a whole shard)");
    ConditionalParameter<String> zarrCustomCond = new ConditionalParameter<>(zarrChunkLayout).setActionParameters(LAYOUT_CUSTOM, zarrFramesPerChunk, zarrChunkHeight, zarrChunkWidth);
    ConditionalParameter<String> zarrCompressionCond = new ConditionalParameter<>(zarrCompression).setActionParameters(COMPRESSION_GZIP, zarrGzipLevel).setActionParameters(COMPRESSION_ZSTD, zarrZstdLevel);
    ConditionalParameter<String> imageStorageCond = new ConditionalParameter<>(imageStorageFormat).setActionParameters(STORAGE_ZARR, zarrCustomCond, zarrCompressionCond, zarrFramesPerFile);

    /** true while the configuration is loaded from JSON or the content is copied ({@link #setContentFrom}, {@link #duplicate}):
     * the saved values win, the Custom layout is not initialized from the previously selected preset */
    boolean suppressCustomInit;
    /** layout selected before the current one: when the user switches the layout to Custom, the Custom parameters
     * are initialized from the shape of this preset (a saved Custom configuration is not re-initialized) */
    String lastPresetLayout = LAYOUT_KYMOGRAPH;

    public PreProcessedImageStorage() {
        this("Pre-processed Image Storage");
    }

    public PreProcessedImageStorage(String name) {
        super(name);
        setChildren(imageStorageCond);
        setHint("Storage of the pre-processed images of this position. Part of the pre-processing: set by default from the pre-processing template, and editable for each position");
        // changing the storage must invalidate the cached image DAO of the owning position (nothing for the template)
        Consumer<Parameter> storageListener = PreProcessedImageStorage::freeImagesOfOwner;
        imageStorageFormat.addListener(storageListener::accept);
        zarrChunkLayout.addListener(storageListener::accept);
        zarrFramesPerChunk.addListener(storageListener::accept);
        zarrChunkHeight.addListener(storageListener::accept);
        zarrChunkWidth.addListener(storageListener::accept);
        zarrCompression.addListener(storageListener::accept);
        zarrGzipLevel.addListener(storageListener::accept);
        zarrZstdLevel.addListener(storageListener::accept);
        zarrFramesPerFile.addListener(storageListener::accept);
        // switching the layout to Custom initializes the Custom parameters from the previously selected preset
        zarrChunkLayout.addListener(p -> initCustomFromPreviousPreset());
    }

    /** frees the images of the OWNING position (the parameter passed to the listener is resolved, not "this":
     * listeners are transferred by setContentFrom / duplicate). Does nothing for the template (no position) */
    private static void freeImagesOfOwner(Parameter source) {
        Position pos = ParameterUtils.getMicroscopyField(source);
        if (pos == null && source instanceof ActionableParameter) {
            // the action parameter of a ConditionalParameter has no parent: resolve the position from the conditional parameter
            Parameter cond = ((ActionableParameter<?, ?>) source).getConditionalParameter();
            if (cond != null) pos = ParameterUtils.getMicroscopyField(cond);
        }
        if (pos == null) return; // the template (or a parameter detached from any position): nothing to free
        pos.freeMemoryImages(true, true);
    }

    /** when the user switches the chunk layout to Custom, the Custom parameters (frames per chunk, chunk height,
     * chunk width) are initialized from the shape of the previously selected preset, so that Custom starts from the
     * current shape. Suppressed while a saved configuration is loaded from JSON or the content is copied
     * ({@link #suppressCustomInit}): the saved values win */
    private void initCustomFromPreviousPreset() {
        String sel = zarrChunkLayout.getSelectedItem();
        if (!LAYOUT_CUSTOM.equals(sel)) lastPresetLayout = sel;
        else if (!suppressCustomInit && !LAYOUT_CUSTOM.equals(lastPresetLayout)) {
            int ct, cy, cx;
            if (LAYOUT_KYMOGRAPH_SLOW_DISK.equals(lastPresetLayout)) { ct = 8; cy = 0; cx = 16; }
            else if (LAYOUT_TILES.equals(lastPresetLayout)) { ct = 1; cy = 128; cx = 128; }
            else if (LAYOUT_FRAME.equals(lastPresetLayout)) { ct = 1; cy = 0; cx = 0; }
            else { ct = 1; cy = 0; cx = 16; } // Kymograph (SSD), and default
            zarrFramesPerChunk.setValue((long) ct);
            zarrChunkHeight.setValue((long) cy);
            zarrChunkWidth.setValue((long) cx);
        }
    }

    @Override
    public void initFromJSONEntry(Object jsonEntry) {
        suppressCustomInit = true; // a saved Custom layout keeps its saved values
        try {
            super.initFromJSONEntry(jsonEntry);
        } finally {
            suppressCustomInit = false;
            lastPresetLayout = zarrChunkLayout.getSelectedItem();
        }
    }

    @Override
    public void setContentFrom(Parameter other) {
        suppressCustomInit = true; // the copied configuration keeps its values
        try {
            super.setContentFrom(other);
        } finally {
            suppressCustomInit = false;
            lastPresetLayout = zarrChunkLayout.getSelectedItem();
        }
    }

    @Override
    public PreProcessedImageStorage duplicate() {
        PreProcessedImageStorage res = new PreProcessedImageStorage(name);
        res.setContentFrom(this);
        transferStateArguments(this, res);
        return res;
    }

    /** @return true if the pre-processed images should be stored as Zarr arrays (one per channel) instead of TIFF files */
    public boolean useZarrStorage() {return STORAGE_ZARR.equals(imageStorageFormat.getSelectedItem());}

    public PreProcessedImageStorage setZarrStorage(boolean zarr) {
        imageStorageFormat.setSelectedItem(zarr ? STORAGE_ZARR : STORAGE_TIF);
        return this;
    }

    /** @param layout one of the chunk layout presets ({@link #LAYOUT_KYMOGRAPH}, ..., {@link #LAYOUT_CUSTOM}) */
    public PreProcessedImageStorage setZarrChunkLayout(String layout) {
        zarrChunkLayout.setSelectedItem(layout);
        return this;
    }

    /** @return the number of frames per inner chunk implied by the selected chunk layout */
    public int effectiveZarrFramesPerChunk() {
        String layout = zarrChunkLayout.getSelectedItem();
        if (LAYOUT_CUSTOM.equals(layout)) return zarrFramesPerChunk.getValue().intValue();
        if (LAYOUT_KYMOGRAPH_SLOW_DISK.equals(layout)) return 8;
        return 1;
    }

    /** @return the chunk layout / compression of {@link ZarrImageDAO} selected by the parameters */
    public ZarrImageDAO.Layout getZarrImageLayout() {
        int ct, cy, cx;
        String layout = zarrChunkLayout.getSelectedItem();
        if (LAYOUT_CUSTOM.equals(layout)) {
            ct = zarrFramesPerChunk.getValue().intValue();
            cy = zarrChunkHeight.getValue().intValue();
            cx = zarrChunkWidth.getValue().intValue();
        } else if (LAYOUT_KYMOGRAPH_SLOW_DISK.equals(layout)) {
            ct = 8; cy = 0; cx = 16;
        } else if (LAYOUT_TILES.equals(layout)) {
            ct = 1; cy = 128; cx = 128;
        } else if (LAYOUT_FRAME.equals(layout)) {
            ct = 1; cy = 0; cx = 0;
        } else { // LAYOUT_KYMOGRAPH
            ct = 1; cy = 0; cx = 16;
        }
        ZarrImageDAO.Compression compression;
        int level;
        String comp = zarrCompression.getSelectedItem();
        if (COMPRESSION_GZIP.equals(comp)) { compression = ZarrImageDAO.Compression.GZIP; level = zarrGzipLevel.getValue().intValue(); }
        else if (COMPRESSION_ZSTD.equals(comp)) { compression = ZarrImageDAO.Compression.ZSTD; level = zarrZstdLevel.getValue().intValue(); }
        else { compression = ZarrImageDAO.Compression.NONE; level = 1; }
        return new ZarrImageDAO.Layout(ct, cy, cx, zarrFramesPerFile.getValue().intValue(), compression, level);
    }
}