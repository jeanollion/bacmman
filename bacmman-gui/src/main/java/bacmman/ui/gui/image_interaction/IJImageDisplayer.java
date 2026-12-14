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
package bacmman.ui.gui.image_interaction;

import java.awt.event.WindowEvent;
import java.awt.event.WindowAdapter;
import bacmman.data_structure.Region;
import bacmman.data_structure.region_container.roi.IJRoi3D;
import bacmman.image.*;
import bacmman.image.Image;
import bacmman.image.io.TimeLapseInteractiveImageFactory;
import bacmman.utils.geom.Point;
import bacmman.utils.geom.Vector;
import ij.*;
import bacmman.image.wrappers.IJImageWrapper;
import ij.gui.*;
import ij.plugin.frame.SyncWindows;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.*;
import java.awt.event.MouseWheelListener;
import java.awt.event.WindowListener;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.function.IntFunction;

/**
 *
 * @author Jean Ollion
 */
public class IJImageDisplayer implements ImageDisplayer<ImagePlus> , OverlayDisplayer{
    static Logger logger = LoggerFactory.getLogger(IJImageDisplayer.class);
    protected HashMap<Image, ImagePlus> displayedImages=new HashMap<>();
    protected HashMap<ImagePlus, Image> displayedImagesInv=new HashMap<>();
    protected HashMap<Image, Runnable> runOnClose = new HashMap<>();
    protected final Object mapLock = new Object(); // maps are modified by worker threads (flush) and the EDT (window listeners)
    @Override
    public void removeImage(Image image) {
        Runnable roc;
        synchronized (mapLock) { // called on the EDT (window listener) possibly while flush runs on a worker thread
            ImagePlus displayedImage = displayedImages.remove(image);
            if (displayedImage != null) displayedImagesInv.remove(displayedImage);
            roc = runOnClose.remove(image);
        }
        if (roc != null) roc.run();
    }
    @Override public ImagePlus displayImage(Image image, double... displayRange) {
        if (imageExistsButHasBeenClosed(image)) {
            displayedImagesInv.remove(displayedImages.get(image));
            displayedImages.remove(image);
        }
        ImagePlus ip = getImage(image);
        if (!(image instanceof LazyImage5D)) {
            logger.debug("getting display range...");
            if (displayRange.length == 0) displayRange = ImageDisplayer.getDisplayRange(image, null);
            else if (displayRange.length == 1) {
                double[] dispRange = ImageDisplayer.getDisplayRange(image, null);
                dispRange[0] = displayRange[0];
                displayRange = dispRange;
            } else if (displayRange.length >= 2) {
                if (displayRange[1] <= displayRange[0]) {
                    double[] dispRange = ImageDisplayer.getDisplayRange(image, null);
                    displayRange[1] = dispRange[1];
                }
            }
            ip.setDisplayRange(displayRange[0], displayRange[1]);
        }

        //logger.debug("show image:w={}, h={}, disp: {}", ip.getWidth(), ip.getHeight(), displayRange);
        if (!ip.isVisible()) {
            ip.show();
            if (ip.getWindow() != null) { // release the image when its window is closed. Images registered by the image window manager are also released by its own listener: removing twice has no effect
                ip.getWindow().addWindowListener(new WindowAdapter() {
                    @Override
                    public void windowClosed(WindowEvent e) {
                        ImagePlus current = displayedImages.get(image);
                        if (current == null || current == ip) removeImage(image); // the image may have been displayed again in another window. null: already removed (e.g. flush / close) but runOnClose may still need to be run
                    }
                });
            }
            InteractiveImage im = ImageWindowManagerFactory.getImageManager().getInteractiveImage(image);
            logger.debug("im shown. interactive image is null? {}", im==null);
            if (im != null) {
                TimeLapseInteractiveImageFactory.DIRECTION dir = getDirection(im);
                NeighborSlicePosition nextPos = getNextPosFunction(im);
                addMouseWheelListener(ip, dir, nextPos);
            } else addMouseWheelListener(ip, TimeLapseInteractiveImageFactory.DIRECTION.T, null);
            ImageWindowManagerFactory.getImageManager().addLocalZoom(ip.getCanvas());
        }
        return ip;
    }

