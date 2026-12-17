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
package bacmman.data_structure.input_image;

import bacmman.configuration.parameters.Parameter;
import bacmman.data_structure.dao.ImageDAO;
import bacmman.image.BlankMask;
import bacmman.image.BoundingBox;
import bacmman.data_structure.image_container.MemoryImageContainer;
import bacmman.data_structure.image_container.MultipleImageContainer;
import bacmman.image.Image;
import bacmman.image.ImageByte;
import bacmman.plugins.Transformation;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.fail;

/**
 * Concurrency test for {@link InputImage#getImage()} vs. {@link InputImage#freeMemory()}.
 *
 * getImage() loads the image then returns the image field; concurrently, freeMemory() (called by the
 * InputImagesImpl memory-pressure eviction and by flush()) sets the image field to null. Without
 * proper locking, getImage() can return null (or pass a null image to a transformation), which
 * produced production NPEs like:
 * NullPointerException: Cannot invoke "bacmman.image.Image.byteCount()" because "result" is null
 *   at bacmman.data_structure.input_image.InputImagesImpl.getImage(InputImagesImpl.java:189)
 */
public class InputImageConcurrencyTest {

    static final int CHANNELS = 2, FRAMES = 4, SIZE = 64;
    static final long DURATION_MS = 2000;
    static final long JOIN_TIMEOUT_MS = 20000;

    static MultipleImageContainer createContainer() {
        Image[][] imageCT = new Image[CHANNELS][FRAMES];
        for (int c = 0; c < CHANNELS; ++c) {
            for (int t = 0; t < FRAMES; ++t) {
                imageCT[c][t] = new ImageByte("c" + c + "t" + t, SIZE, SIZE, 1);
            }
        }
        return new MemoryImageContainer(imageCT);
    }

    static InputImage newInputImage(MultipleImageContainer container, int channel, int frame) {
        return new InputImage(channel, channel, frame, frame, "test", container, null, null);
    }

    static List<InputImage> newImages(MultipleImageContainer container) {
        List<InputImage> images = new ArrayList<>();
        for (int c = 0; c < CHANNELS; ++c) {
            for (int t = 0; t < FRAMES; ++t) {
                images.add(newInputImage(container, c, t));
            }
        }
        return images;
    }

