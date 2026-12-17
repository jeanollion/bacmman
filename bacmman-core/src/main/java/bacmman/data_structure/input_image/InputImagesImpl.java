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

import bacmman.core.Core;
import bacmman.data_structure.dao.DiskBackedTempImageDAO;
import bacmman.data_structure.dao.ImageDAO;
import bacmman.image.Image;
import static bacmman.image.Image.logger;
import bacmman.plugins.Autofocus;
import bacmman.plugins.MultichannelTransformation;
import bacmman.plugins.Transformation;
import bacmman.utils.*;

import java.io.IOException;
import java.util.*;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 *
 * @author Jean Ollion
 */
public class InputImagesImpl implements InputImages {
    InputImage[][] imageCT;
    int defaultTimePoint;
    int frameNumber, minFrame;
    int autofocusChannel=-1;
    Autofocus autofocusAlgo = null;
    Integer[] autofocusPlanes;
    double memoryProportionLimit;
    final LinkedList<UnaryPair<Integer>> lastUsedImages = new LinkedList<>();
    final String tmpDir;
    public InputImagesImpl(InputImage[][] imageCT, int defaultTimePoint, Pair<Integer, Autofocus> autofocusConfig, String tmpDir) {
        this.imageCT = imageCT;
        this.defaultTimePoint= defaultTimePoint;
        for (int c = 0; c<imageCT.length; ++c) if (imageCT[c].length>frameNumber) frameNumber = imageCT[c].length;
        if (autofocusConfig!=null) {
            this.autofocusChannel=autofocusConfig.key;
            this.autofocusAlgo=autofocusConfig.value;
        }
        autofocusPlanes = new Integer[frameNumber];
        this.tmpDir = tmpDir;
    }

    @Override
    public String getTmpDirectory() {
        return tmpDir;
    }

    @Override
    public boolean sourceImagesLinked() {
        return !imageCT[0][0].imageSources.isEmpty();
    }
    public void setDefaultTimePoint(int defaultTimePoint) {
        this.defaultTimePoint=defaultTimePoint;
    }
    @Override
    public void setMemoryProportionLimit(double memoryProportionLimit) {
        this.memoryProportionLimit = memoryProportionLimit;
    }
    public InputImagesImpl duplicate() {
        InputImage[][] imageCTDup = new InputImage[imageCT.length][];
        for (int i = 0; i<imageCT.length; ++i) {
            imageCTDup[i] = new InputImage[imageCT[i].length];
            for (int j = 0; j<imageCT[i].length; ++j) imageCTDup[i][j] = imageCT[i][j].duplicate();
        }
        return new InputImagesImpl(imageCTDup, defaultTimePoint, new Pair<>(autofocusChannel, autofocusAlgo), tmpDir).setMinFrame(minFrame);
    }

    public InputImagesImpl duplicate(int frameMin, int frameMaxExcluded, ImageDAO dao, ImageDAO daoTemp) {
        if (frameMin<0) throw new IllegalArgumentException("Frame min must be >=0");
        if (frameMin>=frameNumber) throw new IllegalArgumentException("Frame min must be < to frame number");
        if (frameMaxExcluded>frameNumber) throw new IllegalArgumentException("Frame max must be <= to frame number ("+frameMaxExcluded+">"+frameNumber+")");
        InputImage[][] imageCTDup = new InputImage[imageCT.length][];
        for (int c = 0; c<imageCT.length; ++c) { //channel
            if (singleFrameChannel(c)) {
                imageCTDup[c] = new InputImage[]{imageCT[c][0].duplicate(dao, daoTemp)};
            } else {
                imageCTDup[c] = new InputImage[frameMaxExcluded-frameMin];
                for (int t = frameMin; t<frameMaxExcluded; ++t) {
                    imageCTDup[c][t-frameMin] = imageCT[c][t].duplicate(dao, daoTemp);
                    imageCTDup[c][t-frameMin].setTimePoint(t-frameMin);
                }
            }
        }
        return new InputImagesImpl(imageCTDup, Math.min(frameMaxExcluded-1-frameMin, Math.max(defaultTimePoint-frameMin, 0)), new Pair<>(autofocusChannel, autofocusAlgo), tmpDir)
                .setMinFrame(minFrame+frameMin);
    }



