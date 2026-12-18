/*
 * Copyright (C) 2018 Jean Ollion
 *
 * This File is part of BACMMAN
 *
 * BACMMAN is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * BACMMAN is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with BACMMAN.  If not, see <http://www.gnu.org/licenses/>.
 */
package bacmman.data_structure.dao;

import bacmman.image.BoundingBox;
import bacmman.image.BlankMask;
import bacmman.image.Image;
import bacmman.image.ImageByte;
import bacmman.image.ImageDouble;
import bacmman.image.ImageFloat;
import bacmman.image.ImageFloat16;
import bacmman.image.ImageFloat16Scale;
import bacmman.image.ImageFloat8Scale;
import bacmman.image.ImageFloatU8Scale;
import bacmman.image.ImageInt;
import bacmman.image.ImageShort;
import bacmman.image.PrimitiveType;
import bacmman.utils.Utils;
import com.github.luben.zstd.Zstd;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntPredicate;
import java.util.function.IntSupplier;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;

/**
 * Storage of pre-processed images as a Zarr v3 sharded store: one array per channel
 * ({@code <outputDir>/<position>/pre_processed.zarr/c00}, {@code c01}, ...), shape (T, Z, Y, X),
 * dimension names ["t","z","y","x"], regular chunk grid with shard shape = chunk_grid shape and
 * inner chunks (ct, 1, cy, cx) inside a {@code sharding_indexed} codec (index at the start of each
 * shard file, no crc32c), optional gzip/zstd compression of the inner chunks.
 *
 * <p>Writing: the array is created lazily on the first write of a channel (T = 1 for single-frame
 * channels, otherwise the position frame number supplied at construction; Z/Y/X and the data type
 * from the first image). Writing an image with a different size/type (or a frame out of range) logs
 * a warning and recreates the channel array. Uncompressed: every chunk has a fixed offset
 * (index size + chunk index * chunk bytes), frames are written in place (re-writing a frame
 * overwrites the same bytes, file size unchanged). Compressed with one frame per chunk: chunks are
 * appended under a per-shard lock (a frame's chunks in one append), then the frame's index entries
 * are updated. Compressed with more than one frame per chunk: the frames of a chunk block are
 * buffered in memory ({@link #writeBuffers}) and the block is compressed and appended once when all
 * its frames are written, or on {@link #flush()} (incomplete blocks: the frames not buffered yet are
 * zero-filled and not reported as written). In both compressed cases re-writing a frame appends new
 * chunks and the old bytes become dead space (allowed by the spec); {@link #flush()} reclaims it by
 * compacting the shards ({@link #compactShard}): the live chunks of a shard whose dead space is more than a
 * threshold fraction of its file size are rewritten contiguously (raw compressed bytes) in a temporary file
 * that atomically replaces the shard (the cached channels of the shard are retired, not closed: reads may be
 * in flight). eraseAll / channel recreation delete the files. The frames of a chunk block share its index
 * entries: for multi-frame chunks the written state of each frame is tracked in the
 * {@code written_frames} attribute of the array attributes (a frame never written reads as missing).
 *
 * <p>Reading: one FileChannel per shard file is kept open (positional IO, thread-safe) and closed in
 * {@link #freeMemory()}. A frame whose index entries are empty reads as missing
 * ({@link FileNotFoundException}), as a missing TIFF file does in {@link LocalTIFImageDAO}.
 * Per-frame encoding parameters (scale / value offset of ImageFloat16Scale, ImageFloat8Scale,
 * ImageFloatU8Scale) are stored in the array attributes and updated (atomic rewrite of zarr.json)
 * under a lock when a frame is written.
 */
public class ZarrImageDAO implements ImageDAO {
    final private static Logger logger = LoggerFactory.getLogger(ZarrImageDAO.class);

    public enum Compression { NONE, GZIP, ZSTD }

    /** chunk layout + compression, derived from the pre-processing configuration parameters */
    public static class Layout {
        public final int framesPerChunk; // ct >= 1
        public final int chunkHeight;    // cy, 0 = full height
        public final int chunkWidth;     // cx, 0 = full width
        public final int framesPerFile;  // st, 0 = all frames of the channel in one shard file
        public final Compression compression;
        public final int compressionLevel;
        public Layout(int framesPerChunk, int chunkHeight, int chunkWidth, int framesPerFile, Compression compression, int compressionLevel) {
            if (framesPerChunk<1) throw new IllegalArgumentException("frames per chunk must be >= 1");
            if (chunkHeight<0) throw new IllegalArgumentException("chunk height must be >= 0");
            if (chunkWidth<0) throw new IllegalArgumentException("chunk width must be >= 0");
            if (framesPerFile<0) throw new IllegalArgumentException("frames per file must be >= 0");
            if (compression==null) throw new IllegalArgumentException("compression is null");
            this.framesPerChunk = framesPerChunk;
            this.chunkHeight = chunkHeight;
            this.chunkWidth = chunkWidth;
            this.framesPerFile = framesPerFile;
            this.compression = compression;
            this.compressionLevel = compressionLevel;
        }
    }

    public static final String STORE_DIR_NAME = "pre_processed.zarr";

    final String position;
    final String directory;
    final IntPredicate isSingleFrameChannel;
    final IntSupplier frameNumber;
    final Layout layout;

    final Map<Integer, Channel> channels = new ConcurrentHashMap<>();