    /**
     * Position of the view when the display switches to a neighbor slice of a kymograph
     */
    @FunctionalInterface
    public interface NeighborSlicePosition {
        /**
         * @param currentSlice index of the displayed slice
         * @param neighborSlice index of the slice to display (currentSlice + 1 or currentSlice - 1)
         * @param viewStart position of the view in the current slice, along the time axis of the kymograph
         * @param viewSize size of the view along the time axis
         * @param imageSize size of the slices along the time axis
         * @return position of the view in the neighbor slice
         */
        int get(int currentSlice, int neighborSlice, int viewStart, int viewSize, int imageSize);
    }

    /**
     * Slices of a kymograph overlap: when the display switches to the neighbor slice, the view is translated so that the frames that are displayed remain at the same location on the screen, independently of the zoom.
     * The translation is computed from a frame displayed in the view that is also contained in the neighbor slice: the frame at the start of the view when moving forward, at the end of the view when moving backward. If the view is larger than the overlap between slices (no such frame), the view is moved to the start (forward) or the end (backward) of the neighbor slice.
     */
    protected NeighborSlicePosition getNextPosFunction(InteractiveImage im) {
        if (!(im instanceof KymographX) && !(im instanceof KymographY)) return null;
        Kymograph k = (Kymograph)im;
        boolean alongX = im instanceof KymographX;
        return (currentSlice, neighborSlice, viewStart, viewSize, imageSize) -> {
            boolean next = neighborSlice > currentSlice;
            int anchor = Math.max(0, Math.min(imageSize - 1, next ? viewStart : viewStart + viewSize - 1));
            int frame = alongX ? k.getClosestFrame(anchor, 0, currentSlice) : k.getClosestFrame(0, anchor, currentSlice);
            Offset current = k.getOffsetForFrame(frame, currentSlice);
            Offset neighbor = k.getOffsetForFrame(frame, neighborSlice);
            if (current == null || neighbor == null) return next ? 0 : imageSize - viewSize;
            int translation = alongX ? neighbor.xMin() - current.xMin() : neighbor.yMin() - current.yMin(); // frames have the same relative positions in all slices
            return viewStart + translation;
        };
    }

    protected TimeLapseInteractiveImageFactory.DIRECTION getDirection(InteractiveImage im) {
        if (im instanceof KymographX) {
            return TimeLapseInteractiveImageFactory.DIRECTION.X;
        } else if (im instanceof KymographY) {
            return TimeLapseInteractiveImageFactory.DIRECTION.Y;
        } else if (im instanceof HyperStack) {
            return TimeLapseInteractiveImageFactory.DIRECTION.T;
        } else {
            return null;
        }
    }
    
    @Override
    public boolean isDisplayed(Image image) {
        ImagePlus ip = displayedImages.get(image); // getImage would create an ImagePlus for images that are not displayed
        return ip!=null && ip.isVisible();
    }
    
    public void flush() {
        // maps are emptied before windows are closed: closing a window triggers removeImage on the EDT, which would otherwise modify them concurrently (copies could then contain null values)
        java.util.List<ImagePlus> ips;
        java.util.List<Runnable> rocs;
        synchronized (mapLock) {
            ips = new ArrayList<>(displayedImages.values());
            rocs = new ArrayList<>(runOnClose.values());
            displayedImages.clear();
            displayedImagesInv.clear();
            runOnClose.clear();
        }
        for (ImagePlus ip : ips) if (ip != null && ip.isVisible()) ip.close();
        // release virtual stacks (and stop their background loader threads, which otherwise keep the whole image in memory)
        for (Runnable roc : rocs) if (roc != null) roc.run();
    }
    @Override public void close(Image image) {
        ImagePlus imp;
        Runnable roc;
        synchronized (mapLock) {
            imp = this.displayedImages.remove(image); // getImage would create an ImagePlus (and a virtual stack) for images that are not displayed
            if (imp != null) this.displayedImagesInv.remove(imp);
            roc = runOnClose.remove(image);
        }
        if (imp!=null) {
            if (imp.getWindow()!=null) for (WindowListener win : imp.getWindow().getWindowListeners()) win.windowClosed(null);
            imp.close();
        }
        if (roc != null) roc.run();
    }
    @Override public void close(ImagePlus image) {
        if (image==null) return;
        Image im;
        Runnable roc = null;
        synchronized (mapLock) {
            im = this.displayedImagesInv.remove(image);
            if (im != null) {
                this.displayedImages.remove(im);
                roc = runOnClose.remove(im);
            }
        }
        if (image.getWindow()!=null) for (WindowListener win : image.getWindow().getWindowListeners()) win.windowClosed(null);
        image.close();
        if (roc != null) roc.run();
    }