    @Override public int getBestFocusPlane(int timePoint) {
        if (autofocusChannel>=0 && autofocusAlgo!=null) {
            if (autofocusPlanes[timePoint]==null) {
                Image im = null;
                try {
                    im = this.getImage(autofocusChannel, timePoint);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
                autofocusPlanes[timePoint] = autofocusAlgo.getBestFocusPlane(im, null);
            } 
            return autofocusPlanes[timePoint];
        } else return -1;
    }
    @Override public int getFrameNumber() {return frameNumber;}

    @Override
    public int getMinFrame() {
        return minFrame;
    }

    public InputImagesImpl setMinFrame(int minFrame) {
        this.minFrame = minFrame;
        return this;
    }

    @Override public int getChannelNumber() {return imageCT.length;}
    @Override public int getDefaultTimePoint() {return defaultTimePoint;}
    @Override public int getSourceSizeZ(int channelIdx) {return imageCT[channelIdx][0].imageSources.getSizeZ(channelIdx);}
    @Override public double getCalibratedTimePoint(int c, int t, int z) {
        if (imageCT==null) return Double.NaN;
        if (singleFrameChannel(c)) { // adjacent channel
            int c2=c;
            if (c>0) c2--;
            else {
                c2++;
                if (imageCT.length<=c2) return Double.NaN;
            }
            if (singleFrameChannel(c2)) {
                if (c>1) c2=c-2;
                else {
                    c2=c+2;
                    if (imageCT.length<=c2) return Double.NaN;
                }
                if (singleFrameChannel(c2)) return Double.NaN;
            }
            c=c2;
        }
        if (imageCT.length<=c || imageCT[c][t]==null || imageCT[c][t].imageSources==null  || imageCT[c].length<=t) return Double.NaN;
        return imageCT[c][t].imageSources.getCalibratedTimePoint(t, c, z);
    }
    @Override public boolean singleFrameChannel(int channelIdx) {
        return imageCT[channelIdx].length==1;
    }
    public void addTransformation(int inputChannel, int[] channelIndices, Transformation transfo) {
        if (channelIndices!=null) for (int c : channelIndices) addTransformation(c, transfo);
        else { // null channel indices either same or all
            if (transfo instanceof MultichannelTransformation) {
                if (((MultichannelTransformation)transfo).getOutputChannelSelectionMode()==MultichannelTransformation.OUTPUT_SELECTION_MODE.SAME) addTransformation(inputChannel, transfo);
                else for (int c = 0; c<getChannelNumber(); ++c) addTransformation(c, transfo); 
            } else if (inputChannel>=0) addTransformation(inputChannel, transfo);
            else for (int c = 0; c<getChannelNumber(); ++c) addTransformation(c, transfo); 
        }
    }
    
    public void addTransformation(int channelIdx, Transformation transfo) {
        for (int t = 0; t<this.imageCT[channelIdx].length; ++t) {
            imageCT[channelIdx][t].addTransformation(transfo);
        }
    }

    @Override public Image getImage(int channelIdx, int timePoint) throws IOException {
        if (imageCT[channelIdx].length==1) timePoint = 0;
        synchronized (lastUsedImages) {
            UnaryPair<Integer> p = new UnaryPair<>(channelIdx, timePoint);
            lastUsedImages.remove(p);
            lastUsedImages.addLast(p);
        }
        Image result = imageCT[channelIdx][timePoint].getImage();
        freeMemory(result.byteCount() * result.sizeXYZ());
        return result;
    }
    @Override public Image getRawPlane(int z, int channelIdx, int timePoint) throws IOException  {
        if (imageCT[channelIdx].length==1) timePoint = 0;
        return imageCT[channelIdx][timePoint].getRawPlane(z);
    }
    public boolean imageOpened(int channelIdx, int timePoint) {
        if (imageCT[channelIdx].length==1) timePoint = 0;
        return imageCT[channelIdx][timePoint].imageOpened();
    }
    public void flush(int channelIdx, int timePoint) {
        imageCT[channelIdx][timePoint].freeMemory();
        synchronized (lastUsedImages) {
            lastUsedImages.remove(new UnaryPair<>(channelIdx, timePoint));
        }
    }
    public Image[][] getImagesTC() throws IOException {
        return getImagesTC(0, this.getFrameNumber());
    }
    public Image[][] getImagesTC(int frameMin, int frameMaxExcluded, int... channels) throws IOException {
        if (channels==null || channels.length==0) channels = ArrayUtil.generateIntegerArray(this.getChannelNumber());
        if (frameMin>=this.getFrameNumber()) {
            frameMin=this.getFrameNumber()-1;
            frameMaxExcluded = this.getFrameNumber();
        }
        if (frameMaxExcluded<frameMin) {
            frameMin = 0;
            frameMaxExcluded = getFrameNumber();
        } else if (frameMaxExcluded==frameMin) frameMaxExcluded+=1;
        if (frameMaxExcluded>=this.getFrameNumber()) frameMaxExcluded = this.getFrameNumber();
        final Image[][] imagesTC = new Image[frameMaxExcluded-frameMin][channels.length];
        int cIdx = 0;
        for (int channelIdx : channels) {
            final int c = cIdx;
            final int fMin = frameMin;
            IOException[] ex = new IOException[1];
            IntStream.range(fMin, frameMaxExcluded).parallel().forEach( f-> {
                try {
                    imagesTC[f-fMin][c] = getImage(channelIdx, f).setName("Channel: "+channelIdx+" Frame: "+f);
                } catch (IOException e) {
                    if (ex[0] == null) ex[0] = e;
                }
                if (imagesTC[f-fMin][c]==null) throw new RuntimeException("could not open image: channel:" +channelIdx + " frame: "+f);
            });
            if (ex[0]!=null) throw ex[0];
            ++cIdx;
        }
        return imagesTC;
    }

    public void applyTransformationsAndSave(boolean close, boolean tempCheckPoint) {
        long tStart = System.currentTimeMillis();
        // start with modified channels
        List<Integer> modifiedChannels = IntStream.range(0, getChannelNumber()).filter(c -> IntStream.range(0, imageCT[c].length).anyMatch(f -> imageCT[c][f].modified())).mapToObj(c->c).sorted(Comparator.reverseOrder()).collect(Collectors.toList());
        List<Integer> unmodifiedChannels = IntStream.range(0, getChannelNumber()).filter(c -> !modifiedChannels.contains(c)).mapToObj(c->c).sorted(Comparator.reverseOrder()).collect(Collectors.toList());
        List<Integer> allChannels = new ArrayList<>(getChannelNumber());
        allChannels.addAll(modifiedChannels);
        allChannels.addAll(unmodifiedChannels);
        logger.debug("modified channels: {} unmodified: {}", modifiedChannels, unmodifiedChannels);
        allChannels.stream().forEachOrdered(c -> {
            InputImage[] imageF = imageCT[c];
            IntConsumer ex = f -> {
                if (!tempCheckPoint || ((imageF[f].imageOpened() || imageF[f].hasHighMemoryTransformations() || imageF[f].hasApplyDirectlyTransformations()) && (imageF[f].modified() || imageF[f].hasTransformations()))) {
                    try {
                        imageF[f].openAndSave(tempCheckPoint); // atomic: eviction / flush could otherwise free the image in between
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }
                if (close) {
                    imageF[f].freeMemory();
                    synchronized (lastUsedImages) {
                        lastUsedImages.remove(new UnaryPair<>(c, f));
                    }
                }
                if (f%100==0) System.gc();
            };
            ThreadRunner.parallelExecutionBySegments(ex, 0, imageF.length, Core.PRE_PROCESSING_WINDOW, s -> Core.waitDiskManagerFreeMemory());
            System.gc();
            logger.debug("after applying transformation for channel: {} -> {}", c, Utils.getMemoryUsage());
        });
        if (close) { // in case some image have been re-opened by the process of other channels -> close them
            allChannels.stream().forEachOrdered(c -> Arrays.stream(imageCT[c]).filter(InputImage::imageOpened).forEach(InputImage::freeMemory));
        }
        if (tempCheckPoint) writeTempImagesIfNeeded();
        long tEnd = System.currentTimeMillis();
        logger.debug("apply transformation & {} save: total time: {}, for {} time points and {} channels", tempCheckPoint ? "temp":"", tEnd-tStart, getFrameNumber(), getChannelNumber() );
    }

    private void freeMemory(long imageSize) {
        if (memoryProportionLimit == 0 || memoryProportionLimit == 1) return;
        double toFree = Utils.getMemoryUsageProportion() - memoryProportionLimit;
        if (toFree < memoryProportionLimit*0.1) return;
        synchronized (lastUsedImages) {
            toFree = Utils.getMemoryUsageProportion() - memoryProportionLimit;
            if (toFree < memoryProportionLimit*0.1) return;
            long maxImages = Utils.getTotalMemory() / imageSize;
            int nImagesToFree = Math.min(lastUsedImages.size()-1, (int) (maxImages * toFree * 1.1) ); // convert in number of images
            //if (nImagesToFree>0) logger.debug("free memory: proportion to free: {} used: {}/{} nImages to free {}/{}, usage per image: {}/{} max images: {}", toFree, Utils.getMemoryUsageProportion(), memoryProportionLimit, nImagesToFree, lastUsedImages.size(), imageSize/(1000d*1000d), Utils.getTotalMemory()/(1000*1000), maxImages);
            int freed = 0;
            int n = lastUsedImages.size() - 1; // the last one (just used) is kept
            List<UnaryPair<Integer>> inUse = new ArrayList<>();
            for (int i = 0; i<n && freed<nImagesToFree; ++i) {
                UnaryPair<Integer> p = lastUsedImages.pollFirst();
                if (p == null) break;
                int res;
                try {
                    res = imageCT[p.key][p.value].tryFreeMemory(); // non-blocking: images in use are skipped (blocking could deadlock, see InputImage.lock)
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
                if (res == InputImage.FREED) ++freed;
                else if (res == InputImage.IN_USE) inUse.add(p);
            }
            lastUsedImages.addAll(inUse); // in use: considered as most recently used
            System.gc();
            //logger.debug("after free memory: memory used: {}/{} remaining images: {}", Utils.getMemoryUsageProportion(), memoryProportionLimit, lastUsedImages.size());
        }
        writeTempImagesIfNeeded();
    }

    /**
     * Intermediate images saved with a {@link DiskBackedTempImageDAO} stay in memory: they are written to disk only if memory usage is above the limit, until it is below the limit
     */
    private void writeTempImagesIfNeeded() {
        if (memoryProportionLimit <= 0 || memoryProportionLimit >= 1) return;
        ImageDAO daoTemp = imageCT[0][0].daoTemp;
        if (!(daoTemp instanceof DiskBackedTempImageDAO) || Utils.getMemoryUsageProportion() <= memoryProportionLimit) return;
        try {
            ((DiskBackedTempImageDAO) daoTemp).freeMemory(memoryProportionLimit);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public void deleteFromDAO() {
        for (int c = 0; c<getChannelNumber(); ++c) {
            for (int t = 0; t<imageCT[c].length; ++t) {
                try {
                    imageCT[c][t].deleteFromDAO(false);
                    imageCT[c][t].deleteFromDAO(true);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        }
    }
    
    @Override 
    public void freeMemory() {
        imageCT[0][0].imageSources.freeMemory();
        for (int c = 0; c<getChannelNumber(); ++c) {
            for (int t = 0; t<imageCT[c].length; ++t) {
                imageCT[c][t].freeMemory();
                try {
                    imageCT[c][t].deleteFromDAO(true);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        }
        synchronized (lastUsedImages) {
            lastUsedImages.clear();
        }
    }

}