    /** memory bounds (settable for tests) and test hooks */
    final private static long DEFAULT_WRITE_BUFFER_LIMIT = 256L * 1024 * 1024;
    final private static long DEFAULT_READ_CACHE_LIMIT = 32L * 1024 * 1024; // per DAO (one per position): a block of 8 full frames of 2500 x 400 uint16 is ~16 MB
    final private static double DEFAULT_COMPACTION_MIN_DEAD_FRACTION = 0.1;
    long writeBufferLimit = DEFAULT_WRITE_BUFFER_LIMIT; // max buffered bytes per DAO: the oldest incomplete blocks are flushed above it
    long readCacheLimit = DEFAULT_READ_CACHE_LIMIT;     // max decoded (decompressed) chunk bytes per DAO (LRU)
    double compactionMinDeadFraction = DEFAULT_COMPACTION_MIN_DEAD_FRACTION; // min dead-space fraction of a compressed shard that triggers its compaction on flush (settable for tests)
    long bufferSeq; // insertion order of the write buffers (each channel's lock), for the memory bound eviction
    final AtomicLong chunkDiskReads = new AtomicLong(); // chunks decompressed from disk (test hook: read cache)
    /** LRU cache of the decoded chunks of compressed reads (key: channel / shard / chunk index in the shard):
     * reading a frame of a multi-frame chunk decompresses the whole chunk, and a kymograph reads consecutive frames
     * of the same chunk. Guarded by the map itself; invalidated when a chunk is rewritten */
    final LinkedHashMap<String, byte[]> decodedChunks = new LinkedHashMap<String, byte[]>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            return cacheBytes > readCacheLimit;
        }
    };
    long cacheBytes; // guarded by decodedChunks
    /** incremented by every invalidation (guarded by decodedChunks): a chunk decoded from index entries read before an
     * invalidation may be stale and is not cached (a reader racing a re-write must not cache the old bytes) */
    long cacheEpoch;

    /** per-channel state: lock for creation/recreation and attribute updates, cached layout, open shard files */
    static class Channel {
        final Object lock = new Object();
        volatile ArrayInfo info;
        volatile Double[] frameScale;  // per-frame encoding scale (encoded types), guarded by lock for writes
        volatile Double[] frameOffset; // per-frame encoding value offset (ImageFloat16Scale)
        final Map<Integer, FileChannel> shardFiles = new HashMap<>(); // guarded by shardFilesLock
        final Object shardFilesLock = new Object();
        final Map<Integer, Object> shardLocks = new HashMap<>(); // append locks, guarded by shardFilesLock
        final Set<Integer> writableShards = new HashSet<>(); // shards whose cached channel is read-write, guarded by shardFilesLock
        final List<FileChannel> retiredShardFiles = new ArrayList<>(); // read-only channels replaced by read-write ones, guarded by shardFilesLock
        boolean storedArrayChecked; // first write through this DAO: stored frame count / layout compared with the configuration (guarded by lock)
        // compressed arrays with more than one frame per chunk: the frames of a chunk block are buffered here until
        // all the frames of the block are written (then the block is compressed and appended once) or flush() is called
        final Map<Long, BlockBuffer> writeBuffers = new ConcurrentHashMap<>(); // key (s, itLocal), guarded by lock
        long bufferedBytes; // bytes held by writeBuffers, guarded by lock
        volatile boolean anyBuffers; // fast check on the read paths (written under lock)
        volatile boolean[] writtenFrames; // written-frames bitset persisted in the zarr.json attributes (multi-frame
                                          // chunk arrays): guarded by lock for writes, read without lock (volatile)
    }

    /** frames of one chunk block (the chunks (itLocal, *, *, *)) buffered in memory, as raw chunk bytes with the
     * frame rows in order: the block is compressed and appended once when all its frames are buffered (or on flush) */
    static class BlockBuffer {
        final long key;          // (shard, local block) key of {@link ZarrImageDAO#bufferKey}
        final int s, itLocal;
        final byte[][] chunks;   // [chunkIdx][ct*sliceBytes]: the frame rows in C order (frame 0 first)
        final boolean[] present; // rows buffered so far
        final long bytes;        // chunks.length * ct * sliceBytes (accounting of the write buffer memory bound)
        final long seq;          // insertion order: the oldest incomplete blocks are flushed first
        int nPresent;
        BlockBuffer(long key, int s, int itLocal, int ct, int nChunks, int chunkBytes, long seq) {
            this.key = key; this.s = s; this.itLocal = itLocal;
            this.chunks = new byte[nChunks][chunkBytes];
            this.present = new boolean[ct];
            this.bytes = (long) nChunks * chunkBytes;
            this.seq = seq;
        }
    }
    static long bufferKey(int s, int itLocal) {
        return ((long) s << 32) | (itLocal & 0xFFFFFFFFL);
    }

    /** layout of an existing/created array (parsed from zarr.json or computed at creation) */
    static class ArrayInfo {
        final int T, Z, Y, X;
        final int ct, cy, cx;   // inner chunk shape (cy, cx resolved: 0 -> full)
        final int st;           // frames per shard (multiple of ct)
        final int nShards;
        final int nYc, nXc;     // number of y/x inner chunks
        final int itemSize;
        final String dtype;
        final Class<? extends Image> imageType;
        final boolean encoded;      // per-frame scale (and offset) in the attributes
        final boolean hasOffset;    // per-frame value offset (ImageFloat16Scale)
        final long chunkBytes;      // ct*cy*cx*itemSize
        final int chunksPerShard;   // (st/ct)*Z*nYc*nXc
        final long indexBytes;      // chunksPerShard*16
        final double scaleXY, scaleZ;
        final String name;
        final Compression storedCompression; // compression of the inner chunks (from zarr.json when read)

        ArrayInfo(int T, int Z, int Y, int X, int ct, int cy, int cx, int st, String dtype, Class<? extends Image> imageType, boolean encoded, boolean hasOffset, double scaleXY, double scaleZ, String name, Compression storedCompression) {
            this.T=T; this.Z=Z; this.Y=Y; this.X=X; this.ct=ct; this.cy=cy; this.cx=cx; this.st=st;
            this.dtype=dtype; this.imageType=imageType; this.encoded=encoded; this.hasOffset=hasOffset;
            this.scaleXY=scaleXY; this.scaleZ=scaleZ; this.name=name; this.storedCompression=storedCompression;
            this.itemSize = itemSizeOf(dtype);
            this.nYc = (Y + cy - 1)/cy;
            this.nXc = (X + cx - 1)/cx;
            this.nShards = (T + st - 1)/st;
            this.chunkBytes = (long) ct * cy * cx * itemSize;
            this.chunksPerShard = (st/ct) * Z * nYc * nXc;
            this.indexBytes = (long) chunksPerShard * 16;
        }
        /** index of the inner chunk (it, iz, iy, ix) of a shard, C order (t first) */
        int chunkIndex(int it, int iz, int iy, int ix) {
            return ((it * Z) + iz) * nYc * nXc + iy * nXc + ix;
        }
        /** fixed offset of an inner chunk of a shard (uncompressed) */
        long chunkOffset(int k) {
            return indexBytes + (long) k * chunkBytes;
        }
    }

    public ZarrImageDAO(String position, String directory, IntPredicate isSingleFrameChannel, IntSupplier frameNumber, Layout layout) {
        this.position = position;
        this.directory = directory;
        this.isSingleFrameChannel = isSingleFrameChannel;
        this.frameNumber = frameNumber;
        this.layout = layout;
    }

    File storeDir() {
        return new File(new File(directory, position), STORE_DIR_NAME);
    }
    File channelDir(int c) {
        return new File(storeDir(), "c"+Utils.formatInteger(2, c));
    }
    File arrayMetaFile(int c) {
        return new File(channelDir(c), "zarr.json");
    }
    File shardFile(int c, int s) {
        return shardFileOf(channelDir(c), s);
    }
    /** shard path: {@code <channel>/c/<s>/<z>/<y>/<x>} — the Zarr v3 default chunk key encoding prefixes chunk keys with "c" (chunk keys must not collide with node keys) */
    static File shardFileOf(File channelDir, int s) {
        return new File(new File(new File(new File(new File(channelDir, "c"), Integer.toString(s)), "0"), "0"), "0");
    }
    int frameOf(int c, int t) {
        return isSingleFrameChannel.test(c) ? 0 : t;
    }
    Channel channel(int c) {
        Channel res = channels.get(c);
        if (res==null) {
            synchronized (channels) {
                res = channels.get(c);
                if (res==null) { res = new Channel(); channels.put(c, res); }
            }
        }
        return res;
    }

    // ------------------------------------------------------------------ data types

    static int itemSizeOf(String dtype) {
        switch (dtype) {
            case "uint8": case "int8": return 1;
            case "uint16": case "int16": case "float16": return 2;
            case "uint32": case "int32": case "float32": return 4;
            case "uint64": case "int64": case "float64": return 8;
        }
        throw new IllegalArgumentException("unsupported data type: "+dtype);
    }
    static boolean isFloatDtype(String dtype) {
        return dtype.equals("float16") || dtype.equals("float32") || dtype.equals("float64");
    }
    /** zarr data type of a BACMMAN image type (raw storage: ImageFloat16 keeps half bits, the *Scale types keep their raw encoded values) */
    static String dtypeOf(Class<? extends Image> type) {
        if (type==ImageByte.class) return "uint8";
        if (type==ImageShort.class) return "uint16";
        if (type==ImageInt.class) return "int32";
        if (type==ImageFloat.class) return "float32";
        if (type==ImageDouble.class) return "float64";
        if (type==ImageFloat16.class) return "float16";
        if (type==ImageFloat16Scale.class) return "uint16";
        if (type==ImageFloat8Scale.class) return "int8";
        if (type==ImageFloatU8Scale.class) return "uint8";
        throw new IllegalArgumentException("unsupported image type: "+type.getName());
    }
    static boolean encodedType(Class<? extends Image> type) {
        return type==ImageFloat16Scale.class || type==ImageFloat8Scale.class || type==ImageFloatU8Scale.class;
    }
    // ------------------------------------------------------------------ metadata (JSON)

    static String num(double v) {
        if (v==Math.rint(v) && !Double.isInfinite(v) && Math.abs(v)<1e15) return Long.toString((long) v);
        return Double.toString(v);
    }
    static String jsonStr(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i<s.length(); ++i) {
            char c = s.charAt(i);
            if (c=='"' || c=='\\') sb.append('\\').append(c);
            else if (c=='\n') sb.append("\\n");
            else if (c=='\t') sb.append("\\t");
            else if (c<' ') sb.append(String.format("\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }
    /** attributes JSON of the array (bacmman block): image type, calibration, per-frame encoding parameters and,
     * for multi-frame chunk arrays, the written-frames bitset (base64, bit t of byte t/8 = frame t written) */
    String attributesJson(ArrayInfo info, Double[] frameScale, Double[] frameOffset, boolean[] writtenFrames) {
        StringBuilder sb = new StringBuilder("{\"bacmman\":{\"version\":1,");
        sb.append("\"image_type\":").append(jsonStr(info.imageType.getSimpleName())).append(',');
        sb.append("\"scale_xy\":").append(num(info.scaleXY)).append(',');
        sb.append("\"scale_z\":").append(num(info.scaleZ));
        if (info.encoded) {
            sb.append(',').append("\"frame_scale\":[").append(doublesOrNull(frameScale)).append(']');
            if (info.hasOffset) sb.append(',').append("\"frame_offset\":[").append(doublesOrNull(frameOffset)).append(']');
        }
        if (writtenFrames!=null) sb.append(',').append("\"written_frames\":").append(jsonStr(bitsToBase64(writtenFrames)));
        return sb.append("}}").toString();
    }
    /** written-frames bitset as base64: bit t (LSB first in each byte) is set if frame t has been written */
    static String bitsToBase64(boolean[] bits) {
        byte[] res = new byte[(bits.length + 7) / 8];
        for (int i = 0; i < bits.length; ++i) if (bits[i]) res[i>>3] |= (byte) (1 << (i & 7));
        return Base64.getEncoder().encodeToString(res);
    }
    static boolean[] base64ToBits(String s, int n) {
        byte[] bytes = Base64.getDecoder().decode(s);
        boolean[] res = new boolean[n];
        for (int i = 0; i < bytes.length; ++i)
            for (int b = 0; b < 8 && i*8+b < n; ++b) res[i*8+b] = (bytes[i] & (1<<b)) != 0;
        return res;
    }
    static String doublesOrNull(Double[] a) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i<a.length; ++i) {
            if (i>0) sb.append(',');
            sb.append(a[i]==null ? "null" : num(a[i]));
        }
        return sb.toString();
    }
    String arrayMetaJson(ArrayInfo info, Double[] frameScale, Double[] frameOffset, boolean[] writtenFrames) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"zarr_format\":3,\"node_type\":\"array\",");
        sb.append("\"shape\":[").append(info.T).append(',').append(info.Z).append(',').append(info.Y).append(',').append(info.X).append("],");
        sb.append("\"data_type\":").append(jsonStr(info.dtype)).append(',');
        sb.append("\"dimension_names\":[\"t\",\"z\",\"y\",\"x\"],");
        sb.append("\"attributes\":").append(attributesJson(info, frameScale, frameOffset, writtenFrames)).append(',');
        sb.append("\"chunk_grid\":{\"name\":\"regular\",\"configuration\":{\"chunk_shape\":[").append(info.st).append(',').append(info.Z).append(',').append(info.nYc*info.cy).append(',').append(info.nXc*info.cx).append("]}},");
        sb.append("\"chunk_key_encoding\":{\"name\":\"default\",\"configuration\":{\"separator\":\"/\"}},");
        sb.append("\"fill_value\":").append(isFloatDtype(info.dtype) ? "0.0" : "0").append(',');
        sb.append("\"codecs\":[{\"name\":\"sharding_indexed\",\"configuration\":{\"chunk_shape\":[").append(info.ct).append(",1,").append(info.cy).append(',').append(info.cx).append("],");
        sb.append("\"codecs\":[{\"name\":\"bytes\",\"configuration\":{\"endian\":\"little\"}}");
        if (layout.compression==Compression.GZIP) sb.append(",{\"name\":\"gzip\",\"configuration\":{\"level\":").append(layout.compressionLevel).append("}}");
        else if (layout.compression==Compression.ZSTD) sb.append(",{\"name\":\"zstd\",\"configuration\":{\"level\":").append(layout.compressionLevel).append(",\"checksum\":false}}");
        sb.append("],");
        sb.append("\"index_codecs\":[{\"name\":\"bytes\",\"configuration\":{\"endian\":\"little\"}}],");
        sb.append("\"index_location\":\"start\"}}]}");
        return sb.toString();
    }
    /** atomic rewrite of zarr.json (temp file + move), under the channel lock */
    static void writeMetaAtomic(File metaFile, String json) throws IOException {
        File tmp = new File(metaFile.getParentFile(), metaFile.getName()+".tmp");
        Files.write(tmp.toPath(), json.getBytes("UTF-8"));
        try {
            Files.move(tmp.toPath(), metaFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp.toPath(), metaFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }
    void ensureStoreDir() throws IOException {
        File dir = storeDir();
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) throw new IOException("could not create directory: "+dir);
        File groupMeta = new File(dir, "zarr.json");
        if (!groupMeta.exists()) {
            Files.write(groupMeta.toPath(), "{\"zarr_format\":3,\"node_type\":\"group\",\"attributes\":{\"bacmman\":{\"version\":1}}}".getBytes("UTF-8"));
        }
    }

    // ------------------------------------------------------------------ creation

    ArrayInfo computeInfo(Image image, int c) {
        Image type = image.getImageType();
        Class<? extends Image> typeClass = (Class<? extends Image>) type.getClass();
        String dtype = dtypeOf(typeClass);
        int T = isSingleFrameChannel.test(c) ? 1 : frameNumber.getAsInt();
        if (T<1) throw new IllegalArgumentException("invalid frame number for channel "+c+": "+T);
        int Z = image.sizeZ(), Y = image.sizeY(), X = image.sizeX();
        int cy = layout.chunkHeight==0 ? Y : layout.chunkHeight;
        int cx = layout.chunkWidth==0 ? X : layout.chunkWidth;
        int ct = layout.framesPerChunk;
        int st = layout.framesPerFile==0 ? ((T + ct - 1)/ct)*ct : ((layout.framesPerFile + ct - 1)/ct)*ct;
        return new ArrayInfo(T, Z, Y, X, ct, cy, cx, st, dtype, typeClass, encodedType(typeClass), typeClass==ImageFloat16Scale.class, image.getScaleXY(), image.getScaleZ(), position+"_c"+Utils.formatInteger(2, c), layout.compression);
    }
    /** layout from the configuration, or the stored one if the frame number is unknown (e.g. input images not available) */
    ArrayInfo configuredInfo(Image image, int c, ArrayInfo stored) {
        try {
            return computeInfo(image, c);
        } catch (IllegalArgumentException e) {
            return stored;
        }
    }
    /** same frame number, chunk shape, frames per file and compression */
    static boolean sameConfiguration(ArrayInfo stored, ArrayInfo configured) {
        return stored.T==configured.T && stored.ct==configured.ct && stored.cy==configured.cy && stored.cx==configured.cx
            && stored.st==configured.st && stored.storedCompression==configured.storedCompression;
    }
    static boolean sameLayout(Image image, ArrayInfo info) {
        return image.sizeZ()==info.Z && image.sizeY()==info.Y && image.sizeX()==info.X
            && image.getImageType().getClass()==info.imageType;
    }
    static Double scaleOf(Image type) { // per-frame encoding scale of an image type (null for plain types)
        if (type instanceof ImageFloat16Scale) return ((ImageFloat16Scale) type).getScale();
        if (type instanceof ImageFloat8Scale) return ((ImageFloat8Scale) type).getScale();
        if (type instanceof ImageFloatU8Scale) return ((ImageFloatU8Scale) type).getScale();
        return null;
    }
    static Double offsetOf(Image type) {
        if (type instanceof ImageFloat16Scale) return ((ImageFloat16Scale) type).getValueOffset();
        return null;
    }

    /** create (or recreate) the array of a channel: delete the channel files and write zarr.json (empty per-frame encoding parameters) */
    ArrayInfo createArray(Channel ch, Image image, int c) throws IOException {
        ArrayInfo info = computeInfo(image, c);
        Double[] frameScale = info.encoded ? new Double[info.T] : null;
        Double[] frameOffset = info.encoded && info.hasOffset ? new Double[info.T] : null;
        // multi-frame chunks: the frames of a chunk block share its index entries, the written state is tracked per frame
        boolean[] writtenFrames = info.ct>1 ? new boolean[info.T] : null;
        ensureStoreDir();
        File cdir = channelDir(c);
        closeShardFiles(ch); // before deleting: open files cannot be deleted on Windows, and the cached channels would point at deleted files
        if (cdir.exists()) Utils.deleteDirectory(cdir.getPath());
        if (!cdir.exists() && !cdir.mkdirs() && !cdir.exists()) throw new IOException("could not create directory: "+cdir);
        writeMetaAtomic(arrayMetaFile(c), arrayMetaJson(info, frameScale, frameOffset, writtenFrames));
        ch.frameScale = frameScale;
        ch.frameOffset = frameOffset;
        ch.writtenFrames = writtenFrames;
        ch.writeBuffers.clear(); // the frames buffered for the previous array are gone with it
        ch.bufferedBytes = 0;
        ch.anyBuffers = false;
        ch.info = info;
        cacheClear(); // the decoded chunks of the previous array are gone with it
        return info;
    }

    /** set the per-frame encoding parameters of frame t and atomically rewrite zarr.json (called under the channel lock) */
    void updateFrameAttributes(Channel ch, int c, int t, Image image) throws IOException {
        ArrayInfo info = ch.info;
        if (!info.encoded) return;
        Double scale = scaleOf(image.getImageType());
        if (scale==null) throw new IOException("image type has no encoding scale: "+image.getImageType().getClass().getName());
        ch.frameScale[t] = scale;
        if (info.hasOffset) ch.frameOffset[t] = offsetOf(image.getImageType());
        writeMetaAtomic(arrayMetaFile(c), arrayMetaJson(info, ch.frameScale, ch.frameOffset, ch.writtenFrames));
    }

    // ------------------------------------------------------------------ writing

    @Override
    public void writePreProcessedImage(Image image, int c, int t) throws IOException {
        t = frameOf(c, t);
        Channel ch = channel(c);
        ArrayInfo info;
        synchronized (ch.lock) {
            info = ch.info;
            if (info==null) info = loadInfo(ch, c); // existing array (written by another DAO instance): must not be recreated
            if (info==null) {
                info = createArray(ch, image, c);
            } else if (!sameLayout(image, info) || t>=info.T) {
                logger.warn("image of channel {} (frame {}) of position {} does not match the stored Zarr array (size/type or frame range): recreating the array", c, t, position);
                info = createArray(ch, image, c);
            } else if (!ch.storedArrayChecked && !sameConfiguration(info, configuredInfo(image, c, info))) {
                // checked before any frame of this run is written: recreating later (e.g. at the first frame beyond the stored
                // frame count) would erase the frames already written by this run
                logger.warn("stored Zarr array of channel {} of position {} has another frame number or layout than the configuration: recreating the array", c, position);
                info = createArray(ch, image, c);
            }
            ch.storedArrayChecked = true;
        }
        writeFrame(ch, info, c, t, image);
    }

    void writeFrame(Channel ch, ArrayInfo info, int c, int t, Image image) throws IOException {
        if (t<0 || t>=info.T) throw new IllegalArgumentException("frame "+t+" out of range for channel "+c+" (T="+info.T+")");
        int s = t / info.st;
        int itLocal = (t % info.st) / info.ct;
        int row = t % info.ct;
        Object[] planes = image.getPixelArray();
        if (planes.length!=info.Z) throw new IOException("image of channel "+c+" frame "+t+" has "+planes.length+" planes, array has "+info.Z);
        // per-frame encoding parameters first: a written index entry implies written attributes
        synchronized (ch.lock) {
            updateFrameAttributes(ch, c, t, image);
        }
        if (info.storedCompression==Compression.NONE) {
            writeFrameUncompressed(ch, info, c, s, itLocal, row, planes);
            if (info.ct>1) markFrameWritten(ch, info, c, t); // the frames of a chunk block share its index entries: the written state is per frame
        } else if (info.ct>1) {
            writeFrameBuffered(ch, info, c, t, s, itLocal, row, planes);
        } else {
            writeFrameCompressed(ch, info, c, s, itLocal, planes);
        }
    }

    /** compressed with more than one frame per chunk: the frame's chunk slices are buffered per chunk block and the
     * block is compressed and appended once when all the frames of the block that exist are buffered (or on flush).
     * The whole buffering (and the encoding of a completed block) runs under the channel lock: concurrent writes of
     * different frames (of the same block or of different blocks) cannot lose a frame and a block is encoded once.
     * A frame whose block is already stored goes through read-modify-write. */
    void writeFrameBuffered(Channel ch, ArrayInfo info, int c, int t, int s, int itLocal, int row, Object[] planes) throws IOException {
        int sliceBytes = info.cy * info.cx * info.itemSize;
        synchronized (ch.lock) {
            long key = bufferKey(s, itLocal);
            BlockBuffer bb = ch.writeBuffers.get(key);
            if (bb==null && blockStored(ch, info, c, s, itLocal)) {
                rewriteStoredBlock(ch, info, c, s, itLocal, row, planes); // the block is already stored: read-modify-write
                return;
            }
            if (bb==null) {
                int nChunks = info.Z * info.nYc * info.nXc;
                bb = new BlockBuffer(key, s, itLocal, info.ct, nChunks, (int) info.chunkBytes, ++bufferSeq);
                ch.writeBuffers.put(key, bb);
                ch.bufferedBytes += bb.bytes;
                ch.anyBuffers = true;
            }
            byte[] slice = new byte[sliceBytes];
            int ci = 0;
            for (int iz = 0; iz < info.Z; ++iz) {
                for (int iy = 0; iy < info.nYc; ++iy) {
                    for (int ix = 0; ix < info.nXc; ++ix) {
                        buildSlice(planes, iz, iy, ix, info, slice);
                        System.arraycopy(slice, 0, bb.chunks[ci], row * sliceBytes, sliceBytes);
                        ci++;
                    }
                }
            }
            if (!bb.present[row]) { bb.present[row] = true; ++bb.nPresent; }
            int nExisting = Math.min(info.ct, info.T - (s * info.st + itLocal * info.ct)); // frames of the block that exist (last block partial)
            if (bb.nPresent == nExisting) {
                ch.writeBuffers.remove(key); // the block is encoded exactly once: taken out of the map under the lock
                ch.bufferedBytes -= bb.bytes;
                ch.anyBuffers = !ch.writeBuffers.isEmpty();
                encodeBlock(ch, info, c, s, itLocal, bb);
            } else if (ch.bufferedBytes > writeBufferLimit) {
                flushOldestBlocks(ch, info, c); // memory bound: the oldest incomplete blocks are flushed (completed later by read-modify-write)
            }
        }
    }

    /** true if all the index entries of the chunk block (itLocal) of shard s are written: the block is stored */
    boolean blockStored(Channel ch, ArrayInfo info, int c, int s, int itLocal) throws IOException {
        FileChannel fch;
        try {
            fch = shardChannel(ch, c, s, false, info);
        } catch (FileNotFoundException e) {
            return false; // shard file missing: nothing stored
        }
        int frameChunks = info.Z * info.nYc * info.nXc;
        byte[] idxBlock = new byte[(int) (frameChunks * 16L)];
        readFully(fch, idxBlock, 0, idxBlock.length, (long) itLocal * frameChunks * 16);
        ByteBuffer ib = ByteBuffer.wrap(idxBlock);
        ib.order(ByteOrder.LITTLE_ENDIAN);
        for (int k = 0; k < frameChunks; ++k) {
            if (ib.getLong(k*16)==-1L && ib.getLong(k*16+8)==-1L) return false;
        }
        return true;
    }

    /** re-writing a frame of an already stored block (compressed, more than one frame per chunk): the stored chunks
     * are decoded, the frame's rows are replaced, the block is re-compressed and appended (the old bytes become an
     * unused gap in the shard, as for the re-writes of single-frame compressed chunks) and the index is updated */
    void rewriteStoredBlock(Channel ch, ArrayInfo info, int c, int s, int itLocal, int row, Object[] planes) throws IOException {
        int sliceBytes = info.cy * info.cx * info.itemSize;
        int nChunks = info.Z * info.nYc * info.nXc;
        FileChannel fch = fch(ch, c, s); // the block is stored: the shard file is open
        byte[] idxBlock = new byte[(int) (nChunks * 16L)];
        readFully(fch, idxBlock, 0, idxBlock.length, (long) itLocal * nChunks * 16);
        ByteBuffer ib = ByteBuffer.wrap(idxBlock);
        ib.order(ByteOrder.LITTLE_ENDIAN);
        byte[][] raw = new byte[nChunks][];
        for (int i = 0; i < nChunks; ++i) {
            long off = ib.getLong(i*16);
            int len = (int) ib.getLong(i*16+8);
            byte[] comp = new byte[len];
            readFully(fch, comp, 0, len, off);
            raw[i] = decompress(comp, (int) info.chunkBytes, info.storedCompression);
        }
        BlockBuffer bb = new BlockBuffer(bufferKey(s, itLocal), s, itLocal, info.ct, nChunks, (int) info.chunkBytes, ++bufferSeq);
        int ci = 0;
        byte[] slice = new byte[sliceBytes];
        for (int iz = 0; iz < info.Z; ++iz) {
            for (int iy = 0; iy < info.nYc; ++iy) {
                for (int ix = 0; ix < info.nXc; ++ix) {
                    System.arraycopy(raw[ci], 0, bb.chunks[ci], 0, raw[ci].length);
                    buildSlice(planes, iz, iy, ix, info, slice);
                    System.arraycopy(slice, 0, bb.chunks[ci], row * sliceBytes, sliceBytes);
                    ci++;
                }
            }
        }
        bb.present[row] = true; // only the re-written frame is (re-)marked written
        bb.nPresent = 1;
        encodeBlock(ch, info, c, s, itLocal, bb);
    }

    /** compress and append all the chunks of a buffered chunk block (the rows not buffered are zero-filled), write
     * the index entries, mark the buffered frames written and invalidate the read cache of the block's chunks.
     * Called under the channel lock; the chunks of a block are appended contiguously in one write (same allocator
     * as the single-frame compressed writes). */
    void encodeBlock(Channel ch, ArrayInfo info, int c, int s, int itLocal, BlockBuffer bb) throws IOException {
        int nChunks = bb.chunks.length;
        byte[][] compressed = new byte[nChunks][];
        int total = 0;
        for (int i = 0; i < nChunks; ++i) {
            compressed[i] = compress(bb.chunks[i], info.storedCompression);
            total += compressed[i].length;
        }
        byte[] blob = new byte[total];
        long[] offsets = new long[nChunks];
        int[] lengths = new int[nChunks];
        int pos = 0;
        for (int i = 0; i < nChunks; ++i) {
            System.arraycopy(compressed[i], 0, blob, pos, compressed[i].length);
            offsets[i] = pos;
            lengths[i] = compressed[i].length;
            pos += compressed[i].length;
        }
        Object shardLock = shardLock(ch, s);
        synchronized (shardLock) { // append allocator: a block's chunks are appended contiguously in one write
            FileChannel fch = shardChannel(ch, c, s, true, info);
            long filePos = fch.size();
            for (int i = 0; i < nChunks; ++i) offsets[i] += filePos;
            writeFully(fch, blob, filePos);
        }
        ByteBuffer eb = ByteBuffer.wrap(new byte[16]);
        eb.order(ByteOrder.LITTLE_ENDIAN);
        FileChannel fch = fch(ch, c, s);
        int ci = 0;
        for (int iz = 0; iz < info.Z; ++iz) {
            for (int iy = 0; iy < info.nYc; ++iy) {
                for (int ix = 0; ix < info.nXc; ++ix) {
                    int ck = info.chunkIndex(itLocal, iz, iy, ix);
                    eb.clear();
                    eb.putLong(offsets[ci]);
                    eb.putLong(lengths[ci]);
                    writeFully(fch, eb.array(), (long) ck * 16);
                    cacheInvalidate(c, s, ck); // the chunk bytes changed: the decoded cache entry is stale
                    ci++;
                }
            }
        }
        markRowsWritten(ch, info, c, s, itLocal, bb);
    }

    /** mark the buffered frames of a block written in the written-frames attribute (zarr.json, under the channel lock) */
    void markRowsWritten(Channel ch, ArrayInfo info, int c, int s, int itLocal, BlockBuffer bb) throws IOException {
        synchronized (ch.lock) {
            if (ch.writtenFrames==null) ch.writtenFrames = migrateWrittenFrames(ch, info, c);
            if (ch.writtenFrames==null) return;
            int blockStart = s * info.st + itLocal * info.ct;
            boolean changed = false;
            for (int r = 0; r < bb.present.length; ++r) {
                if (bb.present[r] && blockStart + r < info.T && !ch.writtenFrames[blockStart + r]) {
                    ch.writtenFrames[blockStart + r] = true;
                    changed = true;
                }
            }
            if (changed) writeMetaAtomic(arrayMetaFile(c), arrayMetaJson(info, ch.frameScale, ch.frameOffset, ch.writtenFrames));
        }
    }

    /** mark frame t written in the written-frames attribute (uncompressed, more than one frame per chunk: the index
     * entries of the chunk block are shared by its frames) */
    void markFrameWritten(Channel ch, ArrayInfo info, int c, int t) throws IOException {
        synchronized (ch.lock) {
            if (ch.writtenFrames==null) ch.writtenFrames = migrateWrittenFrames(ch, info, c);
            if (ch.writtenFrames==null || ch.writtenFrames[t]) return;
            ch.writtenFrames[t] = true;
            writeMetaAtomic(arrayMetaFile(c), arrayMetaJson(info, ch.frameScale, ch.frameOffset, ch.writtenFrames));
        }
    }

    /** written-frames bitset of an array written by a previous version (no attribute): the frames whose chunk block
     * is fully indexed are marked, i.e. the index-based rule of the previous version (backward compatibility). */
    boolean[] migrateWrittenFrames(Channel ch, ArrayInfo info, int c) {
        boolean[] res = new boolean[info.T];
        int frameChunks = info.Z * info.nYc * info.nXc;
        int blocksPerShard = info.st / info.ct;
        for (int s = 0; s < info.nShards; ++s) {
            File f = shardFile(c, s);
            if (!f.isFile()) continue;
            try (FileChannel fch = FileChannel.open(f.toPath(), StandardOpenOption.READ)) {
                byte[] idx = new byte[(int) info.indexBytes];
                readFully(fch, idx, 0, idx.length, 0);
                ByteBuffer ib = ByteBuffer.wrap(idx);
                ib.order(ByteOrder.LITTLE_ENDIAN);
                for (int itLocal = 0; itLocal < blocksPerShard; ++itLocal) {
                    boolean all = true;
                    for (int k = 0; k < frameChunks; ++k) {
                        int e = (itLocal * frameChunks + k) * 16;
                        if (ib.getLong(e)==-1L && ib.getLong(e+8)==-1L) { all = false; break; }
                    }
                    if (!all) continue;
                    int blockStart = s * info.st + itLocal * info.ct;
                    for (int r = 0; r < info.ct && blockStart + r < info.T; ++r) res[blockStart + r] = true;
                }
            } catch (IOException e) {
                logger.warn("could not migrate the written frames of channel {} of position {}: {}", c, position, e.getMessage());
                return null; // fall back to the index-based rule
            }
        }
        return res;
    }

    /** a read of a frame held in the write buffer flushes its chunk block first (the store stays durable and the
     * read goes through the regular path): no-op if the frame is not buffered. Under the channel lock. */
    void flushBufferedBlock(Channel ch, ArrayInfo info, int c, int s, int itLocal) throws IOException {
        synchronized (ch.lock) {
            long key = bufferKey(s, itLocal);
            BlockBuffer bb = ch.writeBuffers.remove(key);
            if (bb==null) return;
            ch.bufferedBytes -= bb.bytes;
            ch.anyBuffers = !ch.writeBuffers.isEmpty();
            encodeBlock(ch, info, c, s, itLocal, bb); // the rows not buffered are zero-filled and not marked written
        }
    }

    /** write all the buffered blocks of a channel (flush): the incomplete ones are written with the fill value for
     * the frames not yet buffered, which are not marked written (completed later by read-modify-write) */
    void flushBuffersForChannel(int c, Channel ch) throws IOException {
        ArrayInfo info = ch.info;
        if (info==null || ch.writeBuffers.isEmpty()) return;
        synchronized (ch.lock) {
            if (ch.writeBuffers.isEmpty()) return;
            List<BlockBuffer> all = new ArrayList<>(ch.writeBuffers.values());
            all.sort((a, b) -> Long.compare(a.seq, b.seq));
            for (BlockBuffer bb : all) {
                ch.writeBuffers.remove(bb.key);
                ch.bufferedBytes -= bb.bytes;
                encodeBlock(ch, info, c, bb.s, bb.itLocal, bb);
            }
            ch.anyBuffers = !ch.writeBuffers.isEmpty();
        }
    }

    /** memory bound: flush the oldest incomplete blocks until the buffered bytes are within the limit (they are
     * completed later by read-modify-write when their frames are written). Under the channel lock. */
    void flushOldestBlocks(Channel ch, ArrayInfo info, int c) throws IOException {
        if (ch.bufferedBytes <= writeBufferLimit) return;
        List<BlockBuffer> all = new ArrayList<>(ch.writeBuffers.values());
        all.sort((a, b) -> Long.compare(a.seq, b.seq));
        for (BlockBuffer bb : all) {
            if (ch.bufferedBytes <= writeBufferLimit) break;
            ch.writeBuffers.remove(bb.key);
            ch.bufferedBytes -= bb.bytes;
            encodeBlock(ch, info, c, bb.s, bb.itLocal, bb);
        }
        ch.anyBuffers = !ch.writeBuffers.isEmpty();
    }

    /**
     * Write to durable storage the frames held in the write buffers (compressed arrays with more than one frame per
     * chunk): incomplete blocks are written with the fill value for the frames not yet written (they are not reported
     * as written and are completed later by read-modify-write). Called when the pre-processing of a position ends
     * and before the stored images are read back by another DAO instance.
     * Then each shard of the compressed channels whose dead space (bytes of overwritten chunks) is more than
     * {@link #compactionMinDeadFraction} of its file size is compacted ({@link #compactShard}): the live chunks are
     * rewritten contiguously and the shard file is atomically replaced, so it holds the index and the live chunks only.
     */
    @Override
    public void flush() throws IOException {
        for (Map.Entry<Integer, Channel> e : channels.entrySet()) {
            Channel ch = e.getValue();
            flushBuffersForChannel(e.getKey(), ch);
            ArrayInfo info = ch.info;
            if (info!=null) {
                for (int s = 0; s < info.nShards; ++s) compactShard(ch, info, e.getKey(), s, compactionMinDeadFraction);
            }
        }
    }

    /**
     * Compact one shard file of a compressed array: the live chunks (the index entries that are not empty) are copied
     * raw (no recompression) in increasing chunk-index order into a temporary file ({@code <shard file>.compact.tmp},
     * same directory: the index first as a placeholder, then the chunks, then the final index), and the temporary
     * file atomically replaces the shard (Files.move REPLACE_EXISTING + ATOMIC_MOVE). On a failed move the temporary
     * file is deleted, a warning is logged and the original shard is left untouched; any exception during the
     * temporary write deletes the temporary file and is rethrown. Runs under the channel lock and the shard lock:
     * every mutation of a compressed shard (append + index entries) runs under the channel lock, so nothing can
     * interleave with the rewrite. The cached channel of the shard is retired (not closed: reads may be in flight,
     * it is closed in {@link #freeMemory()}) and taken out of the writable shards, so the next access reopens the
     * new file. The read cache is cleared (the chunk bytes are identical, but be safe).
     * @return true if the shard was compacted; false if the array is uncompressed, the shard file does not exist or
     * the dead space is not at least {@code minDeadFraction} of the file size
     */
    boolean compactShard(Channel ch, ArrayInfo info, int c, int s, double minDeadFraction) throws IOException {
        if (info.storedCompression==Compression.NONE) return false;
        synchronized (ch.lock) {
            Object shardLock = shardLock(ch, s);
            synchronized (shardLock) {
                File f = shardFile(c, s);
                if (!f.isFile()) return false;
                FileChannel fch = shardChannel(ch, c, s, false, info); // the cached channel (or a new read-only one): the index is read through it
                byte[] idx = new byte[(int) info.indexBytes];
                readFully(fch, idx, 0, idx.length, 0);
                ByteBuffer ib = ByteBuffer.wrap(idx);
                ib.order(ByteOrder.LITTLE_ENDIAN);
                long live = info.indexBytes;
                for (int k = 0; k < info.chunksPerShard; ++k) {
                    long off = ib.getLong(k*16), len = ib.getLong(k*16+8);
                    if (off==-1L && len==-1L) continue; // empty entry: no chunk bytes
                    live += len;
                }
                long fileSize = fch.size();
                long dead = fileSize - live;
                if (dead <= 0 || dead < minDeadFraction * fileSize) return false;
                File tmp = new File(f.getParentFile(), f.getName()+".compact.tmp");
                long[] newOffsets = new long[info.chunksPerShard];
                int[] newLengths = new int[info.chunksPerShard];
                try (FileChannel out = FileChannel.open(tmp.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    byte[] emptyIndex = new byte[(int) info.indexBytes];
                    Arrays.fill(emptyIndex, (byte) 0xFF); // placeholder: every index entry empty (offset = nbytes = 2^64-1)
                    writeFully(out, emptyIndex, 0);
                    long pos = info.indexBytes;
                    for (int k = 0; k < info.chunksPerShard; ++k) {
                        long off = ib.getLong(k*16), len = ib.getLong(k*16+8);
                        if (off==-1L && len==-1L) { newOffsets[k]=-1L; newLengths[k]=-1; continue; }
                        byte[] comp = new byte[(int) len];
                        readFully(fch, comp, 0, comp.length, off); // raw compressed bytes, no recompression
                        writeFully(out, comp, pos);
                        newOffsets[k] = pos; newLengths[k] = (int) len;
                        pos += len;
                    }
                    ByteBuffer eb = ByteBuffer.wrap(new byte[16]);
                    eb.order(ByteOrder.LITTLE_ENDIAN);
                    for (int k = 0; k < info.chunksPerShard; ++k) {
                        eb.clear();
                        eb.putLong(newOffsets[k]);
                        eb.putLong(newLengths[k]);
                        writeFully(out, eb.array(), (long) k * 16);
                    }
                    out.force(true);
                } catch (IOException | RuntimeException e) {
                    try { Files.deleteIfExists(tmp.toPath()); } catch (IOException ignored) {} // the original shard is untouched
                    throw e;
                }
                try {
                    Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException e) {
                    try { Files.deleteIfExists(tmp.toPath()); } catch (IOException ignored) {}
                    logger.warn("could not compact shard {} of channel {} of position {}: {}", f, c, position, e.getMessage());
                    return false; // the original shard is untouched
                }
                synchronized (ch.shardFilesLock) {
                    FileChannel old = ch.shardFiles.remove(s);
                    if (old!=null) {
                        ch.writableShards.remove(s);
                        ch.retiredShardFiles.add(old); // not closed: reads may be in flight, closed in freeMemory
                    }
                }
                cacheClear(); // the chunk bytes are identical, but be safe
                return true;
            }
        }
    }

    void writeFrameUncompressed(Channel ch, ArrayInfo info, int c, int s, int itLocal, int row, Object[] planes) throws IOException {
        FileChannel fch = shardChannel(ch, c, s, true, info);
        int sliceBytes = info.cy * info.cx * info.itemSize;
        byte[] slice = new byte[sliceBytes];
        byte[] entry = new byte[16];
        for (int iz = 0; iz < info.Z; ++iz) {
            for (int iy = 0; iy < info.nYc; ++iy) {
                for (int ix = 0; ix < info.nXc; ++ix) {
                    buildSlice(planes, iz, iy, ix, info, slice);
                    int k = info.chunkIndex(itLocal, iz, iy, ix);
                    writeFully(fch, slice, info.chunkOffset(k) + (long) row * sliceBytes);
                }
            }
        }
        // index entries after the data
        ByteBuffer eb = ByteBuffer.wrap(entry);
        eb.order(ByteOrder.LITTLE_ENDIAN);
        for (int iz = 0; iz < info.Z; ++iz) {
            for (int iy = 0; iy < info.nYc; ++iy) {
                for (int ix = 0; ix < info.nXc; ++ix) {
                    int k = info.chunkIndex(itLocal, iz, iy, ix);
                    eb.clear();
                    eb.putLong(info.chunkOffset(k));
                    eb.putLong(info.chunkBytes);
                    writeFully(fch, entry, (long) k * 16);
                }
            }
        }
    }

    void writeFrameCompressed(Channel ch, ArrayInfo info, int c, int s, int itLocal, Object[] planes) throws IOException {
        int sliceBytes = info.cy * info.cx * info.itemSize;
        byte[] slice = new byte[sliceBytes];
        int nChunks = info.Z * info.nYc * info.nXc;
        byte[][] chunks = new byte[nChunks][];
        int total = 0;
        int ci = 0;
        for (int iz = 0; iz < info.Z; ++iz) {
            for (int iy = 0; iy < info.nYc; ++iy) {
                for (int ix = 0; ix < info.nXc; ++ix) {
                    buildSlice(planes, iz, iy, ix, info, slice);
                    chunks[ci] = compress(slice, info.storedCompression);
                    total += chunks[ci].length;
                    ci++;
                }
            }
        }
        byte[] blob = new byte[total];
        long[] offsets = new long[nChunks];
        int[] lengths = new int[nChunks];
        int pos = 0, k = 0;
        for (int i = 0; i < nChunks; ++i) {
            System.arraycopy(chunks[i], 0, blob, pos, chunks[i].length);
            offsets[i] = pos;
            lengths[i] = chunks[i].length;
            pos += chunks[i].length;
        }
        // the append and the index entries run under the channel lock (the compression above stays outside the
        // lock): every mutation of a compressed shard (append + index entries) is serialized with the other writes
        // and with the compaction (compactShard, which runs under the same two locks)
        synchronized (ch.lock) {
            Object shardLock = shardLock(ch, s);
            synchronized (shardLock) { // append allocator: a frame's chunks are appended contiguously in one write
                FileChannel fch = shardChannel(ch, c, s, true, info);
                long filePos = fch.size();
                for (int i = 0; i < nChunks; ++i) offsets[i] += filePos;
                writeFully(fch, blob, filePos);
            }
            // index entries after the data
            ByteBuffer eb = ByteBuffer.wrap(new byte[16]);
            eb.order(ByteOrder.LITTLE_ENDIAN);
            ci = 0;
            for (int iz = 0; iz < info.Z; ++iz) {
                for (int iy = 0; iy < info.nYc; ++iy) {
                    for (int ix = 0; ix < info.nXc; ++ix) {
                        int ck = info.chunkIndex(itLocal, iz, iy, ix);
                        eb.clear();
                        eb.putLong(offsets[ci]);
                        eb.putLong(lengths[ci]);
                        writeFully(fch(ch, c, s), eb.array(), (long) ck * 16);
                        cacheInvalidate(c, s, ck); // the chunk bytes changed (re-write of the frame): the decoded cache entry is stale
                        ci++;
                    }
                }
            }
        }
    }
    FileChannel fch(Channel ch, int c, int s) throws IOException {
        synchronized (ch.shardFilesLock) {
            FileChannel f = ch.shardFiles.get(s);
            if (f==null || !f.isOpen()) throw new IOException("shard file not open: "+shardFile(c, s));
            return f;
        }
    }

    /** fill the raw (little endian) bytes of one inner chunk slice (cy rows x cx columns of plane iz), padded with the fill value (0) */
    void buildSlice(Object[] planes, int iz, int iy, int ix, ArrayInfo info, byte[] slice) {
        Arrays.fill(slice, (byte) 0);
        int cy = info.cy, cx = info.cx, X = info.X, Y = info.Y, is = info.itemSize;
        Object plane = planes[iz];
        if (plane instanceof byte[]) {
            byte[] src = (byte[]) plane;
            for (int y = 0; y < cy; ++y) {
                int gy = iy*cy + y;
                if (gy>=Y) break;
                int srcRow = gy * X, dstRow = y * cx * is;
                for (int x = 0; x < cx; ++x) {
                    int gx = ix*cx + x;
                    if (gx>=X) break;
                    slice[dstRow + x*is] = src[srcRow + gx];
                }
            }
        } else if (plane instanceof short[]) { // uint16 raw values or raw half bits: stored as-is
            short[] src = (short[]) plane;
            for (int y = 0; y < cy; ++y) {
                int gy = iy*cy + y;
                if (gy>=Y) break;
                int srcRow = gy * X, dstRow = y * cx * is;
                for (int x = 0; x < cx; ++x) {
                    int gx = ix*cx + x;
                    if (gx>=X) break;
                    short v = src[srcRow + gx];
                    slice[dstRow + x*is] = (byte) v;
                    slice[dstRow + x*is + 1] = (byte) (v>>8);
                }
            }
        } else if (plane instanceof int[]) {
            int[] src = (int[]) plane;
            for (int y = 0; y < cy; ++y) {
                int gy = iy*cy + y;
                if (gy>=Y) break;
                int srcRow = gy * X, dstRow = y * cx * is;
                for (int x = 0; x < cx; ++x) {
                    int gx = ix*cx + x;
                    if (gx>=X) break;
                    int v = src[srcRow + gx];
                    for (int b = 0; b < 4; ++b) slice[dstRow + x*is + b] = (byte) (v>>(8*b));
                }
            }
        } else if (plane instanceof float[]) {
            float[] src = (float[]) plane;
            for (int y = 0; y < cy; ++y) {
                int gy = iy*cy + y;
                if (gy>=Y) break;
                int srcRow = gy * X, dstRow = y * cx * is;
                for (int x = 0; x < cx; ++x) {
                    int gx = ix*cx + x;
                    if (gx>=X) break;
                    int v = Float.floatToRawIntBits(src[srcRow + gx]);
                    for (int b = 0; b < 4; ++b) slice[dstRow + x*is + b] = (byte) (v>>(8*b));
                }
            }
        } else if (plane instanceof double[]) {
            double[] src = (double[]) plane;
            for (int y = 0; y < cy; ++y) {
                int gy = iy*cy + y;
                if (gy>=Y) break;
                int srcRow = gy * X, dstRow = y * cx * is;
                for (int x = 0; x < cx; ++x) {
                    int gx = ix*cx + x;
                    if (gx>=X) break;
                    long v = Double.doubleToRawLongBits(src[srcRow + gx]);
                    for (int b = 0; b < 8; ++b) slice[dstRow + x*is + b] = (byte) (v>>(8*b));
                }
            }
        } else {
            throw new IllegalArgumentException("unsupported pixel array type: "+plane.getClass().getName());
        }
    }

    // ------------------------------------------------------------------ compression codecs

    byte[] compress(byte[] data, Compression compression) throws IOException {
        if (compression==Compression.GZIP) return gzipCompress(data, layout.compressionLevel);
        else if (compression==Compression.ZSTD) {
            byte[] dst = new byte[(int) Zstd.compressBound(data.length)];
            long n = Zstd.compressByteArray(dst, 0, dst.length, data, 0, data.length, layout.compressionLevel); // zstd-jni: (dst, src)
            if (Zstd.isError(n)) throw new IOException("zstd compression error: "+Zstd.getErrorName(n));
            return Arrays.copyOf(dst, (int) n);
        } else throw new IllegalArgumentException("no compression: "+compression);
    }
    byte[] decompress(byte[] data, int expectedLen, Compression compression) throws IOException {
        if (compression==Compression.GZIP) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(expectedLen);
            try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
                byte[] buf = new byte[8192];
                int n;
                while ((n=in.read(buf))>0) bos.write(buf, 0, n);
            }
            byte[] res = bos.toByteArray();
            if (res.length!=expectedLen) throw new IOException("gzip decompressed "+res.length+" bytes, expected "+expectedLen);
            return res;
        } else if (compression==Compression.ZSTD) {
            byte[] dst = new byte[expectedLen];
            long n = Zstd.decompressByteArray(dst, 0, dst.length, data, 0, data.length); // zstd-jni: (dst, src)
            if (Zstd.isError(n)) throw new IOException("zstd decompression error: "+Zstd.getErrorName(n));
            if (n!=expectedLen) throw new IOException("zstd decompressed "+n+" bytes, expected "+expectedLen);
            return dst;
        } else throw new IllegalArgumentException("no compression: "+compression);
    }
    /** RFC 1952 gzip stream (java.util.zip has no levelled GZIPOutputStream): gzip header + raw deflate + crc32 + size */
    static byte[] gzipCompress(byte[] data, int level) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, data.length/2));
        out.write(new byte[]{0x1f, (byte) 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, (byte) 0xff}); // magic, deflate, no flags, no mtime, OS unknown
        Deflater deflater = new Deflater(level, true); // raw deflate (no zlib wrapper): gzip provides its own header/trailer
        try {
            deflater.setInput(data);
            deflater.finish();
            byte[] buf = new byte[8192];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                out.write(buf, 0, n);
            }
        } finally {
            deflater.end();
        }
        CRC32 crc = new CRC32();
        crc.update(data);
        long c = crc.getValue();
        for (int b = 0; b < 4; ++b) out.write((int) (c>>(8*b)) & 0xFF);
        for (int b = 0; b < 4; ++b) out.write((data.length>>>8*b) & 0xFF);
        return out.toByteArray();
    }

    // ------------------------------------------------------------------ shard files

    Object shardLock(Channel ch, int s) {
        synchronized (ch.shardFilesLock) {
            Object l = ch.shardLocks.get(s);
            if (l==null) { l = new Object(); ch.shardLocks.put(s, l); }
            return l;
        }
    }

    /** open (creating and initialising if needed) the FileChannel of shard s of channel c; one channel per shard file, kept open */
    void closeShardFiles(Channel ch) {
        synchronized (ch.shardFilesLock) {
            List<FileChannel> all = new ArrayList<>(ch.shardFiles.values());
            all.addAll(ch.retiredShardFiles);
            for (FileChannel f : all) {
                try { f.close(); } catch (IOException e) { logger.warn("could not close shard file of position {}: {}", position, e.getMessage()); }
            }
            ch.shardFiles.clear();
            ch.retiredShardFiles.clear();
            ch.writableShards.clear();
        }
    }

    FileChannel shardChannel(Channel ch, int c, int s, boolean write, ArrayInfo info) throws IOException {
        synchronized (ch.shardFilesLock) {
            FileChannel f = ch.shardFiles.get(s);
            if (f!=null && f.isOpen() && (!write || ch.writableShards.contains(s))) return f;
            if (f!=null && f.isOpen()) ch.retiredShardFiles.add(f); // read-only channel: replaced by a read-write one, closed in freeMemory (reads may be in flight)
            File f2 = shardFile(c, s);
            f2.getParentFile().mkdirs();
            if (write) {
                if (!f2.exists() || f2.length() < info.indexBytes) { // new shard file only: an existing index holds the frames already written
                    byte[] emptyIndex = new byte[(int) info.indexBytes];
                    Arrays.fill(emptyIndex, (byte) 0xFF); // every index entry empty: offset = nbytes = 2^64-1
                    try (RandomAccessFile raf = new RandomAccessFile(f2, "rw")) {
                        if (info.storedCompression==Compression.NONE) raf.setLength(info.indexBytes + info.chunksPerShard * info.chunkBytes);
                        raf.seek(0);
                        raf.write(emptyIndex);
                    }
                }
                f = FileChannel.open(f2.toPath(), StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
                ch.writableShards.add(s);
            } else {
                if (!f2.exists()) throw new FileNotFoundException(f2.getPath());
                f = FileChannel.open(f2.toPath(), StandardOpenOption.READ);
            }
            ch.shardFiles.put(s, f);
            return f;
        }
    }

    // ------------------------------------------------------------------ decoded chunk cache (compressed reads)

    static String chunkCacheKey(int c, int s, long k) {
        return c + "/" + s + "/" + k;
    }
    byte[] cacheGet(String key) {
        synchronized (decodedChunks) { return decodedChunks.get(key); }
    }
    long cacheEpoch() {
        synchronized (decodedChunks) { return cacheEpoch; }
    }
    /** caches a decoded chunk, unless the cache was invalidated since {@code epoch} (read before the index entries) */
    void cachePut(String key, byte[] slice, long epoch) {
        synchronized (decodedChunks) {
            if (epoch != cacheEpoch) return;
            byte[] old = decodedChunks.put(key, slice);
            if (old!=null) cacheBytes -= old.length;
            cacheBytes += slice.length;
        }
    }
    void cacheInvalidate(int c, int s, long k) {
        synchronized (decodedChunks) {
            ++cacheEpoch;
            byte[] old = decodedChunks.remove(chunkCacheKey(c, s, k));
            if (old!=null) cacheBytes -= old.length;
        }
    }
    void cacheClear() {
        synchronized (decodedChunks) {
            ++cacheEpoch;
            decodedChunks.clear();
            cacheBytes = 0;
        }
    }

    /** memory bound of the write buffers (test hook) */
    void setWriteBufferLimit(long bytes) {
        this.writeBufferLimit = bytes;
    }
    /** memory bound of the decoded chunk cache (test hook) */
    void setReadCacheLimit(long bytes) {
        this.readCacheLimit = bytes;
    }
    /** number of chunks decompressed from disk (test hook: the read cache serves the repeated reads) */
    long getChunkDiskReadCount() {
        return chunkDiskReads.get();
    }
    void resetChunkDiskReadCount() {
        chunkDiskReads.set(0);
    }

    static void writeFully(FileChannel fc, byte[] b, long pos) throws IOException {
        int p = 0, rem = b.length;
        while (rem>0) {
            int n = fc.write(ByteBuffer.wrap(b, p, rem), pos);
            if (n<0) throw new IOException("write failed at "+pos);
            p += n; rem -= n; pos += n;
        }
    }
    static void readFully(FileChannel fc, byte[] b, int off, int len, long pos) throws IOException {
        int p = off, rem = len;
        while (rem>0) {
            int n = fc.read(ByteBuffer.wrap(b, p, rem), pos);
            if (n<0) throw new IOException("EOF reading at "+pos+" ("+rem+" bytes remaining)");
            p += n; rem -= n; pos += n;
        }
    }

    // ------------------------------------------------------------------ reading

    @Override
    public Image openPreProcessedImage(int channelImageIdx, int timePoint) throws IOException {
        return readFrame(channelImageIdx, timePoint, null, -1);
    }

    @Override
    public Image openPreProcessedImage(int channelImageIdx, int timePoint, BoundingBox bounds) throws IOException {
        return readFrame(channelImageIdx, timePoint, bounds, -1);
    }

    @Override
    public Image openPreProcessedImagePlane(int z, int channelImageIdx, int timePoint) throws IOException {
        return readFrame(channelImageIdx, timePoint, null, z);
    }

    /**
     * Read one frame. The returned image matches the contract of {@link LocalTIFImageDAO}: full frame
     * with offset (0,0,0); with bounds (or for a single plane), the cropped content translated to the
     * clamped bounds x/y offsets (z offset reset to 0, as ImageReaderFile does for TIFF). A frame that
     * was not written (empty index entries) throws FileNotFoundException, as a missing TIFF file does.
     */
    Image readFrame(int c, int t, BoundingBox bounds, int planeZ) throws IOException {
        t = frameOf(c, t);
        Channel ch = channel(c);
        ArrayInfo info = loadInfo(ch, c);
        if (info==null) throw new FileNotFoundException(arrayMetaFile(c).getPath());
        if (t<0 || t>=info.T) throw new FileNotFoundException("frame "+t+" out of range for channel "+c+" of position "+position+" (T="+info.T+")");
        int s = t / info.st;
        int itLocal = (t % info.st) / info.ct;
        int row = t % info.ct;
        // a frame held in the write buffer (compressed, more than one frame per chunk): its chunk block is flushed
        // first, so that the read goes through the regular path and the store stays durable
        if (info.ct>1 && info.storedCompression!=Compression.NONE && ch.anyBuffers) flushBufferedBlock(ch, info, c, s, itLocal);
        // only multi-frame chunks are cached (a single-frame chunk is decoded for one frame); epoch before the index read
        boolean useCache = info.ct>1 && info.storedCompression!=Compression.NONE;
        long epoch = useCache ? cacheEpoch() : -1;
        FileChannel fch = shardChannel(ch, c, s, false, info);
        // index block of the frame: the chunks (itLocal, *, *, *) are contiguous in the index (C order, t first)
        int frameChunks = info.Z * info.nYc * info.nXc;
        long k0 = (long) itLocal * frameChunks;
        byte[] idxBlock = new byte[(int) (frameChunks * 16L)];
        readFully(fch, idxBlock, 0, idxBlock.length, k0*16);
        ByteBuffer ib = ByteBuffer.wrap(idxBlock);
        ib.order(ByteOrder.LITTLE_ENDIAN);
        // all the chunks of the frame must be indexed (a frame being written is indexed chunk by chunk: it becomes visible only once complete)
        for (int k = 0; k < frameChunks; ++k) {
            if (ib.getLong(k*16)==-1L && ib.getLong(k*16+8)==-1L)
                throw new FileNotFoundException("frame "+t+" of channel "+c+" was not written (position "+position+")");
        }
        // multi-frame chunks: the frames of a chunk block share its index entries, the written state is per frame
        // (a frame never written reads as missing even when other frames of its block are written)
        if (info.ct>1 && ch.writtenFrames!=null && !ch.writtenFrames[t])
            throw new FileNotFoundException("frame "+t+" of channel "+c+" was not written (position "+position+")");
        // crop range (inclusive), mirroring ImageReaderFile's handling of bounds for TIFF
        int x0, x1, y0, y1, z0, z1;
        boolean full = bounds==null && planeZ<0;
        if (bounds!=null) {
            x0 = bounds.sizeX()<=0 ? 0 : bounds.xMin();
            x1 = bounds.sizeX()<=0 ? info.X-1 : bounds.xMax();
            y0 = bounds.sizeY()<=0 ? 0 : bounds.yMin();
            y1 = bounds.sizeY()<=0 ? info.Y-1 : bounds.yMax();
            z0 = Math.max(bounds.zMin(), 0);
            z1 = Math.min(bounds.zMax(), info.Z-1);
            if (z0>z1) { z0=0; z1=info.Z-1; }
            x0 = Math.max(x0, 0); x1 = Math.min(x1, info.X-1);
            y0 = Math.max(y0, 0); y1 = Math.min(y1, info.Y-1);
            if (x0>x1 || y0>y1) throw new IllegalArgumentException("bounds out of image: "+bounds);
        } else if (planeZ>=0) {
            x0=0; x1=info.X-1; y0=0; y1=info.Y-1;
            if (planeZ<info.Z) { z0=planeZ; z1=planeZ; } // out of range z: full stack, as ImageReaderFile does
            else { z0=0; z1=info.Z-1; }
        } else {
            x0=0; x1=info.X-1; y0=0; y1=info.Y-1; z0=0; z1=info.Z-1;
        }
        int iz0=z0, iz1=z1, iy0=y0/info.cy, iy1=y1/info.cy, ix0=x0/info.cx, ix1=x1/info.cx;
        int xOut = x1-x0+1, yOut = y1-y0+1, zOut = iz1-iz0+1;
        int sliceBytes = info.cy * info.cx * info.itemSize;
        Object[] outPlanes = new Object[zOut];
        if (info.storedCompression==Compression.NONE) {
            // uncompressed: chunks of a (iz, iy) row band are contiguous -> one read per band, in place
            byte[] run = new byte[(ix1-ix0+1) * (int) info.chunkBytes];
            for (int iz = iz0; iz <= iz1; ++iz) {
                outPlanes[iz-iz0] = newPlaneArray(info, xOut*yOut);
                for (int iy = iy0; iy <= iy1; ++iy) {
                    int kBase = info.chunkIndex(itLocal, iz, iy, ix0);
                    readFully(fch, run, 0, run.length, info.chunkOffset(kBase));
                    for (int ix = ix0; ix <= ix1; ++ix) {
                        int base = (ix-ix0)*(int) info.chunkBytes + row*sliceBytes;
                        byte[] slice = Arrays.copyOfRange(run, base, base+sliceBytes);
                        extractSlice(slice, 0, info, iy, ix, x0, y0, x1, y1, xOut, outPlanes[iz-iz0]);
                    }
                }
            }
        } else {
            // compressed: chunks are at their index offsets; the decoded chunks are cached (reading a frame of a
            // multi-frame chunk decompresses the whole chunk, and a kymograph reads consecutive frames of the same
            // chunk), the chunks to read are merged in contiguous runs in one read
            int nNeeded = zOut * (iy1-iy0+1) * (ix1-ix0+1);
            long[] offs = new long[nNeeded];
            long[] lens = new long[nNeeded];
            int[] izs = new int[nNeeded], iys = new int[nNeeded], ixs = new int[nNeeded];
            byte[][] cached = new byte[nNeeded][];
            int n = 0;
            for (int iz = iz0; iz <= iz1; ++iz)
                for (int iy = iy0; iy <= iy1; ++iy)
                    for (int ix = ix0; ix <= ix1; ++ix) {
                        int blockIdx = iz*info.nYc*info.nXc + iy*info.nXc + ix; // position in the frame's index block (which starts at chunk (itLocal, 0, 0, 0))
                        offs[n] = ib.getLong(blockIdx*16);
                        lens[n] = ib.getLong(blockIdx*16+8);
                        izs[n]=iz; iys[n]=iy; ixs[n]=ix;
                        cached[n] = useCache ? cacheGet(chunkCacheKey(c, s, (long) itLocal * frameChunks + blockIdx)) : null;
                        n++;
                    }
            List<Integer> missList = new ArrayList<>();
            for (int q = 0; q < n; ++q) if (cached[q]==null) missList.add(q);
            Integer[] order = missList.toArray(new Integer[0]);
            Arrays.sort(order, (a, b) -> Long.compare(offs[a], offs[b]));
            int i = 0;
            while (i < order.length) {
                int j = i+1;
                while (j<order.length && offs[order[j]]==offs[order[j-1]]+lens[order[j-1]]) j++;
                int runLen = 0;
                for (int q = i; q < j; ++q) runLen += lens[order[q]];
                byte[] buf = new byte[runLen];
                readFully(fch, buf, 0, runLen, offs[order[i]]);
                int o = 0;
                for (int q = i; q < j; ++q) {
                    int cq = order[q];
                    byte[] comp = Arrays.copyOfRange(buf, o, o+(int) lens[cq]);
                    o += (int) lens[cq];
                    int iz = izs[cq], iy = iys[cq], ix = ixs[cq];
                    if (outPlanes[iz-iz0]==null) outPlanes[iz-iz0] = newPlaneArray(info, xOut*yOut);
                    // a multi-frame chunk holds ct frame rows: decompress the whole chunk (cached) and extract the frame's row
                    byte[] slice = decompress(comp, (int) info.chunkBytes, info.storedCompression);
                    chunkDiskReads.incrementAndGet();
                    if (useCache) cachePut(chunkCacheKey(c, s, (long) itLocal * frameChunks + iz*info.nYc*info.nXc + iy*info.nXc + ix), slice, epoch);
                    extractSlice(slice, row*sliceBytes, info, iy, ix, x0, y0, x1, y1, xOut, outPlanes[iz-iz0]);
                }
                i = j;
            }
            for (int q = 0; q < n; ++q) {
                if (cached[q]==null) continue;
                int iz = izs[q], iy = iys[q], ix = ixs[q];
                if (outPlanes[iz-iz0]==null) outPlanes[iz-iz0] = newPlaneArray(info, xOut*yOut);
                extractSlice(cached[q], row*sliceBytes, info, iy, ix, x0, y0, x1, y1, xOut, outPlanes[iz-iz0]);
            }
        }
        Image res = newImage(info, outPlanes, xOut, ch, t);
        res.setCalibration(info.scaleXY, info.scaleZ);
        if (!full) res.translate(x0, y0, 0); // as ImageReaderFile: cropped content translated to the bounds (z offset reset to 0)
        return res;
    }

    static Object newPlaneArray(ArrayInfo info, int len) {
        Class<? extends Image> tc = info.imageType;
        if (tc==ImageByte.class || tc==ImageFloat8Scale.class || tc==ImageFloatU8Scale.class) return new byte[len];
        if (tc==ImageShort.class || tc==ImageFloat16.class || tc==ImageFloat16Scale.class) return new short[len];
        if (tc==ImageInt.class) return new int[len];
        if (tc==ImageFloat.class) return new float[len];
        if (tc==ImageDouble.class) return new double[len];
        throw new IllegalStateException("unsupported image type: "+tc);
    }

    /** copy the pixels of one inner chunk slice into the output plane (crop window x0..x1, y0..y1): the slice holds
     * one frame row of a chunk (base = row offset in a multi-frame chunk, 0 for a single-frame chunk) */
    static void extractSlice(byte[] slice, int base, ArrayInfo info, int iy, int ix, int x0, int y0, int x1, int y1, int xOut, Object out) {
        int cy = info.cy, cx = info.cx, is = info.itemSize;
        int yLo = Math.max(y0, iy*cy), yHi = Math.min(y1, iy*cy+cy-1);
        int xLo = Math.max(x0, ix*cx), xHi = Math.min(x1, ix*cx+cx-1);
        if (out instanceof byte[]) {
            byte[] o = (byte[]) out;
            for (int gy = yLo; gy <= yHi; ++gy)
                for (int gx = xLo; gx <= xHi; ++gx)
                    o[(gy-y0)*xOut + (gx-x0)] = slice[base + ((gy-iy*cy)*cx + (gx-ix*cx))*is];
        } else if (out instanceof short[]) {
            short[] o = (short[]) out;
            for (int gy = yLo; gy <= yHi; ++gy)
                for (int gx = xLo; gx <= xHi; ++gx) {
                    int src = base + ((gy-iy*cy)*cx + (gx-ix*cx))*is;
                    o[(gy-y0)*xOut + (gx-x0)] = (short) ((slice[src] & 0xFF) | ((slice[src+1] & 0xFF)<<8));
                }
        } else if (out instanceof int[]) {
            int[] o = (int[]) out;
            for (int gy = yLo; gy <= yHi; ++gy)
                for (int gx = xLo; gx <= xHi; ++gx) {
                    int src = base + ((gy-iy*cy)*cx + (gx-ix*cx))*is;
                    int v = 0;
                    for (int b = 0; b < 4; ++b) v |= (slice[src+b] & 0xFF)<<(8*b);
                    o[(gy-y0)*xOut + (gx-x0)] = v;
                }
        } else if (out instanceof float[]) {
            float[] o = (float[]) out;
            for (int gy = yLo; gy <= yHi; ++gy)
                for (int gx = xLo; gx <= xHi; ++gx) {
                    int src = base + ((gy-iy*cy)*cx + (gx-ix*cx))*is;
                    int v = 0;
                    for (int b = 0; b < 4; ++b) v |= (slice[src+b] & 0xFF)<<(8*b);
                    o[(gy-y0)*xOut + (gx-x0)] = Float.intBitsToFloat(v);
                }
        } else if (out instanceof double[]) {
            double[] o = (double[]) out;
            for (int gy = yLo; gy <= yHi; ++gy)
                for (int gx = xLo; gx <= xHi; ++gx) {
                    int src = base + ((gy-iy*cy)*cx + (gx-ix*cx))*is;
                    long v = 0;
                    for (int b = 0; b < 8; ++b) v |= ((long) (slice[src+b] & 0xFF))<<(8*b);
                    o[(gy-y0)*xOut + (gx-x0)] = Double.longBitsToDouble(v);
                }
        } else {
            throw new IllegalStateException("unsupported output plane: "+out.getClass());
        }
    }

    Image newImage(ArrayInfo info, Object[] planes, int sizeX, Channel ch, int t) throws IOException {
        String name = info.name+"_t"+Utils.formatInteger(5, t);
        Class<? extends Image> tc = info.imageType;
        Image res;
        if (tc==ImageByte.class) res = new ImageByte(name, sizeX, bytes(planes));
        else if (tc==ImageShort.class) res = new ImageShort(name, sizeX, shorts(planes));
        else if (tc==ImageInt.class) res = new ImageInt(name, sizeX, ints(planes));
        else if (tc==ImageFloat.class) res = new ImageFloat(name, sizeX, floats(planes));
        else if (tc==ImageDouble.class) res = new ImageDouble(name, sizeX, doubles(planes));
        else if (tc==ImageFloat16.class) res = new ImageFloat16(name, sizeX, shorts(planes));
        else if (tc==ImageFloat16Scale.class || tc==ImageFloat8Scale.class || tc==ImageFloatU8Scale.class) {
            Double scale = ch.frameScale!=null && t<ch.frameScale.length ? ch.frameScale[t] : null;
            if (scale==null) throw new IOException("missing encoding scale for frame "+t+" of channel "+info.name+" of position "+position);
            Double offset = null;
            if (info.hasOffset) offset = ch.frameOffset!=null && t<ch.frameOffset.length ? ch.frameOffset[t] : null;
            if (tc==ImageFloat16Scale.class) res = new ImageFloat16Scale(name, sizeX, shorts(planes), scale, offset==null?0:offset);
            else if (tc==ImageFloat8Scale.class) res = new ImageFloat8Scale(name, sizeX, bytes(planes), scale);
            else res = new ImageFloatU8Scale(name, sizeX, bytes(planes), scale);
        }
        else throw new IllegalStateException("unsupported image type: "+tc);
        return res;
    }
    // the planes are held as Object[] (one primitive array per plane): rebuild the typed 2D arrays the image constructors need
    static byte[][] bytes(Object[] p) { byte[][] r = new byte[p.length][]; for (int i=0;i<p.length;++i) r[i]=(byte[])p[i]; return r; }
    static short[][] shorts(Object[] p) { short[][] r = new short[p.length][]; for (int i=0;i<p.length;++i) r[i]=(short[])p[i]; return r; }
    static int[][] ints(Object[] p) { int[][] r = new int[p.length][]; for (int i=0;i<p.length;++i) r[i]=(int[])p[i]; return r; }
    static float[][] floats(Object[] p) { float[][] r = new float[p.length][]; for (int i=0;i<p.length;++i) r[i]=(float[])p[i]; return r; }
    static double[][] doubles(Object[] p) { double[][] r = new double[p.length][]; for (int i=0;i<p.length;++i) r[i]=(double[])p[i]; return r; }
    // ------------------------------------------------------------------ metadata parsing

    ArrayInfo loadInfo(Channel ch, int c) throws IOException {
        ArrayInfo info = ch.info;
        if (info!=null) return info;
        synchronized (ch.lock) {
            info = ch.info;
            if (info!=null) return info;
            File meta = arrayMetaFile(c);
            if (!meta.exists()) return null;
            info = parseMeta(meta, ch, c);
            return info;
        }
    }

    @SuppressWarnings("unchecked")
    ArrayInfo parseMeta(File meta, Channel ch, int c) throws IOException {
        String json = new String(Files.readAllBytes(meta.toPath()), "UTF-8");
        Map<String, Object> root = MiniJson.parse(json);
        if (!"array".equals(root.get("node_type"))) throw new IOException("not an array: "+meta);
        List<?> shape = (List<?>) root.get("shape");
        if (shape==null || shape.size()!=4) throw new IOException("invalid shape in "+meta);
        int T = ((Number) shape.get(0)).intValue(), Z = ((Number) shape.get(1)).intValue(), Y = ((Number) shape.get(2)).intValue(), X = ((Number) shape.get(3)).intValue();
        String dtype = (String) root.get("data_type");
        Map<String, Object> grid = (Map<String, Object>) ((Map<String, Object>) root.get("chunk_grid")).get("configuration");
        List<?> gs = (List<?>) grid.get("chunk_shape");
        int st = ((Number) gs.get(0)).intValue();
        int shardZ = ((Number) gs.get(1)).intValue();
        int shardY = ((Number) gs.get(2)).intValue();
        int shardX = ((Number) gs.get(3)).intValue();
        if (shardZ!=Z) throw new IOException("shard Z ("+shardZ+") != array Z ("+Z+") in "+meta);
        Map<String, Object> sharding = null;
        for (Object codec : (List<?>) root.get("codecs")) {
            Map<String, Object> cm = (Map<String, Object>) codec;
            if ("sharding_indexed".equals(cm.get("name"))) sharding = (Map<String, Object>) cm.get("configuration");
        }
        if (sharding==null) throw new IOException("no sharding_indexed codec in "+meta);
        List<?> cs = (List<?>) sharding.get("chunk_shape");
        int ct = ((Number) cs.get(0)).intValue();
        int cz = ((Number) cs.get(1)).intValue();
        int cy = ((Number) cs.get(2)).intValue();
        int cx = ((Number) cs.get(3)).intValue();
        if (cz!=1) throw new IOException("inner chunk Z must be 1 in "+meta);
        if (st%ct!=0) throw new IOException("shard shape not a multiple of the inner chunk in "+meta);
        if (shardY%cy!=0 || shardX%cx!=0) throw new IOException("shard shape not a multiple of the inner chunk in "+meta);
        Compression storedCompression = Compression.NONE;
        for (Object codec : (List<?>) sharding.get("codecs")) {
            Map<String, Object> cm = (Map<String, Object>) codec;
            String nm = (String) cm.get("name");
            if ("gzip".equals(nm)) storedCompression = Compression.GZIP;
            else if ("zstd".equals(nm)) storedCompression = Compression.ZSTD;
            else if (!"bytes".equals(nm)) throw new IOException("unsupported inner codec: "+nm+" in "+meta);
        }
        boolean indexStart = "start".equals(sharding.get("index_location"));
        if (!indexStart) throw new IOException("unsupported index_location (must be start) in "+meta);
        for (Object codec : (List<?>) sharding.get("index_codecs")) {
            Map<String, Object> cm = (Map<String, Object>) codec;
            if (!"bytes".equals(cm.get("name"))) throw new IOException("unsupported index codec: "+cm.get("name")+" in "+meta);
        }
        // attributes
        Class<? extends Image> imageType = null;
        double scaleXY = 1, scaleZ = 1;
        Double[] frameScale = null, frameOffset = null;
        boolean[] writtenFrames = null;
        Map<String, Object> attrs = (Map<String, Object>) root.get("attributes");
        if (attrs!=null) {
            Map<String, Object> bm = (Map<String, Object>) attrs.get("bacmman");
            if (bm!=null) {
                if (bm.get("image_type")!=null) imageType = classOfImageType((String) bm.get("image_type"), dtype, meta);
                if (bm.get("scale_xy")!=null) scaleXY = ((Number) bm.get("scale_xy")).doubleValue();
                if (bm.get("scale_z")!=null) scaleZ = ((Number) bm.get("scale_z")).doubleValue();
                if (bm.get("frame_scale")!=null) frameScale = toDoubles((List<?>) bm.get("frame_scale"));
                if (bm.get("frame_offset")!=null) frameOffset = toDoubles((List<?>) bm.get("frame_offset"));
                if (bm.get("written_frames")!=null) {
                    try {
                        writtenFrames = base64ToBits((String) bm.get("written_frames"), T);
                    } catch (IllegalArgumentException e) {
                        throw new IOException("invalid written_frames attribute in "+meta, e);
                    }
                }
            }
        }
        if (imageType==null) imageType = defaultTypeOf(dtype, meta);
        boolean encoded = encodedType(imageType);
        if (encoded && frameScale==null) frameScale = new Double[T]; // frames written by this DAO always carry their parameters
        if (encoded && imageType==ImageFloat16Scale.class && frameOffset==null) frameOffset = new Double[T];
        ArrayInfo info = new ArrayInfo(T, Z, Y, X, ct, cy, cx, st, dtype, imageType, encoded, imageType==ImageFloat16Scale.class, scaleXY, scaleZ, position+"_c"+Utils.formatInteger(2, c), storedCompression);
        if (ch!=null) {
            ch.frameScale = frameScale;
            ch.frameOffset = frameOffset;
            ch.writtenFrames = info.ct>1 ? writtenFrames : null; // the written-frames attribute is only used for multi-frame chunks
            ch.info = info;
        }
        return info;
    }
    static Double[] toDoubles(List<?> list) {
        Double[] res = new Double[list.size()];
        for (int i = 0; i<list.size(); ++i) res[i] = list.get(i)==null ? null : ((Number) list.get(i)).doubleValue();
        return res;
    }
    static Class<? extends Image> classOfImageType(String name, String dtype, File meta) throws IOException {
        switch (name) {
            case "ImageByte": return ImageByte.class;
            case "ImageShort": return ImageShort.class;
            case "ImageInt": return ImageInt.class;
            case "ImageFloat": return ImageFloat.class;
            case "ImageDouble": return ImageDouble.class;
            case "ImageFloat16": return ImageFloat16.class;
            case "ImageFloat16Scale": return ImageFloat16Scale.class;
            case "ImageFloat8Scale": return ImageFloat8Scale.class;
            case "ImageFloatU8Scale": return ImageFloatU8Scale.class;
        }
        throw new IOException("unknown image type '"+name+"' in "+meta);
    }
    static Class<? extends Image> defaultTypeOf(String dtype, File meta) throws IOException {
        switch (dtype) { // arrays written by this DAO always carry image_type; this is a fallback for foreign arrays
            case "uint8": return ImageByte.class;
            case "uint16": return ImageShort.class;
            case "int32": return ImageInt.class;
            case "float32": return ImageFloat.class;
            case "float64": return ImageDouble.class;
            case "float16": return ImageFloat16.class;
        }
        throw new IOException("cannot infer an image type from data type '"+dtype+"' in "+meta);
    }

    // minimal JSON parser (objects, arrays, strings, numbers, booleans, null)

    @SuppressWarnings("unchecked")
    static class MiniJson {
        final String s;
        int p;
        MiniJson(String s) { this.s = s; }
        void ws() { while (p<s.length() && Character.isWhitespace(s.charAt(p))) p++; }
        Map<String, Object> obj() {
            ws();
            if (s.charAt(p)!='{') throw new IllegalStateException("not an object @"+p);
            p++;
            Map<String, Object> m = new HashMap<>();
            ws();
            if (s.charAt(p)=='}') { p++; return m; }
            while (true) {
                ws();
                String k = str();
                ws();
                if (s.charAt(p)!=':') throw new IllegalStateException("@"+p);
                p++;
                m.put(k, val());
                ws();
                char c = s.charAt(p++);
                if (c=='}') return m;
                if (c!=',') throw new IllegalStateException("@"+p);
            }
        }
        List<Object> arr() {
            ws();
            if (s.charAt(p)!='[') throw new IllegalStateException("not an array @"+p);
            p++;
            List<Object> l = new ArrayList<>();
            ws();
            if (s.charAt(p)==']') { p++; return l; }
            while (true) {
                l.add(val());
                ws();
                char c = s.charAt(p++);
                if (c==']') return l;
                if (c!=',') throw new IllegalStateException("@"+p);
            }
        }
        Object val() {
            ws();
            char c = s.charAt(p);
            if (c=='{') return obj();
            if (c=='[') return arr();
            if (c=='"') return str();
            if (c=='t') { p+=4; return Boolean.TRUE; }
            if (c=='f') { p+=5; return Boolean.FALSE; }
            if (c=='n') { p+=4; return null; }
            int st = p;
            while (p<s.length() && "-+.eE0123456789".indexOf(s.charAt(p))>=0) p++;
            String num = s.substring(st, p);
            return num.indexOf('.')>=0 || num.indexOf('e')>=0 || num.indexOf('E')>=0 ? (Object) Double.parseDouble(num) : (Object) Long.parseLong(num);
        }
        String str() {
            ws();
            if (s.charAt(p)!='"') throw new IllegalStateException("not a string @"+p);
            p++;
            StringBuilder sb = new StringBuilder();
            while (s.charAt(p)!='"') {
                char c = s.charAt(p++);
                if (c=='\\') {
                    char e = s.charAt(p++);
                    if (e=='n') sb.append('\n');
                    else if (e=='t') sb.append('\t');
                    else if (e=='u') { sb.append((char) Integer.parseInt(s.substring(p, p+4), 16)); p+=4; }
                    else sb.append(e);
                } else sb.append(c);
            }
            p++;
            return sb.toString();
        }
        static Map<String, Object> parse(String s) { return new MiniJson(s).obj(); }
    }

    // ------------------------------------------------------------------ deletion / lifecycle

    @Override
    public void deletePreProcessedImage(int channelImageIdx, int timePoint) throws IOException {
        int t = frameOf(channelImageIdx, timePoint);
        Channel ch = channel(channelImageIdx);
        ArrayInfo info = ch.info;
        if (info==null) info = loadInfo(ch, channelImageIdx);
        if (info==null) return; // no array: nothing to delete
        if (t<0 || t>=info.T) return;
        int s = t / info.st;
        // frame held in the write buffer (compressed, more than one frame per chunk): remove it from the buffer
        if (info.ct>1 && info.storedCompression!=Compression.NONE) {
            synchronized (ch.lock) {
                BlockBuffer bb = ch.writeBuffers.get(bufferKey(s, (t % info.st) / info.ct));
                if (bb!=null && bb.present[t % info.ct]) {
                    bb.present[t % info.ct] = false;
                    --bb.nPresent;
                    if (bb.nPresent==0) { // no frame left buffered: drop the block
                        ch.writeBuffers.remove(bb.key);
                        ch.bufferedBytes -= bb.bytes;
                        ch.anyBuffers = !ch.writeBuffers.isEmpty();
                    }
                }
            }
        }
        if (info.ct>1 && ch.writtenFrames!=null) {
            // the frames of a multi-frame chunk share their stored bytes: only the written state is cleared (the
            // frame reads as missing); the stored chunks are left untouched (no read-modify-write for a deletion)
            synchronized (ch.lock) {
                if (ch.writtenFrames[t]) {
                    ch.writtenFrames[t] = false;
                    writeMetaAtomic(arrayMetaFile(channelImageIdx), arrayMetaJson(info, ch.frameScale, ch.frameOffset, ch.writtenFrames));
                }
            }
            return;
        }
        int frameChunks = info.Z * info.nYc * info.nXc;
        long k0 = (long) ((t % info.st)/info.ct) * frameChunks;
        byte[] empty = new byte[frameChunks*16];
        Arrays.fill(empty, (byte) 0xFF); // index entries empty: the frame reads as missing (chunk bytes become unused gaps)
        synchronized (ch.lock) { // like every mutation of a shard: serialized with the writes and the compaction (compactShard replaces the file)
            File f = shardFile(channelImageIdx, s);
            if (!f.exists()) return;
            FileChannel fch = FileChannel.open(f.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE);
            try {
                writeFully(fch, empty, k0*16);
            } finally {
                fch.close();
            }
        }
        for (int k = 0; k < frameChunks; ++k) cacheInvalidate(channelImageIdx, s, k0+k); // the frame reads as missing: drop any decoded chunk of it
    }

    @Override
    public boolean isEmpty() {
        File dir = storeDir();
        if (!dir.isDirectory()) return true;
        File[] cdirs = dir.listFiles();
        if (cdirs==null) return true;
        for (File cdir : cdirs) {
            if (!cdir.isDirectory()) continue;
            File meta = new File(cdir, "zarr.json");
            if (!meta.exists()) continue;
            try {
                ArrayInfo info = parseMeta(meta, null, -1);
                for (int s = 0; s < info.nShards; ++s) {
                    File sf = shardFileOf(cdir, s);
                    if (!sf.exists()) continue;
                    try (FileChannel fch = FileChannel.open(sf.toPath(), StandardOpenOption.READ)) {
                        byte[] idx = new byte[(int) info.indexBytes];
                        readFully(fch, idx, 0, idx.length, 0);
                        ByteBuffer bb = ByteBuffer.wrap(idx);
                        bb.order(ByteOrder.LITTLE_ENDIAN);
                        for (int k = 0; k < info.chunksPerShard; ++k) {
                            if (bb.getLong(k*16)!=-1L) return false; // a frame has been written
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                logger.warn("could not check whether the Zarr store {} is empty: {}", dir, e.getMessage());
                return false; // conservative: do not hide existing images
            }
        }
        return true;
    }

    @Override
    public void eraseAll() {
        freeMemory(); // close the shard files first
        Utils.deleteDirectory(storeDir().getPath());
    }

    @Override
    public void freeMemory() {
        cacheClear();
        for (Map.Entry<Integer, Channel> e : channels.entrySet()) {
            Channel ch = e.getValue();
            try {
                flushBuffersForChannel(e.getKey(), ch); // the buffered frames must be on disk before the shard files are closed
            } catch (IOException ex) {
                logger.error("could not flush the buffered frames of channel {} of position {}: {}", e.getKey(), position, ex.getMessage());
            }
            closeShardFiles(ch);
            ch.info = null;
            ch.frameScale = null;
            ch.frameOffset = null;
            ch.writtenFrames = null;
            ch.writeBuffers.clear();
            ch.bufferedBytes = 0;
            ch.anyBuffers = false;
        }
        channels.clear();
    }

    @Override
    public BlankMask getPreProcessedImageProperties(int channelImageIdx) throws IOException {
        Channel ch = channel(channelImageIdx);
        ArrayInfo info = loadInfo(ch, channelImageIdx);
        if (info==null) throw new FileNotFoundException(arrayMetaFile(channelImageIdx).getPath());
        return new BlankMask(info.X, info.Y, info.Z, 0, 0, 0, info.scaleXY, info.scaleZ);
    }

    /**
     * Layout of the array stored for the channel: inner chunk shape (resolved: the full height / full width when the
     * array covers the whole frame), frames per file and compression of the inner chunks (the compression level is not
     * reported: -1). Used to compare a stored array with a configuration layout (e.g. to convert pre-processed images).
     * @return null if the channel has no array
     */
    public Layout getStoredLayout(int channelImageIdx) throws IOException {
        ArrayInfo info = loadInfo(channel(channelImageIdx), channelImageIdx);
        if (info==null) return null;
        return new Layout(info.ct, info.cy, info.cx, info.st, info.storedCompression, -1);
    }

    /**
     * Shape (T, Z, Y, X) of the array stored for the channel (as stored in zarr.json).
     * @return null if the channel has no array
     */
    public int[] getStoredShape(int channelImageIdx) throws IOException {
        ArrayInfo info = loadInfo(channel(channelImageIdx), channelImageIdx);
        if (info==null) return null;
        return new int[]{info.T, info.Z, info.Y, info.X};
    }

    /**
     * Tile size {x, y, z} of the inner chunks of the stored array of the channel: regions are read efficiently
     * (only the chunks intersecting the region are read). null if the channel has no array or if one chunk covers
     * the whole frame in x and y (FRAME layout: no gain from partial reads).
     */
    @Override
    public int[] getPartialReadTileSize(int channelImageIdx) {
        try {
            Channel ch = channel(channelImageIdx);
            ArrayInfo info = loadInfo(ch, channelImageIdx);
            if (info==null) return null; // no array: frames are not readable at all
            if (info.cx>=info.X && info.cy>=info.Y) return null; // one chunk covers the whole frame: whole-frame reads only
            return new int[]{info.cx, info.cy, 1};
        } catch (IOException | RuntimeException e) {
            logger.warn("could not determine the partial read tile size of channel {} of position {}: {}", channelImageIdx, position, e.getMessage());
            return null;
        }
    }

    /**
     * Empty image of the type of frame t of the channel (same class, per-frame encoding parameters and calibration
     * as the frame that would be read), without reading pixels; null if the frame does not exist (no array, frame
     * out of range, or empty index entries).
     */
    @Override
    public Image getPreProcessedImageType(int channelImageIdx, int timePoint) throws IOException {
        int t = frameOf(channelImageIdx, timePoint);
        Channel ch = channel(channelImageIdx);
        ArrayInfo info = loadInfo(ch, channelImageIdx);
        if (info==null) return null;
        if (t<0 || t>=info.T) return null;
        if (!frameWritten(ch, info, channelImageIdx, t)) return null;
        return newEmptyTypeImage(info, ch, t);
    }

    /** true if frame t can be read: held in the write buffer, marked written (multi-frame chunks: the written-frames
     * attribute) or its index entries are all written (as checked by readFrame) */
    boolean frameWritten(Channel ch, ArrayInfo info, int c, int t) throws IOException {
        if (info.ct>1 && info.storedCompression!=Compression.NONE && ch.anyBuffers) {
            BlockBuffer bb = ch.writeBuffers.get(bufferKey(t / info.st, (t % info.st) / info.ct));
            if (bb!=null && bb.present[t % info.ct]) return true;
        }
        if (info.ct>1 && ch.writtenFrames!=null) return ch.writtenFrames[t];
        int s = t / info.st;
        int itLocal = (t % info.st) / info.ct;
        FileChannel fch;
        try {
            fch = shardChannel(ch, c, s, false, info);
        } catch (FileNotFoundException e) {
            return false; // shard file missing: frame not written
        }
        int frameChunks = info.Z * info.nYc * info.nXc;
        long k0 = (long) itLocal * frameChunks;
        byte[] idxBlock = new byte[(int) (frameChunks * 16L)];
        readFully(fch, idxBlock, 0, idxBlock.length, k0*16);
        ByteBuffer ib = ByteBuffer.wrap(idxBlock);
        ib.order(ByteOrder.LITTLE_ENDIAN);
        for (int k = 0; k < frameChunks; ++k) {
            if (ib.getLong(k*16)==-1L && ib.getLong(k*16+8)==-1L) return false;
        }
        return true;
    }

    /** empty image of the stored type of the array, with the per-frame encoding parameters of frame t (no pixels read) */
    Image newEmptyTypeImage(ArrayInfo info, Channel ch, int t) throws IOException {
        String name = info.name+"_type_t"+Utils.formatInteger(5, t);
        bacmman.image.ImageProperties props = new bacmman.image.SimpleImageProperties(name, new bacmman.image.SimpleBoundingBox(0, -1, 0, -1, 0, -1), info.scaleXY, info.scaleZ);
        if (info.imageType==ImageByte.class) return new ImageByte(name, props);
        if (info.imageType==ImageShort.class) return new ImageShort(name, props);
        if (info.imageType==ImageInt.class) return new ImageInt(name, props);
        if (info.imageType==ImageFloat.class) return new ImageFloat(name, props);
        if (info.imageType==ImageDouble.class) return new ImageDouble(name, props);
        if (info.imageType==ImageFloat16.class) return new ImageFloat16(name, props);
        if (info.encoded) {
            Double scale = ch.frameScale!=null && t<ch.frameScale.length ? ch.frameScale[t] : null;
            if (scale==null) throw new IOException("missing encoding scale for frame "+t+" of channel "+info.name+" of position "+position);
            Double offset = null;
            if (info.hasOffset) offset = ch.frameOffset!=null && t<ch.frameOffset.length ? ch.frameOffset[t] : null;
            if (info.imageType==ImageFloat16Scale.class) return new ImageFloat16Scale(name, props, scale, offset==null?0:offset);
            if (info.imageType==ImageFloat8Scale.class) return new ImageFloat8Scale(name, props, scale);
            return new ImageFloatU8Scale(name, props, scale);
        }
        throw new IllegalStateException("unsupported image type: "+info.imageType);
    }

    @Override
    public String getImageExtension() {
        return ".zarr";
    }
}