    /*@Override public boolean isVisible(Image image) {
        return displayedImages.containsKey(image) && displayedImages.get(image).isVisible();
    }*/
    private boolean imageExistsButHasBeenClosed(Image image) {
        return displayedImages.get(image)!=null && displayedImages.get(image).getCanvas()==null;
    }
    
    protected void addMouseWheelListener(final ImagePlus imp, TimeLapseInteractiveImageFactory.DIRECTION direction, NeighborSlicePosition getKymographPositionAtNeighborSlice) {
        if (imp==null) return;
        final ImageWindow iw = imp.getWindow();
        final ImageCanvas ic = imp.getCanvas();
        if (iw==null || ic ==null) return;
        logger.debug("adding mouse wheel listener to : {}", imp.getTitle());
        final boolean[] zoomHasBeenFixed = new boolean[1];
        MouseWheelListener mwl = e ->  { // code modified from IJ source
            synchronized (iw) {
                if (!zoomHasBeenFixed[0] && ic.getMagnification()<0.1) { // case zoom is very low -> set to 100%
                    ic.zoom100Percent();
                    zoomHasBeenFixed[0] = true;
                }
                if (e==null) return;
                int rotation = e.getWheelRotation();
                int amount = e.getScrollAmount();
                boolean ctrl = e.isControlDown();
                boolean alt = e.isAltDown();
                boolean shift = e.isShiftDown();
                boolean space = IJ.spaceBarDown();
                if (ctrl && ic!=null) { // zoom
                    java.awt.Point loc = ic.getCursorLoc();
                    int x = ic.screenX(loc.x);
                    int y = ic.screenY(loc.y);
                    if (rotation<0) ic.zoomIn(x, y);
                    else ic.zoomOut(x, y);
                    return;
                }

                if (amount<1) amount=1;
                if (rotation==0) return;
                int width = imp.getWidth();
                int height = imp.getHeight();
                Rectangle srcRect = ic.getSrcRect();
                int xstart = srcRect.x;
                int ystart = srcRect.y;

                boolean needScrollZ = imp.getNSlices()>1;
                boolean needScrollTime = imp.getNFrames()>1;
                boolean needScrollChannel = imp.getNChannels()>1;
                boolean needScrollY = srcRect.height<height;
                boolean needScrollX = srcRect.width<width;

                boolean scrollX, scrollY;
                if (TimeLapseInteractiveImageFactory.DIRECTION.X.equals(direction)) {
                    scrollX = needScrollX && !space && !shift;
                    scrollY = false;
                } else if (TimeLapseInteractiveImageFactory.DIRECTION.Y.equals(direction)) {
                    scrollX = false;
                    scrollY = needScrollY && !space && !shift;
                } else {
                    scrollX = false;
                    scrollY = false;
                }
                if (needScrollX && alt && !shift) scrollX = true;
                if (needScrollY && alt && shift) scrollY = true;
                boolean scrollTime = needScrollTime && !scrollX && !scrollY && !space && !shift;
                boolean scrollZ = needScrollZ && (!scrollTime && !scrollX && !scrollY && !shift || space);
                boolean scrollChannels = needScrollChannel && (!scrollZ && !scrollTime && !scrollX && !scrollY || (shift && !alt));
                //logger.debug("scroll : type {}, amount: {}, rotation: {}, scrollZ: {}, scrollTime: {}, scrollChannels: {}, need scroll image: {}", e.getScrollType(), amount, rotation, scrollZ, scrollTime, scrollChannels, needScrollImage);

                if (scrollZ) {
                    int slice = imp.getSlice() + rotation;
                    if (slice<1) slice = 1;
                    else if (slice>imp.getNSlices()) slice = imp.getNSlices();
                    imp.setZ(slice);
                    imp.updateStatusbarValue();
                    SyncWindows.setZ(iw, slice);
                } else if (scrollTime) {
                    int slice = imp.getFrame() + rotation;
                    if (slice<1) slice = 1;
                    else if (slice>imp.getNFrames()) slice = imp.getNFrames();
                    imp.setT(slice);
                    imp.updateStatusbarValue();
                    SyncWindows.setT(iw, slice);
                } else if (scrollChannels) {
                    int slice = imp.getChannel() + rotation;
                    if (slice<1) slice = 1;
                    else if (slice>imp.getNChannels()) slice = imp.getNChannels();
                    imp.setC(slice);
                    imp.updateStatusbarValue();
                    SyncWindows.setC(iw, slice);
                } else { // move within image
                    int scrollXamount = rotation*amount* (srcRect.width/12);
                    int scrollYamount = rotation*amount * (srcRect.height/12);
                    if (TimeLapseInteractiveImageFactory.DIRECTION.X.equals(direction) && scrollX) { // move or change slice if end of image
                        IntFunction<Integer> ensureBounds = newStartX -> Math.min(width - srcRect.width, Math.max(0, newStartX));
                        if (scrollXamount>0 && srcRect.x + srcRect.width == width) {
                            int nextSlice = imp.getFrame() + 1;
                            if (nextSlice<=imp.getNFrames()) {
                                srcRect.x = ensureBounds.apply(getKymographPositionAtNeighborSlice.get(imp.getFrame()-1, nextSlice-1, srcRect.x, srcRect.width, width) + scrollXamount); // same frames at the same location, then scroll
                                imp.setT(nextSlice);
                                imp.updateStatusbarValue();
                                SyncWindows.setT(iw, nextSlice);
                            }
                        } else if (scrollXamount<0 && srcRect.x == 0) {
                            int nextSlice = imp.getFrame() - 1;
                            if (nextSlice>0) {
                                srcRect.x = ensureBounds.apply(getKymographPositionAtNeighborSlice.get(imp.getFrame()-1, nextSlice-1, srcRect.x, srcRect.width, width) + scrollXamount); // same frames at the same location, then scroll
                                imp.setT(nextSlice);
                                imp.updateStatusbarValue();
                                SyncWindows.setT(iw, nextSlice);
                            }
                        } else {
                            srcRect.x = ensureBounds.apply(srcRect.x + scrollXamount);
                            //imp.updateAndRepaintWindow();
                        }
                    } else if (TimeLapseInteractiveImageFactory.DIRECTION.Y.equals(direction) && scrollY) { // move or change slice if end of image
                        IntFunction<Integer> ensureBounds = newStartY -> Math.min(height - srcRect.height, Math.max(0, newStartY));
                        if (scrollYamount>0 && srcRect.y + srcRect.height == height) {
                            int slice = imp.getFrame() + 1;
                            if (slice<=imp.getNFrames()) {
                                srcRect.y = ensureBounds.apply(getKymographPositionAtNeighborSlice.get(imp.getFrame()-1, slice-1, srcRect.y, srcRect.height, height) + scrollYamount); // same frames at the same location, then scroll
                                imp.setT(slice);
                                imp.updateStatusbarValue();
                                SyncWindows.setT(iw, slice);
                            }
                        } else if (scrollYamount<0 && srcRect.y == 0) {
                            int slice = imp.getFrame() - 1;
                            if (slice>0) {
                                srcRect.y = ensureBounds.apply(getKymographPositionAtNeighborSlice.get(imp.getFrame()-1, slice-1, srcRect.y, srcRect.height, height) + scrollYamount); // same frames at the same location, then scroll
                                imp.setT(slice);
                                imp.updateStatusbarValue();
                                SyncWindows.setT(iw, slice);
                            }
                        } else {
                            srcRect.y = ensureBounds.apply(srcRect.y + scrollYamount);
                            //imp.updateAndRepaintWindow();
                        }
                    } else {
                        if (scrollX) {
                            srcRect.x += scrollXamount;
                            if (srcRect.x < 0) srcRect.x = 0;
                            if (srcRect.x + srcRect.width > width) srcRect.x = width - srcRect.width;
                        } else if (scrollY) {
                            srcRect.y += scrollYamount;
                            if (srcRect.y < 0) srcRect.y = 0;
                            if (srcRect.y + srcRect.height > height) srcRect.y = height - srcRect.height;
                        }
                    }
                    if (srcRect.x!=xstart || srcRect.y!=ystart) {
                        imp.updateAndRepaintWindow();//ic.repaint();
                    }
                }

            }    
	    };
        // replace mouse wheel listener
        for (MouseWheelListener mwl2: iw.getMouseWheelListeners()) iw.removeMouseWheelListener(mwl2);
        iw.addMouseWheelListener(mwl);
    }
    @Override
    public int getChannel(Image im) {
        ImagePlus image = getImage(im);
        if (image==null) return -1;
        if (image.isDisplayedHyperStack()) return image.getChannel()-1;
        else if (image.getNChannels() == image.getStackSize()) return image.getCurrentSlice()-1;
        return 0;
    }
    @Override
    public void setChannel(int channel, Image im) {
        ImagePlus image = getImage(im);
        if (image!=null) image.setC(channel+1);
    }

