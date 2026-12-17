package bacmman.image;

import bacmman.data_structure.dao.DiskBackedImageManager;
import bacmman.data_structure.dao.DiskBackedImageMemoryGuard;

import java.io.IOException;
import java.util.stream.DoubleStream;

public class SimpleDiskBackedImage<I extends Image<I>> extends DiskBackedImage<I> {
    volatile I image;

    public SimpleDiskBackedImage(I image, DiskBackedImageManager manager, boolean writable) {
        super(image.getName(), image, Image.copyType(image), manager, writable);
        this.image = image;
    }

    /**
     * @return the type of the loaded image (current encoding parameters) or, if not loaded, the type of the raw values stored on disk
     */
    @Override
    public I getImageType() {
        I im = image;
        return im != null ? Image.copyType(im) : imageType;
    }

    public long usedHeapMemory() {
        if (image!=null) return heapMemory();
        else return 0L;
    }

    @Override
    public void freeMemory(boolean storeIfModified) throws IOException{
        if (image != null) {
            synchronized (this) {
                if (image !=null) {
                    if (modified && storeIfModified) {
                        manager.storeDiskBackedImage(this);
                        updateImageType(image); // the raw values on disk are decoded with the current encoding parameters
                        modified = false;
                    }
                    image = null;
                }
            }
        }
    }

    @Override
    public boolean isOpen() {
        return image != null;
    }

    @Override
    public I setCalibration(double scaleXY, double scaleZ) {
        super.setCalibration(scaleXY, scaleZ);
        if (image != null) image.setCalibration(scaleXY, scaleZ);
        return (I)this;
    }
    @Override
    public I resetOffset() {
        super.resetOffset();
        if (image != null) image.resetOffset();
        return (I)this;
    }

    @Override
    public I reverseOffset() {
        super.reverseOffset();
        if (image != null) image.reverseOffset();
        return (I)this;
    }

    @Override
    public I translate(Offset offset) {
        super.translate(offset);
        if (image != null) image.translate(offset);
        return (I)this;
    }

    @Override
    public I translate(int dx, int dy, int dz) {
        super.translate(dx, dy, dz);
        if (image != null) image.translate(dx, dy, dz);
        return (I)this;
    }

    @Override
    public I getImage() {
        if (image == null) DiskBackedImageMemoryGuard.beforeLoading(manager, heapMemory()); // before acquiring the lock of this image (avoids deadlocks with eviction)
        return getImageSync();
    }

    private synchronized I getImageSync() {
        if (image == null ) {
            DiskBackedImageMemoryGuard.enter(); // lock of this image is held: no guard for nested loadings
            try {
                image = manager.openImageContent(this);
            } catch (IOException e) {
                throw new RuntimeException(e);
            } finally {
                DiskBackedImageMemoryGuard.exit();
            }
        } else { // case calibration / offset have been modified on this object
            if (!image.getOffset().sameOffset(this)) image.resetOffset().translate(this);
            image.setCalibration(scaleXY, scaleZ);
        }
        return image;
    }

    public synchronized boolean setImage(I image) {
        if (writable) {
            if (!modified) modified = true;
        } else throw new RuntimeException("Image not writable");
        if (!this.sameDimensions(image)) return false;
        if (!Image.sameEncoding(this, image)) return false; // the stored type decodes the raw values written to disk: the class and the encoding parameters (scale/offset) must be identical
        this.image = image;
        return true;
    }

    @Override
    public I getZPlane(int z) {
        return getImage().getZPlane(z);
    }

    @Override
    public double getPixel(int x, int y, int z) {
        return getImage().getPixel(x, y, z);
    }

    @Override
    public double getPixelWithOffset(int x, int y, int z) {
        return getImage().getPixelWithOffset(x, y, z);
    }

    @Override
    public double getPixelLinInterX(int x, int y, int z, float dx) {
        return getImage().getPixelLinInterX(x, y, z, dx);
    }

    @Override
    public double getPixel(int xy, int z) {
        return getImage().getPixel(xy, z);
    }

    @Override
    public void setPixel(int x, int y, int z, double value) {
        if (writable) {
            if (!modified) {
                modified = true;
            }
        } else throw new RuntimeException("Image not writable");
        getImage().setPixel(x, y, z, value);
    }

    @Override
    public void setPixelWithOffset(int x, int y, int z, double value) {
        if (writable) {
            if (!modified) {
                modified = true;
            }
        } else throw new RuntimeException("Image not writable");
        getImage().setPixelWithOffset(x, y, z, value);
    }

    @Override
    public void addPixel(int x, int y, int z, double value) {
        if (writable) {
            if (!modified) {
                modified = true;
            }
        } else throw new RuntimeException("Image not writable");
        getImage().addPixel(x, y, z, value);
    }

    @Override
    public void addPixelWithOffset(int x, int y, int z, double value) {
        if (writable) {
            if (!modified) {
                modified = true;
            }
        } else throw new RuntimeException("Image not writable");
        getImage().addPixelWithOffset(x, y, z, value);
    }

    @Override
    public void setPixel(int xy, int z, double value) {
        if (writable) {
            if (!modified) {
                modified = true;
            }
        } else throw new RuntimeException("Image not writable");
        getImage().setPixel(xy, z, value);
    }

    @Override
    public Object[] getPixelArray() {
        if (writable) modified = true; // if array is modified may generate inconsistencies
        return getImage().getPixelArray();
    }

    @Override
    public int byteCount() {
        return imageType.byteCount();
    }

    @Override
    public boolean floatingPoint() {
        return imageType.floatingPoint();
    }

    @Override
    public I duplicate(String name) {
        return getImage().duplicate(name);
    }

    @Override
    public I newImage(String name, ImageProperties properties) {
        return getImageType().newImage(name, properties);
    }

    @Override
    public DoubleStream streamPlane(int z) {
        return getImage().streamPlane(z);
    }

    @Override
    public DoubleStream streamPlane(int z, ImageMask mask, boolean maskHasAbsoluteOffset) {
        return getImage().streamPlane(z, mask, maskHasAbsoluteOffset);
    }

    @Override
    public void invert() {
        if (writable) {
            if (!modified) {
                modified = true;
            }
        } else throw new RuntimeException("Image not writable");
        getImage().invert();
    }

    @Override
    public boolean insideMask(int x, int y, int z) {
        return getImage().insideMask(x, y, z);
    }

    @Override
    public boolean insideMask(int xy, int z) {
        return getImage().insideMask(xy, z);
    }

    @Override
    public boolean insideMaskWithOffset(int x, int y, int z) {
        return getImage().insideMaskWithOffset(x, y, z);
    }

    @Override
    public int count() {
        return getImage().count();
    }

    @Override
    public ImageMask duplicateMask() {
        return getImage().duplicateMask();
    }
}