    /**
     * Runs reader threads (calling getImage()) and evictor threads (running evictorBody) for DURATION_MS.
     * Fails if any thread throws, if getImage() returns null, or if a thread does not finish after the
     * stop flag is set (deadlock).
     */
    static void runStress(final List<InputImage> images, final ConcurrentLinkedQueue<Throwable> failures,
                          final Runnable evictorBody, int nReaders, int nEvictors) throws InterruptedException {
        final AtomicBoolean stop = new AtomicBoolean(false);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < nReaders; ++i) {
            final int idx = i;
            Thread th = new Thread(new Runnable() {
                @Override public void run() {
                    Random rnd = new Random();
                    while (!stop.get()) {
                        InputImage ii = images.get(rnd.nextInt(images.size()));
                        try {
                            Image img = ii.getImage();
                            if (img == null) {
                                failures.add(new AssertionError("getImage() returned null for channel " + ii.channelIdx + " frame " + ii.frame));
                            }
                        } catch (Throwable e) {
                            failures.add(e);
                        }
                    }
                }
            }, "reader-" + idx);
            threads.add(th);
        }
        for (int i = 0; i < nEvictors; ++i) {
            final int idx = i;
            Thread th = new Thread(new Runnable() {
                @Override public void run() {
                    Random rnd = new Random();
                    while (!stop.get()) {
                        try {
                            evictorBody.run();
                        } catch (Throwable e) {
                            failures.add(e);
                        }
                        // keep the random selection meaningful for bodies that use it
                        if (rnd.nextInt(100) == 0) Thread.yield();
                    }
                }
            }, "evictor-" + idx);
            threads.add(th);
        }
        for (Thread th : threads) th.start();
        Thread.sleep(DURATION_MS);
        stop.set(true);
        for (Thread th : threads) {
            th.join(JOIN_TIMEOUT_MS);
            if (th.isAlive()) {
                fail("thread " + th.getName() + " did not finish within " + JOIN_TIMEOUT_MS + " ms after the stop flag (possible deadlock)");
            }
        }
        if (!failures.isEmpty()) {
            Throwable e = failures.peek();
            fail(failures.size() + " failure(s) during stress test; first failure: " + e);
        }
    }

    /**
     * getImage() on a set of InputImages, while other threads repeatedly call freeMemory() on the same
     * InputImages (as InputImagesImpl.freeMemory/flush do): getImage() must never return null nor throw.
     */
    @Test(timeout = 60000)
    public void testGetImageNeverNullUnderConcurrentFreeMemory() throws Exception {
        final MultipleImageContainer container = createContainer();
        final List<InputImage> images = newImages(container);
        ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        runStress(images, failures, new Runnable() {
            @Override public void run() {
                for (InputImage ii : images) {
                    ii.freeMemory();
                }
            }
        }, 4, 2);
    }

    /**
     * Same, but the InputImages have transformations: freeMemory() may null the image field while a
     * transformation is being applied (or between loading and applying it). getImage() must still never
     * return null nor throw (the transformation must never receive a null image).
     */
    @Test(timeout = 60000)
    public void testGetImageNeverNullUnderConcurrentFreeMemoryWithTransformation() throws Exception {
        final MultipleImageContainer container = createContainer();
        final AtomicReference<InputImage> inUse = new AtomicReference<>();
        final ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        final AtomicBoolean stop = new AtomicBoolean(false);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; ++i) {
            final int idx = i;
            Thread th = new Thread(new Runnable() {
                @Override public void run() {
                    Random rnd = new Random();
                    while (!stop.get()) {
                        InputImage ii = newInputImage(container, rnd.nextInt(CHANNELS), rnd.nextInt(FRAMES));
                        ii.addTransformation(new NullDetectingTransformation());
                        inUse.set(ii);
                        try {
                            Image img = ii.getImage();
                            if (img == null) {
                                failures.add(new AssertionError("getImage() returned null for channel " + ii.channelIdx + " frame " + ii.frame));
                            }
                        } catch (Throwable e) {
                            failures.add(e);
                        } finally {
                            inUse.compareAndSet(ii, null);
                        }
                    }
                }
            }, "reader-with-transformation-" + idx);
            threads.add(th);
        }
        for (int i = 0; i < 2; ++i) {
            final int idx = i;
            Thread th = new Thread(new Runnable() {
                @Override public void run() {
                    while (!stop.get()) {
                        InputImage ii = inUse.get();
                        if (ii != null) {
                            try {
                                ii.freeMemory();
                            } catch (Throwable e) {
                                failures.add(e);
                            }
                        }
                    }
                }
            }, "evictor-in-use-" + idx);
            threads.add(th);
        }
        for (Thread th : threads) th.start();
        Thread.sleep(DURATION_MS);
        stop.set(true);
        for (Thread th : threads) {
            th.join(JOIN_TIMEOUT_MS);
            if (th.isAlive()) {
                fail("thread " + th.getName() + " did not finish within " + JOIN_TIMEOUT_MS + " ms after the stop flag (possible deadlock)");
            }
        }
        if (!failures.isEmpty()) {
            Throwable e = failures.peek();
            fail(failures.size() + " failure(s) during stress test; first failure: " + e);
        }
    }

    /**
     * The InputImagesImpl eviction path: with a low memoryProportionLimit, every getImage() call runs the
     * memory-pressure eviction (InputImagesImpl.freeMemory(long)), which frees other images that may be
     * loaded in parallel; flush() frees without any lock. getImage() through InputImagesImpl must never
     * return null nor throw.
     */
    @Test(timeout = 60000)
    public void testInputImagesGetImageNeverNullUnderEvictionAndFlush() throws Exception {
        final MultipleImageContainer container = createContainer();
        InputImage[][] imageCT = new InputImage[CHANNELS][FRAMES];
        for (int c = 0; c < CHANNELS; ++c) {
            for (int t = 0; t < FRAMES; ++t) {
                imageCT[c][t] = newInputImage(container, c, t);
            }
        }
        final InputImagesImpl inputImages = new InputImagesImpl(imageCT, 0, null, null);
        inputImages.setMemoryProportionLimit(0.05); // low limit -> eviction runs on (almost) every getImage()
        final ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        final AtomicBoolean stop = new AtomicBoolean(false);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; ++i) {
            final int idx = i;
            Thread th = new Thread(new Runnable() {
                @Override public void run() {
                    Random rnd = new Random();
                    while (!stop.get()) {
                        int c = rnd.nextInt(CHANNELS), t = rnd.nextInt(FRAMES);
                        try {
                            Image img = inputImages.getImage(c, t);
                            if (img == null) {
                                failures.add(new AssertionError("InputImagesImpl.getImage() returned null for channel " + c + " frame " + t));
                            }
                        } catch (Throwable e) {
                            failures.add(e);
                        }
                    }
                }
            }, "inputImages-reader-" + idx);
            threads.add(th);
        }
        for (int i = 0; i < 2; ++i) {
            final int idx = i;
            Thread th = new Thread(new Runnable() {
                @Override public void run() {
                    Random rnd = new Random();
                    while (!stop.get()) {
                        int c = rnd.nextInt(CHANNELS), t = rnd.nextInt(FRAMES);
                        try {
                            inputImages.flush(c, t);
                        } catch (Throwable e) {
                            failures.add(e);
                        }
                    }
                }
            }, "inputImages-flusher-" + idx);
            threads.add(th);
        }
        for (Thread th : threads) th.start();
        Thread.sleep(DURATION_MS);
        stop.set(true);
        for (Thread th : threads) {
            th.join(JOIN_TIMEOUT_MS);
            if (th.isAlive()) {
                fail("thread " + th.getName() + " did not finish within " + JOIN_TIMEOUT_MS + " ms after the stop flag (possible deadlock)");
            }
        }
        if (!failures.isEmpty()) {
            Throwable e = failures.peek();
            fail(failures.size() + " failure(s) during stress test; first failure: " + e);
        }
    }

    /** Runnable alternating load and free of all images: the image field is concurrently set and nulled. */
    static Runnable loadAndFree(final List<InputImage> images) {
        return new Runnable() {
            @Override public void run() {
                for (InputImage ii : images) {
                    try {
                        ii.getImage();
                    } catch (java.io.IOException e) {
                        throw new RuntimeException(e);
                    }
                    ii.freeMemory();
                }
            }
        };
    }

    /** Runs readerBody in reader threads and evictorBody in evictor threads for DURATION_MS; any throwable is a failure. */
    static void runStress(final Runnable readerBody, final Runnable evictorBody) throws InterruptedException {
        final ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
        final AtomicBoolean stop = new AtomicBoolean(false);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 6; ++i) {
            final Runnable body = i < 4 ? readerBody : evictorBody;
            threads.add(new Thread(new Runnable() {
                @Override public void run() {
                    while (!stop.get()) {
                        try {
                            body.run();
                        } catch (Throwable e) {
                            failures.add(e);
                        }
                    }
                }
            }, (i < 4 ? "reader-" : "evictor-") + i));
        }
        for (Thread th : threads) th.start();
        Thread.sleep(DURATION_MS);
        stop.set(true);
        for (Thread th : threads) {
            th.join(JOIN_TIMEOUT_MS);
            if (th.isAlive()) fail("thread " + th.getName() + " did not finish within " + JOIN_TIMEOUT_MS + " ms after the stop flag (possible deadlock)");
        }
        if (!failures.isEmpty()) fail(failures.size() + " failure(s) during stress test; first failure: " + failures.peek());
    }

    /** getRawPlane() reads the opened image if any: it must not fail when the image is freed concurrently. */
    @Test(timeout = 60000)
    public void testGetRawPlaneUnderConcurrentFreeMemory() throws Exception {
        final List<InputImage> images = newImages(createContainer());
        runStress(new Runnable() {
            @Override public void run() {
                for (InputImage ii : images) {
                    try {
                        if (ii.getRawPlane(0) == null) throw new AssertionError("getRawPlane returned null");
                    } catch (java.io.IOException e) {
                        throw new RuntimeException(e);
                    }
                }
            }
        }, loadAndFree(images));
    }

    /** duplicate() copies the opened image if any: it must not fail when the image is freed concurrently. */
    @Test(timeout = 60000)
    public void testDuplicateUnderConcurrentFreeMemory() throws Exception {
        final List<InputImage> images = newImages(createContainer());
        runStress(new Runnable() {
            @Override public void run() {
                for (InputImage ii : images) ii.duplicate();
            }
        }, loadAndFree(images));
    }

    /**
     * InputImagesImpl.applyTransformationsAndSave opens then saves each image: an image freed in between
     * (by eviction / flush in another thread) must not lead to saving a null image.
     */
    @Test(timeout = 60000)
    public void testApplyTransformationsAndSaveUnderConcurrentFreeMemory() throws Exception {
        final MultipleImageContainer container = createContainer();
        final ImageDAO dao = new NullCheckingImageDAO();
        InputImage[][] imageCT = new InputImage[CHANNELS][FRAMES];
        final List<InputImage> images = new ArrayList<>();
        for (int c = 0; c < CHANNELS; ++c) {
            for (int t = 0; t < FRAMES; ++t) {
                imageCT[c][t] = new InputImage(c, c, t, t, "test", container, dao, dao);
                images.add(imageCT[c][t]);
            }
        }
        final InputImagesImpl inputImages = new InputImagesImpl(imageCT, 0, null, null);
        runStress(new Runnable() {
            @Override public void run() {
                inputImages.applyTransformationsAndSave(false, false);
            }
        }, new Runnable() {
            @Override public void run() {
                for (InputImage ii : images) ii.freeMemory();
            }
        });
    }

    /** In-memory DAO that fails if asked to write a null image. */
    static class NullCheckingImageDAO implements ImageDAO {
        @Override public void freeMemory() {}
        @Override public void eraseAll() {}
        @Override public String getImageExtension() { return ".tif"; }
        @Override public Image openPreProcessedImage(int channelImageIdx, int timePoint) { return new ImageByte("dao", SIZE, SIZE, 1); }
        @Override public Image openPreProcessedImage(int channelImageIdx, int timePoint, BoundingBox bounds) { return openPreProcessedImage(channelImageIdx, timePoint); }
        @Override public Image openPreProcessedImagePlane(int z, int channelImageIdx, int timePoint) { return openPreProcessedImage(channelImageIdx, timePoint); }
        @Override public BlankMask getPreProcessedImageProperties(int channelImageIdx) { return new BlankMask(SIZE, SIZE, 1); }
        @Override public void writePreProcessedImage(Image image, int channelImageIdx, int timePoint) {
            if (image == null) throw new IllegalStateException("null image written for channel " + channelImageIdx + " frame " + timePoint);
        }
        @Override public void deletePreProcessedImage(int channelImageIdx, int timePoint) {}
        @Override public boolean isEmpty() { return true; }
    }

    /** In-memory DAO storing images (used as temporary DAO). */
    static class MapImageDAO extends NullCheckingImageDAO {
        final java.util.Map<String, Image> images = new java.util.concurrent.ConcurrentHashMap<>();
        @Override public Image openPreProcessedImage(int c, int t) {
            Image im = images.get(c + "_" + t);
            return im == null ? null : im.duplicate();
        }
        @Override public void writePreProcessedImage(Image image, int c, int t) {
            super.writePreProcessedImage(image, c, t);
            images.put(c + "_" + t, image.duplicate());
        }
        @Override public void deletePreProcessedImage(int c, int t) { images.remove(c + "_" + t); }
    }

    /** Like MixChannel / CopyTo: reads another channel through InputImages inside applyTransformation, and adds 1 to all pixels. */
    static class ReadOtherChannelTransformation implements Transformation {
        final AtomicReference<InputImages> inputImages;
        ReadOtherChannelTransformation(AtomicReference<InputImages> inputImages) { this.inputImages = inputImages; }
        @Override public Parameter[] getParameters() { return new Parameter[0]; }
        @Override public Image applyTransformation(int channelIdx, int timePoint, Image image) {
            try {
                if (inputImages.get().getImage(0, timePoint) == null) throw new IllegalStateException("null other channel image");
            } catch (java.io.IOException e) {
                throw new RuntimeException(e);
            }
            Image res = image.duplicate();
            for (int i = 0; i < res.sizeXY(); ++i) res.setPixel(i % SIZE, i / SIZE, 0, image.getPixel(i % SIZE, i / SIZE, 0) + 1);
            return res;
        }
    }

    static InputImagesImpl readOtherChannelInputImages(int frames, ImageDAO daoTemp) {
        Image[][] raw = new Image[CHANNELS][frames];
        for (int c = 0; c < CHANNELS; ++c) for (int t = 0; t < frames; ++t) raw[c][t] = new ImageByte("c" + c + "t" + t, SIZE, SIZE, 1);
        MultipleImageContainer container = new MemoryImageContainer(raw);
        AtomicReference<InputImages> ref = new AtomicReference<>();
        InputImage[][] imageCT = new InputImage[CHANNELS][frames];
        for (int c = 0; c < CHANNELS; ++c) {
            for (int t = 0; t < frames; ++t) {
                imageCT[c][t] = new InputImage(c, c, t, t, "test", container, daoTemp, daoTemp);
                if (c == 1) imageCT[c][t].addTransformation(new ReadOtherChannelTransformation(ref));
            }
        }
        InputImagesImpl inputImages = new InputImagesImpl(imageCT, 0, null, null);
        inputImages.setMemoryProportionLimit(1e-9); // any memory usage is above the limit: eviction runs on every getImage(), whatever the JVM state
        ref.set(inputImages);
        return inputImages;
    }

    /**
     * A transformation reading other images through InputImages (MixChannel, CopyTo) runs eviction while holding the lock of
     * the image being transformed: eviction must not wait for images in use (lock-order inversion with lastUsedImages -> deadlock).
     */
    @Test(timeout = 120000)
    public void testNoDeadlockWithTransformationReadingInputImages() throws Exception {
        final int frames = 16;
        long end = System.currentTimeMillis() + DURATION_MS;
        int round = 0;
        while (System.currentTimeMillis() < end) {
            final InputImagesImpl inputImages = readOtherChannelInputImages(frames, new MapImageDAO());
            final ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < 4; ++i) {
                final int offset = i;
                Thread th = new Thread(new Runnable() {
                    @Override public void run() {
                        for (int t = 0; t < frames; ++t) {
                            try {
                                if (inputImages.getImage(1, (t + offset * 4) % frames) == null) failures.add(new AssertionError("null image"));
                            } catch (Throwable e) {
                                failures.add(e);
                            }
                        }
                    }
                }, "round" + round + "-reader-" + i);
                th.setDaemon(true); // deadlocked threads must not prevent the JVM from exiting
                threads.add(th);
            }
            for (Thread th : threads) th.start();
            for (Thread th : threads) {
                th.join(JOIN_TIMEOUT_MS);
                if (th.isAlive()) fail("deadlock: thread " + th.getName() + " did not finish within " + JOIN_TIMEOUT_MS + " ms (round " + round + ")");
            }
            if (!failures.isEmpty()) fail(failures.size() + " failure(s); first failure: " + failures.peek());
            ++round;
        }
    }

    /**
     * Eviction run by a transformation (through InputImages.getImage) must not save / free the image being transformed by the
     * same thread: the half-transformed image would be stored in the temporary DAO and reloaded later instead of the transformed one.
     */
    @Test(timeout = 60000)
    public void testEvictionDuringTransformationDoesNotStoreStaleImage() throws Exception {
        MapImageDAO daoTemp = new MapImageDAO();
        InputImagesImpl inputImages = readOtherChannelInputImages(1, daoTemp);
        Image transformed = inputImages.getImage(1, 0);
        org.junit.Assert.assertEquals("transformed value", 1, transformed.getPixel(0, 0, 0), 0);
        inputImages.getImage(1, 0); // (1, 0) last used before (0, 0)
        inputImages.getImage(0, 0); // eviction: (1, 0) is modified -> saved to the temporary DAO and freed
        org.junit.Assert.assertFalse("image should have been evicted", inputImages.imageOpened(1, 0));
        Image reloaded = inputImages.getImage(1, 0);
        org.junit.Assert.assertEquals("reloaded image must be the transformed image", 1, reloaded.getPixel(0, 0, 0), 0);
    }

    /**
     * A transformation that fails loudly if it receives a null image (which happens when the InputImage
     * image field is freed concurrently while the transformation is being applied).
     */
    static class NullDetectingTransformation implements Transformation {
        @Override
        public Parameter[] getParameters() {
            return new Parameter[0];
        }

        @Override
        public Image applyTransformation(int channelIdx, int timePoint, Image image) {
            if (image == null) {
                throw new IllegalStateException("Transformation received a null image for channel " + channelIdx + " frame " + timePoint + " (image was freed concurrently)");
            }
            // small busy work to widen the window during which the image field may be freed concurrently
            long start = System.nanoTime();
            while (System.nanoTime() - start < 20000) { /* 20 us */ }
            return image;
        }
    }
}