    @Override
    public int getFrame(Image im) {
        ImagePlus image = getImage(im);
        if (image==null) return -1;
        if (image.isDisplayedHyperStack()) return image.getFrame()-1;
        else if (image.getNFrames() == image.getStackSize()) return image.getCurrentSlice()-1;
        return 0;
    }

    @Override
    public void setFrame(int frame, Image im) {
        ImagePlus image = getImage(im);
        if (image!=null) image.setT(frame+1);
    }
    @Override
    public int getZ(Image im) {
        ImagePlus image = getImage(im);
        if (image==null) return -1;
        if (image.isDisplayedHyperStack()) return image.getSlice()-1;
        else if (image.getNSlices() == image.getStackSize()) return image.getCurrentSlice()-1;
        return 0;
    }

    @Override
    public void setZ(int z, Image im) {
        ImagePlus image = getImage(im);
        if (image!=null) image.setZ(z+1);
    }

    @Override public ImagePlus getImage(Image image) {
        if (image==null) return null;
        ImagePlus ip = displayedImages.get(image);
        if (ip==null) {
            if (image instanceof LazyImage5D) {
                IJVirtualStack s = new IJVirtualStack(image);
                if (IJVirtualStack.OpenAsImage5D) s.generateImage5D();
                else s.generateImagePlus();
                ip = s.imp;
                synchronized (mapLock) {runOnClose.put(image, s::flush);}
            } else {
                ip = IJImageWrapper.getImagePlus(image);
            }
            synchronized (mapLock) {
                displayedImages.put(image, ip);
                displayedImagesInv.put(ip, image);
            }
        }
        return ip;
    }
    
    @Override public Image getImage(ImagePlus image) {
        if (image==null) return null;
        return displayedImagesInv.get(image);
        /*if (im==null) {
            im= IJImageWrapper.wrap(image);
            displayedImagesInv.put(image, im);
            displayedImages.put(im, image);
        }
        return im;*/
    }
    @Override public void updateImageDisplay(Image image, double... displayRange) {
        if (this.displayedImages.containsKey(image)) {
            if (displayRange.length == 0) {
                displayRange = ImageDisplayer.getDisplayRange(image, null);
            } else if (displayRange.length == 1) {
                double[] minAndMax = ImageDisplayer.getDisplayRange(image, null);
                minAndMax[0] = displayRange[0];
                displayRange = minAndMax;
            }
            ImagePlus ip = displayedImages.get(image);
            synchronized(ip) {
                if (displayRange[0]<displayRange[1]) ip.setDisplayRange(displayRange[0], displayRange[1]);
                ip.updateAndRepaintWindow();
                //ip.draw();
            }
            
        }
    }
    @Override public void updateImageRoiDisplay(Image image) {
        if (this.displayedImages.containsKey(image)) {
            ImagePlus ip = displayedImages.get(image);
            synchronized(ip) {
                ip.draw(); // draw is sufficient, no need to call upadate that does a snapshot...
            }
        }
    }

    /*public BoundingBox getImageDisplay(Image image) {
        ImagePlus im = image!=null ? this.getImage(image) : WindowManager.getCurrentImage();
        if (im==null) {
            logger.warn("no open image");
            return null;
        }
        im.getCanvas().get
    }*/
    
    @Override
    public BoundingBox getDisplayRange(Image image) {
        ImagePlus ip = this.getImage(image);
        if (ip!=null) {
            Rectangle r = ip.getCanvas().getSrcRect();
            int z = ip.getCurrentSlice()-1;
            return new SimpleBoundingBox(r.x, r.x+r.width-1, r.y, r.y+r.height-1, z, z);
        } else return null;
    }
    
    @Override
    public void setDisplayRange(BoundingBox bounds, Image image) {
        ImagePlus ip = this.getImage(image);
        if (ip!=null) {
            Rectangle r = ip.getCanvas().getSrcRect();
            r.x=bounds.xMin();
            r.y=bounds.yMin();
            r.width=bounds.sizeX();
            r.height=bounds.sizeY();
            if (ip.getNSlices()>1 && bounds.zMin()>0) ip.setSlice(bounds.zMin()+1);
            ip.draw();
            for (MouseWheelListener mwl : ip.getWindow().getMouseWheelListeners()) mwl.mouseWheelMoved(null); // case of track masks : will update image content
        } 
    }
    @Override
    public ImagePlus getCurrentDisplayedImage() {
        //logger.trace("get current image: {}", WindowManager.getCurrentImage());
        return WindowManager.getCurrentImage();
    }
    @Override
    public Image getCurrentImage() {
       ImagePlus curr = getCurrentDisplayedImage();
       return this.getImage(curr);
    }

    private Overlay getCurrentImageOverlay() {
        ImagePlus im = getCurrentDisplayedImage();
        if (im == null) return null;
        Overlay o = im.getOverlay();
        if (o==null) {
            o = new Overlay();
            im.setOverlay(o);
        }
        return o;
    }
    private void setFrameAndZ(IJRoi3D roi, int frame, ImagePlus image) {
        roi.setFrame(frame);
        if (image.getNSlices()>1 && roi.is2D()) {
            roi.duplicateROIUntilZ(image.getNSlices());
        }
        if (!image.isDisplayedHyperStack()) {
            if (image.getNSlices()>1) roi.setZToPosition();
            else if (image.getNFrames()>1) roi.setTToPosition();
        }
    }
    private InteractiveImage getCurrentInteractiveImage() {
        ImageWindowManager im = ImageWindowManagerFactory.getImageManager();
        if (im == null) return null;
        return im.getCurrentImageObjectInterface();
    }
    @Override
    public void displayContours(Region region, int frame, double strokeWidth, int smoothRadius, Color color, boolean dashed) {
        Image im = getCurrentImage();
        if (im == null) return;
        int displayedSlice = getFrame(im);
        Overlay o = getCurrentImageOverlay();
        if (o==null) return;
        InteractiveImage ii = getCurrentInteractiveImage();
        if (ii ==null) return;
        Offset additionalOffset = TimeLapseInteractiveImage.isKymograph(ii) ? ((TimeLapseInteractiveImage)ii).getOffsetForFrame(frame, displayedSlice) : null;
        if (strokeWidth<=0) strokeWidth = ImageWindowManagerFactory.getImageManager().ROI_STROKE_WIDTH;
        if (smoothRadius<=0) smoothRadius = ImageWindowManagerFactory.getImageManager().ROI_SMOOTH_RADIUS;
        IJRoi3D roi = region.getRoi().duplicate().smooth(smoothRadius);
        if (additionalOffset != null) roi.translate(additionalOffset);
        setFrameAndZ(roi, displayedSlice, getCurrentDisplayedImage());
        for (Roi r : roi.values()) {
            r.setStrokeWidth(strokeWidth); // also sets scaleStrokeWidth = True
            if (dashed) {
                BasicStroke stroke = new BasicStroke((float)strokeWidth, BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL, 10, new float[]{9}, 0);
                r.setStroke(stroke);
            }
            if (color == null) color = ImageWindowManager.getColor();
            r.setStrokeColor(color);
            o.add(r);
        }
    }

    @Override
    public void displayRegion(Region region, int frame, Color color) {
        Image im = getCurrentImage();
        if (im == null) return;
        int displayedSlice = getFrame(im);
        Overlay o = getCurrentImageOverlay();
        if (o==null) return;
        InteractiveImage ii = getCurrentInteractiveImage();
        if (ii ==null) return;
        IJRoi3D roi = region.getRoi().duplicate();
        Offset additionalOffset = TimeLapseInteractiveImage.isKymograph(ii) ? ((TimeLapseInteractiveImage)ii).getOffsetForFrame(frame, displayedSlice) : null;
        if (additionalOffset != null) roi.translate(additionalOffset);
        setFrameAndZ(roi, displayedSlice, getCurrentDisplayedImage());
        for (Roi r : roi.values()) {
            r.setFillColor(color);
            o.add(r);
        }
    }

    @Override
    public void displayArrow(Point start, Vector direction, int frameStart, int frameEnd, boolean arrowStart, boolean arrowEnd, double strokeWidth, Color color) {
        Image im = getCurrentImage();
        if (im == null) return;
        int displayedSlice = getFrame(im);
        Overlay o = getCurrentImageOverlay();
        if (o==null) return;
        InteractiveImage ii = getCurrentInteractiveImage();
        if (ii ==null) return;
        if (strokeWidth<=0) strokeWidth = ImageWindowManagerFactory.getImageManager().TRACK_ARROW_STROKE_WIDTH;
        Point end = start.duplicate().translate(direction);
        Offset additionalOffsetStart = TimeLapseInteractiveImage.isKymograph(ii) ? ((TimeLapseInteractiveImage)ii).getOffsetForFrame(frameStart, displayedSlice) : null;
        if (additionalOffsetStart != null) start = start.duplicate().translate(additionalOffsetStart);
        Offset additionalOffsetEnd = TimeLapseInteractiveImage.isKymograph(ii) ? ((TimeLapseInteractiveImage)ii).getOffsetForFrame(frameEnd, displayedSlice) : null;
        if (additionalOffsetEnd != null) end = end.translate(additionalOffsetEnd);
        if (arrowStart && !arrowEnd) {
            Point temp = start;
            start = end;
            end = temp;
        }
        Arrow arrow = new Arrow(start.getDoublePosition(0), start.getDoublePosition(1), end.getDoublePosition(0), end.getDoublePosition(1));
        arrow.enableSubPixelResolution();
        arrow.setStrokeWidth(strokeWidth);
        arrow.setHeadSize(Math.max(strokeWidth * 1.1, 1.1));
        arrow.setStrokeColor(color);
        if (arrowStart && arrowEnd) arrow.setDoubleHeaded(true);
        IJRoi3D roi = new IJRoi3D(1);
        if (start.numDimensions()>2) {
            for (int i = (int)start.get(2); i<=(int)Math.ceil(end.get(2)); ++i) {
                roi.put(i, (Roi)arrow.clone());
            }
            roi.setIs2D(false);
        } else {
            roi.put(0, arrow);
            roi.setIs2D(true);
        }
        setFrameAndZ(roi, displayedSlice, getCurrentDisplayedImage());
        for (Roi r : roi.values()) o.add(r);
    }
    @Override
    public void updateDisplay() {
        ImagePlus ip = getCurrentDisplayedImage();
        if (ip!=null) {
            ip.draw();
            //logger.debug("updating display for image: {}", ip.getTitle());
        }
    }

    @Override
    public void hideLabileObjects() {
        Image im = getCurrentImage();
        if (im!=null) {
            ImageWindowManager iwm = ImageWindowManagerFactory.getImageManager();
            iwm.hideLabileObjects(im, true);
        }

    }
}
