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
package bacmman.image;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import bacmman.utils.StreamConcatenation;
import bacmman.utils.Utils;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.DoubleStream;
import java.util.stream.IntStream;


public abstract class Image<I extends Image<I>> extends SimpleImageProperties<I> implements ImageMask<I>, PrimitiveType {
    public final static Logger logger = LoggerFactory.getLogger(Image.class);

    public static void pasteImage(Image source, ImageMask sourceMask, Image dest, Offset offset) {
        if (source.byteCount()!= dest.byteCount() || source.floatingPoint() != dest.floatingPoint()) {
            throw new IllegalArgumentException("Paste Image: source and destination should be of the same type (source: " + source.getClass().getSimpleName() + " destination: " + dest.getClass().getSimpleName() + ")");
        }
        if (offset == null) {
            offset = new MutableBoundingBox(0, 0, 0);
        }
        if (source.sizeX() + offset.xMin() > dest.sizeX() || source.sizeY() + offset.yMin() > dest.sizeY() || source.sizeZ() + offset.zMin() > dest.sizeZ()) {
            throw new IllegalArgumentException("Paste Image: source (" + source.getBoundingBox().resetOffset() + ") does not fit in destination (" + dest.getBoundingBox().resetOffset() + ") offset: " + (offset instanceof BoundingBox ? new SimpleBoundingBox((BoundingBox)offset) : new SimpleOffset(offset)));
        }
        int oX = offset.xMin();
        int oY = offset.yMin();
        int oZ = offset.zMin();
        ImageMask.loop(sourceMask, (x, y, z) -> {
            dest.setPixel(x + oX, y + oY, z + oZ, source.getPixel(x, y, z));
        });
    }
    /**
     * Copies {@param source} into {@param dest} at {@param offset}. Raw primitive arrays are copied only when both images
     * have the same encoding (see {@link #sameEncoding(Image, Image)}), otherwise values are decoded and re-encoded
     * (dest saturates values outside its range).
     */
    public static void pasteImage(Image source, Image dest, Offset offset) {
        if (source.byteCount()!= dest.byteCount() || source.floatingPoint() != dest.floatingPoint()) {
            throw new IllegalArgumentException("Paste Image: source and destination should be of the same type (source: " + source.getClass().getSimpleName() + " destination: " + dest.getClass().getSimpleName() + ")");
        }
        if (offset == null) {
            offset = new MutableBoundingBox(0, 0, 0);
        }
        if (source.sizeX() + offset.xMin() > dest.sizeX() || source.sizeY() + offset.yMin() > dest.sizeY() || source.sizeZ() + offset.zMin() > dest.sizeZ()) {
            throw new IllegalArgumentException("Paste Image: source (" + source.getBoundingBox().resetOffset() + ") does not fit in destination (" + dest.getBoundingBox().resetOffset() + ") offset: " + offset);
        }
        if (!sameEncoding(source, dest)) { // raw values cannot be copied: decode and re-encode each value
            final int oX = offset.xMin(), oY = offset.yMin(), oZ = offset.zMin();
            for (int z = 0; z < source.sizeZ(); ++z) {
                for (int y = 0; y < source.sizeY(); ++y) {
                    for (int x = 0; x < source.sizeX(); ++x) dest.setPixel(x + oX, y + oY, z + oZ, source.getPixel(x, y, z));
                }
            }
            return;
        }
        Object[] sourceP = source.getPixelArray();
        Object[] destP = dest.getPixelArray();
        final int offDestFinal = dest.sizeX() * offset.yMin() + offset.xMin();
        int offDest = offDestFinal;
        int offSource = 0;
        for (int z = 0; z < source.sizeZ(); ++z) {
            for (int y = 0; y < source.sizeY(); ++y) {
                //logger.debug("paste imate: z source: {}, z dest: {}, y source: {} y dest: {} off source: {} off dest: {} size source: {} size dest: {}", z, z+offset.getzMin(), y, y+offset.getyMin(), offSource, off, ((byte[])sourceP[z]).length, ((byte[])destP[z+offset.getzMin()]).length);
                System.arraycopy(sourceP[z], offSource, destP[z + offset.zMin()], offDest, source.sizeX());
                offDest += dest.sizeX();
                offSource += source.sizeX();
            }
            offDest = offDestFinal;
            offSource = 0;
        }
    }

    public static void pasteImageView(Image source, Image dest, Offset destinationOffset, BoundingBox sourceView) {
        if (source.byteCount()!= dest.byteCount() || source.floatingPoint() != dest.floatingPoint() ) {
            throw new IllegalArgumentException("Paste Image: source and destination should be of the same type (source: " + source.getClass().getSimpleName() + " destination: " + dest.getClass().getSimpleName() + ")");
        }
        if (destinationOffset == null) {
            destinationOffset = new MutableBoundingBox(0, 0, 0);
        }
        if (sourceView == null) {
            sourceView = source.getBoundingBox().resetOffset();
        }
        if (sourceView.sizeX() + destinationOffset.xMin() > dest.sizeX() || sourceView.sizeY() + destinationOffset.yMin() > dest.sizeY() || sourceView.sizeZ() + destinationOffset.zMin() > dest.sizeZ()) {
            throw new IllegalArgumentException("Paste Image: source does not fit in destination");
        }
        if (sourceView.sizeX() == 0 || sourceView.sizeY() == 0 || sourceView.sizeZ() == 0) {
            throw new IllegalArgumentException("Source view volume null: sizeX:" + sourceView.sizeX() + " sizeY:" + sourceView.sizeY() + " sizeZ:" + sourceView.sizeZ());
        }
        if (source instanceof TiledDiskBackedImage) { // avoid getting pixel array, instead iterate over tiles
            ((TiledDiskBackedImage)source).pasteView(dest, destinationOffset, sourceView);
        } else if (!sameEncoding(source, dest)) { // raw values cannot be copied: decode and re-encode each value
            final int dX = destinationOffset.xMin() - sourceView.xMin(), dY = destinationOffset.yMin() - sourceView.yMin(), dZ = destinationOffset.zMin() - sourceView.zMin();
            for (int z = sourceView.zMin(); z <= sourceView.zMax(); ++z) {
                for (int y = sourceView.yMin(); y <= sourceView.yMax(); ++y) {
                    for (int x = sourceView.xMin(); x <= sourceView.xMax(); ++x) dest.setPixel(x + dX, y + dY, z + dZ, source.getPixel(x, y, z));
                }
            }
        } else {
            Object[] sourceP = source.getPixelArray();
            Object[] destP = dest.getPixelArray();
            final int offDestFinal = dest.sizeX() * destinationOffset.yMin() + destinationOffset.xMin();
            final SimpleOffset offset = new SimpleOffset(destinationOffset); // work on a copy, do not mutate the caller's offset
            offset.translate(new SimpleOffset(sourceView).reverseOffset()); //loop is made over source coords
            int offDest = offDestFinal;
            final int offSourceFinal = sourceView.xMin() + sourceView.yMin() * source.sizeX();
            int offSource = offSourceFinal;
            for (int z = sourceView.zMin(); z <= sourceView.zMax(); ++z) {
                for (int y = sourceView.yMin(); y <= sourceView.yMax(); ++y) {
                    //logger.debug("paste image: z source: {}, z dest: {}, y source: {} y dest: {} x source: {} x dest: {}", z, z+offset.zMin(), y, y+offset.yMin(), offSource-y*source.sizeX(), offDest-(y+offset.yMin())*dest.sizeX());
                    System.arraycopy(sourceP[z], offSource, destP[z + offset.zMin()], offDest, sourceView.sizeX());
                    offDest += dest.sizeX();
                    offSource += source.sizeX();
                }
                offDest = offDestFinal;
                offSource = offSourceFinal;
            }
        }
    }

    protected LUT lut=LUT.Grays;
    
    protected Image(String name, int sizeX, int sizeY, int sizeZ, int offsetX, int offsetY, int offsetZ, double scaleXY, double scaleZ) {
        super(name, new SimpleBoundingBox(offsetX, offsetX+sizeX-1, offsetY, offsetY+sizeY-1, offsetZ, offsetZ+sizeZ-1), scaleXY, scaleZ);
    }
    
    protected Image(String name, int sizeX, int sizeY, int sizeZ) {
        this(name, sizeX, sizeY, sizeZ, 0, 0, 0, 1, 1);
    }
    
    protected Image(String name, ImageProperties properties) {
        super(properties);
        this.name = name;
    }
    
    public I setName(String name) {
        this.name=name;
        return (I)this;
    }
    
    public SimpleImageProperties getProperties() {return new SimpleImageProperties(this);}

    public static <T extends Image<T>> T createEmptyImage(String name, Image<T> imageType, ImageProperties properties) {
        return imageType.newImage(name, properties);
    }
    public static <T extends Image<T>> T copyType(Image<T> imageType) {
        return imageType.newImage("", new SimpleImageProperties("", new SimpleBoundingBox(0, -1, 0, -1, 0, -1), imageType.getScaleXY(), imageType.getScaleZ()));
    }

    public I getImageType() {
        return copyType(this);
    }

    /**
     * @return true if both images store their values with the same encoding in primitive arrays of the same type, so that
     * raw arrays can be copied from one to the other: same image class (wrappers such as disk-backed images are resolved
     * through {@link #getImageType()}) and same encoding parameters (scale / offset of ImageFloat16Scale, ImageFloat8Scale,
     * ImageFloatU8Scale). Byte count and floating point are not enough: e.g. ImageFloat16 and ImageFloat16Scale, or two
     * ImageFloat16Scale with different scales, have the same primitive array type but different encodings.
     */
    /**
     * @return true for floating point types whose primitive array holds encoded values rather than values (ImageFloat16, ImageFloat16Scale, ImageFloat8Scale, ImageFloatU8Scale)
     */
    static boolean isEncodedFloatingType(Image type) {
        return type.floatingPoint() && !(type instanceof ImageFloat) && !(type instanceof ImageDouble);
    }
    public static boolean sameEncoding(Image a, Image b) {
        if (a == null || b == null) return false;
        Image ta = a.getImageType(), tb = b.getImageType();
        return ta.getClass() == tb.getClass() && ta.encodingParametersEqual(tb);
    }

    /**
     * @param other image of the same class as this image
     * @return true if the parameters of the encoding of the values in the primitive array are equal (overridden by the types that have such parameters)
     */
    protected boolean encodingParametersEqual(Image other) {
        return true;
    }
    
    public abstract I getZPlane(int z);

    public I getZPlaneWithOffset(int z) {
        return getZPlane(z - zMin);
    }

    /**
     * 
     * @param zLimit array containing minimal Z plane idx (included) and maximal Z-plane idx (included).
     *               zLimit in relative position
     * @return List of Z planes
     */
    public List<I> splitZPlanes(int... zLimit) {
        int zMin = 0;
        int zMax = this.sizeZ()-1;
        if (zLimit.length>0) zMin = Math.max(zMin, zLimit[0]);
        if (zLimit.length>1) zMax = Math.min(zMax, zLimit[1]);
        ArrayList<I> res = new ArrayList<>(sizeZ());
        for (int z = zMin; z<=zMax; ++z) res.add(getZPlane(z));
        return res;
    }
    public static <T extends Image<T>> T mergeZPlanesResize(List<T> planes, boolean expand) {
        if (planes==null || planes.isEmpty()) return null;
        Iterator<T> it = planes.iterator();
        MutableBoundingBox bds  = it.next().getBoundingBox().resetOffset();
        if (expand) while (it.hasNext()) bds.union(it.next().getBoundingBox().resetOffset());
        else while(it.hasNext()) bds.contract(it.next().getBoundingBox().resetOffset());
        bds.resetOffset();
        logger.debug("after contract: {}", bds);
        planes = Utils.transform(planes, p -> p.getBoundingBox().resetOffset().equals(bds) ? p : p.crop(bds.duplicate().center(p.getBoundingBox().resetOffset())));
        return mergeZPlanes(planes);
    }
    /**
     *
     * @param planes
     * @return images with planes merged in Z axis. data is not duplicated when possible so changes on resulting image will change planes
     * @param <T>
     */
    public static <T extends Image<T>> T mergeZPlanes(T... planes) {
        return mergeZPlanes(Arrays.asList(planes));
    }

    /**
     *
     * @param planes
     * @return images with planes merged in Z axis. data is not duplicated when possible so changes on resulting image will change planes
     * @param <T>
     */
    public static <T extends Image<T>> T mergeZPlanes(List<T> planes) {
        if (planes==null || planes.isEmpty()) return null;
        int maxZ  = planes.stream().mapToInt(SimpleImageProperties::sizeZ).max().getAsInt();
        if (maxZ>1) planes = planes.stream().map(Image::splitZPlanes).flatMap(List::stream).collect(Collectors.toList());
        String title = "merged planes";
        T plane0 = planes.get(0);
        if (planes.stream().anyMatch(p -> !sameEncoding(p, plane0))) { // raw arrays of planes with different encodings cannot be merged: merge the values
            List<ImageFloat> values = planes.stream().map(p -> TypeConverter.toFloat(p, null, false)).collect(Collectors.toList());
            Image merged = mergeZPlanes(values);
            Class planeClass = plane0.getImageType().getClass();
            boolean sameClass = planes.stream().allMatch(p -> p.getImageType().getClass() == planeClass);
            return (T)(sameClass ? TypeConverter.convertToClassOf(merged, plane0): merged); // calibration and offset of the planes are carried by merged
        }
        T res;
        Object firstPlaneArray = plane0.getPixelArray();
        if (firstPlaneArray instanceof byte[][]) {
            byte[][] pixels = new byte[planes.size()][];
            for (int i = 0; i<pixels.length; ++i) pixels[i]=((byte[][])planes.get(i).getPixelArray())[0];
            res = newImage(pixels, plane0.sizeX(), plane0);
        } else if (firstPlaneArray instanceof short[][]) {
            short[][] pixels = new short[planes.size()][];
            for (int i = 0; i<pixels.length; ++i) pixels[i]=((short[][])planes.get(i).getPixelArray())[0];
            res = newImage(pixels, plane0.sizeX(), plane0);
        } else if (firstPlaneArray instanceof int[][]) {
            int[][] pixels = new int[planes.size()][];
            for (int i = 0; i<pixels.length; ++i) pixels[i]=((int[][])planes.get(i).getPixelArray())[0];
            res = newImage(pixels, plane0.sizeX(), plane0);
        } else if (firstPlaneArray instanceof float[][]) {
            float[][] pixels = new float[planes.size()][];
            for (int i = 0; i<pixels.length; ++i) pixels[i]=((float[][])planes.get(i).getPixelArray())[0];
            res = newImage(pixels, plane0.sizeX(), plane0);
        } else if (firstPlaneArray instanceof double[][]) {
            double[][] pixels = new double[planes.size()][];
            for (int i = 0; i<pixels.length; ++i) pixels[i]=((double[][])planes.get(i).getPixelArray())[0];
            res = newImage(pixels, plane0.sizeX(), plane0);
        } else {
            logger.error("merge plane Z: unrecognized image type");
            return null;
        }
        return res.setCalibration(plane0).translate(plane0).setName(title);
    }

    /**
     * Wraps {@param primitiveArray} (no copy) as an image of the type of {@param type} (null: type given by the array).
     * The array of a lower-precision floating point type (ImageFloat16, ImageFloat16Scale, ImageFloat8Scale, ImageFloatU8Scale)
     * holds encoded values; if a float or double array is given with such a type (e.g. the result of an ImgLib2 operation,
     * which works on a float copy), it holds values: they are converted to the class of {@param type} with encoding
     * parameters computed from the values.
     */
    public static <T extends Image<T>> T newImage(Object[] primitiveArray, int sizeX, T type) {
        if (type != null && !(type instanceof PrimitiveType)) type = type.getImageType(); // resolve wrappers (disk-backed, lazy images)
        if (type != null && isEncodedFloatingType(type) && (primitiveArray instanceof float[][] || primitiveArray instanceof double[][])) {
            return (T)TypeConverter.convertToClassOf(newImage(primitiveArray, sizeX, null), type);
        }
        Image res;
        if (type == null || !type.floatingPoint() || type instanceof ImageFloat || type instanceof ImageDouble ) {
            if (primitiveArray instanceof byte[][]) {
                res = new ImageByte("", sizeX, (byte[][]) primitiveArray);
            } else if (primitiveArray instanceof short[][]) {
                res = new ImageShort("", sizeX, (short[][]) primitiveArray);
            } else if (primitiveArray instanceof int[][]) {
                res = new ImageInt("", sizeX, (int[][]) primitiveArray);
            } else if (primitiveArray instanceof float[][]) {
                res = new ImageFloat("", sizeX, (float[][]) primitiveArray);
            } else if (primitiveArray instanceof double[][]) {
                res = new ImageDouble("", sizeX, (double[][]) primitiveArray);
            } else throw new IllegalArgumentException("unsupported primitive array type");
        } else { // also handles lower precision floating types which primitive array differs from type
            if (type instanceof ImageFloat16) {
                res = new ImageFloat16("", sizeX, (short[][]) primitiveArray);
            } else if (type instanceof ImageFloat16Scale) {
                res = new ImageFloat16Scale("", sizeX, (short[][]) primitiveArray, ((ImageFloat16Scale) type).getScale(), ((ImageFloat16Scale) type).getValueOffset());
            } else if (type instanceof ImageFloat8Scale) {
                res = new ImageFloat8Scale("", sizeX, (byte[][]) primitiveArray, ((ImageFloat8Scale) type).getScale());
            } else if (type instanceof ImageFloatU8Scale) {
                res = new ImageFloatU8Scale("", sizeX, (byte[][]) primitiveArray, ((ImageFloatU8Scale) type).getScale());
            } else throw new IllegalArgumentException("unsupported type: "+type.getClass());
        }
        return (T)res;
    }

    /**
     * Single plane version of {@link #newImage(Object[], int, Image)}
     */
    public static <T extends Image<T>> T newImage(Object primitiveArray, int sizeX, T type) {
        if (type != null && !(type instanceof PrimitiveType)) type = type.getImageType(); // resolve wrappers (disk-backed, lazy images)
        if (type != null && isEncodedFloatingType(type) && (primitiveArray instanceof float[] || primitiveArray instanceof double[])) {
            return (T)TypeConverter.convertToClassOf(newImage(primitiveArray, sizeX, null), type);
        }
        Image res;
        if (type == null || !type.floatingPoint() || type instanceof ImageFloat || type instanceof ImageDouble ) { // primitive type corresponds to image type
            if (primitiveArray instanceof byte[]) {
                res = new ImageByte("", sizeX, (byte[]) primitiveArray);
            } else if (primitiveArray instanceof short[]) {
                res = new ImageShort("", sizeX, (short[]) primitiveArray);
            } else if (primitiveArray instanceof int[]) {
                res = new ImageInt("", sizeX, (int[]) primitiveArray);
            } else if (primitiveArray instanceof float[]) {
                res = new ImageFloat("", sizeX, (float[]) primitiveArray);
            } else if (primitiveArray instanceof double[]) {
                res = new ImageDouble("", sizeX, (double[]) primitiveArray);
            } else throw new IllegalArgumentException("unsupported primitive array type");
        } else { // also handles lower precision floating types which primitive array differs from type
            if (type instanceof ImageFloat16) {
                res = new ImageFloat16("", sizeX, (short[]) primitiveArray);
            } else if (type instanceof ImageFloat16Scale) {
                res = new ImageFloat16Scale("", sizeX, (short[]) primitiveArray, ((ImageFloat16Scale) type).getScale(), ((ImageFloat16Scale) type).getValueOffset());
            } else if (type instanceof ImageFloat8Scale) {
                res = new ImageFloat8Scale("", sizeX, (byte[]) primitiveArray, ((ImageFloat8Scale) type).getScale());
            } else if (type instanceof ImageFloatU8Scale) {
                res = new ImageFloatU8Scale("", sizeX, (byte[]) primitiveArray, ((ImageFloatU8Scale) type).getScale());
            } else throw new IllegalArgumentException("unsupported type: "+type.getClass());
        }
        return (T)res;
    }

    /**
     * 
     * @param <T> images type
     * @param images images to merge
     * @return array of image, dimension of array = z dimension of original image, each image has the corresponding z plane of each image of {@param images}
     */
    public static <T extends Image<T>> List<T> mergeImagesInZ(List<T> images) {
        if (images==null || images.isEmpty()) return Collections.EMPTY_LIST;
        if (!allHaveSameDimensions(images)) throw new IllegalArgumentException("All images should have same size");
        int sizeZ = images.get(0).sizeZ();
        if (sizeZ==1) return new ArrayList<T>(){{add(mergeZPlanes(images));}};
        else {
            List<T> res = new ArrayList<>(sizeZ);
            for (int z = 0; z<sizeZ; ++z) {
                final int zz = z;
                List<T> planes = Utils.transform(images, i->(T)i.getZPlane(zz));
                res.add(mergeZPlanes(planes));
            }
            
            return res;
        }
    }
    public static <T extends Image<T>> boolean allHaveSameDimensions(Collection<T> images) {
        if (images==null || images.isEmpty()) return true;
        Iterator<T> it = images.iterator();
        T ref=it.next();
        while(it.hasNext()) {
            if (!it.next().sameDimensions(ref)) return false;
        }
        return true;
    }
    public static <T extends Image<?>> boolean allHaveSameDimensionsArray(Collection<T[]> images) {
        if (images==null || images.isEmpty()) return true;
        Iterator<T[]> it = images.iterator();
        T[] ref = it.next();
        for (Image im : ref) if (!im.sameDimensions(ref[0])) return false;
        while(it.hasNext()) {
            for (Image im : it.next()) if (!im.sameDimensions(ref[0])) return false;
        }
        return true;
    }


    @Override
    public boolean sameDimensions(BoundingBox other) {
        return sizeX==other.sizeX() && sizeY==other.sizeY() && sizeZ==other.sizeZ();
    }

    public boolean sameDimensions2D(BoundingBox other) {
        return sizeX==other.sizeX() && sizeY==other.sizeY();
    }
    
    //public abstract float getPixel(float x, float y, float z); // interpolation
    public abstract double getPixel(int x, int y, int z);
    public abstract double getPixelWithOffset(int x, int y, int z);
    public abstract double getPixelLinInterX(int x, int y, int z, float dx);
    public double getPixelLinInterXY(int x, int y, int z, float dx, float dy) {
        if (dy==0) return getPixelLinInterX(x, y, z, dx);
        return getPixelLinInterX(x, y, z, dx) * (1 - dy) + dy * getPixelLinInterX(x, y+1, z, dx);
    }
    public double getPixelLinInter(int x, int y, int z, float dx, float dy, float dz) {
        if (this.sizeZ()<=1 || dz==0) return getPixelLinInterXY(x, y, z, dx, dy);
        return getPixelLinInterXY(x, y, z, dx, dy) * (1 - dz) + dz * getPixelLinInterXY(x, y, z+1, dx, dy);
    }
    public double getPixel(double x, double y, double z) {
        //return getPixel((int)x, (int)y, (int)z);
        int xi = (int)Math.floor(x);
        int yi = (int)Math.floor(y);
        int zi = (int)Math.floor(z);
        float dx, dy, dz;
        // clamp to the image borders so that slightly out-of-bounds coordinates (e.g. -1e-9 from rounding) do not throw
        if (xi < 0) { xi = 0; dx = 0; }
        else if (xi >= sizeX-1) { xi = sizeX-1; dx = 0; }
        else dx = (float)(x-xi);
        if (yi < 0) { yi = 0; dy = 0; }
        else if (yi >= sizeY-1) { yi = sizeY-1; dy = 0; }
        else dy = (float)(y-yi);
        if (zi < 0) { zi = 0; dz = 0; }
        else if (zi >= sizeZ-1) { zi = sizeZ-1; dz = 0; }
        else dz = (float)(z-zi);
        return getPixelLinInter(xi, yi, zi, dx, dy, dz);
    }
    public double getPixelWithOffset(double x, double y, double z) {
        //return getPixel((int)x, (int)y, (int)z);
        int fx = (int)Math.floor(x);
        int fy = (int)Math.floor(y);
        int fz = (int)Math.floor(z);
        int xi = fx-xMin;
        int yi = fy-yMin;
        int zi = fz-zMin;
        float dx, dy, dz;
        // clamp to the image borders so that slightly out-of-bounds coordinates (e.g. -1e-9 from rounding) do not throw
        if (xi < 0) { xi = 0; dx = 0; }
        else if (xi >= sizeX-1) { xi = sizeX-1; dx = 0; }
        else dx = (float)(x-fx);
        if (yi < 0) { yi = 0; dy = 0; }
        else if (yi >= sizeY-1) { yi = sizeY-1; dy = 0; }
        else dy = (float)(y-fy);
        if (zi < 0) { zi = 0; dz = 0; }
        else if (zi >= sizeZ-1) { zi = sizeZ-1; dz = 0; }
        else dz = (float)(z-fz);
        return getPixelLinInter(xi, yi, zi, dx, dy, dz);
    }

    public abstract double getPixel(int xy, int z);
    public abstract void setPixel(int x, int y, int z, double value);
    public abstract void setPixelWithOffset(int x, int y, int z, double value);
    public abstract void addPixel(int x, int y, int z, double value);
    public abstract void addPixelWithOffset(int x, int y, int z, double value);
    public abstract void setPixel(int xy, int z, double value);
    public abstract Object[] getPixelArray();
    public abstract I duplicate(String name);
    public I duplicate() {return duplicate(name);}
    public abstract I newImage(String name, ImageProperties properties);
    public DoubleStream stream() {
        if (sizeZ==1) return streamPlane(0);
        return StreamConcatenation.concat(IntStream.range(0, sizeZ).mapToObj(this::streamPlane).toArray(DoubleStream[]::new));
    }
    public abstract DoubleStream streamPlane(int z);
    public DoubleStream stream(ImageMask mask, boolean maskHasAbsoluteOffset) {
        if (mask==null) return stream();
        int minZ = maskHasAbsoluteOffset? Math.max(zMin, mask.zMin()) : mask.zMin();
        int maxZ = maskHasAbsoluteOffset ? Math.min(zMin+sizeZ, mask.zMin()+mask.sizeZ()) : Math.min(sizeZ, mask.sizeZ()+mask.zMin());
        if (mask instanceof ImageMask2D) {
            minZ = maskHasAbsoluteOffset ? zMin : 0;
            maxZ = maskHasAbsoluteOffset ? zMin+sizeZ : sizeZ; // exclusive bound
        }
        if (minZ>=maxZ) return DoubleStream.empty();
        if (minZ==maxZ-1) return streamPlane(minZ-(maskHasAbsoluteOffset?zMin:0), mask, maskHasAbsoluteOffset);
        Function<Integer, ImageMask> getMask;
        if (maskHasAbsoluteOffset || mask instanceof ImageMask2D || (minZ==0 && maxZ == sizeZ && sizeZ == mask.sizeZ())) getMask = z -> mask;
        else {
            int minZF = minZ;
            getMask = z -> new ImageMask2D(mask, z - minZF);
        }
        return StreamConcatenation.concat(IntStream.range(minZ-(maskHasAbsoluteOffset?zMin:0), maxZ-(maskHasAbsoluteOffset?zMin:0)).mapToObj(z->streamPlane(z, getMask.apply(z), maskHasAbsoluteOffset)).filter(s->s!=DoubleStream.empty()).toArray(DoubleStream[]::new));
    }
    public abstract DoubleStream streamPlane(int z, ImageMask mask, boolean maskHasAbsoluteOffset);
    
    public static DoubleStream stream(Collection<Image> images) {
        // get one single plane collection and concatenate
        boolean all2D =  (Utils.objectsAllHaveSameProperty(images, im->im.sizeZ()==1));
        List<Image> planes = all2D ?  (images instanceof List ? (List)images: new ArrayList<>(images)) : images.stream().flatMap(im -> ((List<Image>)im.splitZPlanes()).stream()).collect(Collectors.toList());
        return StreamConcatenation.concat((DoubleStream[])IntStream.range(0, planes.size()).mapToObj(i->planes.get(i).streamPlane(0)).toArray(s->new DoubleStream[s]));
    }

    public static DoubleStream stream(Map<Image, ImageMask> images, boolean masksHaveAbsoluteOffset) {
        // if all masks are blank masks or null -> use method with no masks
        if (Utils.objectsAllHaveSameProperty(images.values(), im -> im == null || im instanceof BlankMask)) return stream(images.keySet());
        else { // combine streams using image's. TODO check performances in 3D -> if necessary decompose to make a single concatenation
            DoubleStream[] streams = images.entrySet().stream().map(e->e.getKey().stream(e.getValue(), masksHaveAbsoluteOffset)).toArray(s->new DoubleStream[s]);
            return StreamConcatenation.concat(streams);
        }
    }
    /**
     * 
     * @param extent minimal values: if negative, will extend the image, if positive will crop the image. maximal values: if positive will extend the image, if negative will crop the image
     * @return 
     */
    public I extend(BoundingBox extent) {
        MutableBoundingBox resizeBB = getBoundingBox().resetOffset().extend(extent);
        if (sizeZ()==1) {
            resizeBB.zMin=0;
            resizeBB.zMax=0;
        }
        return crop(resizeBB);
    }
    public abstract void invert();
    
    public MutableBoundingBox getBoundingBox() {
        return new MutableBoundingBox(this);
    }
    public double[] getMinAndMax(ImageMask mask) {
        return getMinAndMax(mask, null);
    }
    
    /*
     * 
     * @param mask min and max are computed within the mask, or within the whole image if mask==null 
     * @return float[]{min, max}
    */
    public double[] getMinAndMax(ImageMask mask, BoundingBox limits) {
        if (limits==null) limits = new SimpleBoundingBox(this).resetOffset();
        ImageMask m = mask==null ? new BlankMask(this) : mask;
        double[] minAndMax = new double[]{Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
        LoopFunction function = (x, y, z) -> {
            if (m.insideMask(x, y, z)) {
                double value = getPixel(x, y, z);
                if (value > minAndMax[1]) {
                    minAndMax[1] = value;
                }
                if (value < minAndMax[0]) {
                    minAndMax[0] = value;
                }
            }
        };
        BoundingBox.loop(limits, function);
        return minAndMax;
    }

    public I cropWithOffset(BoundingBox bounds) {
        return crop(new SimpleBoundingBox(bounds).translate(getOffset().reverseOffset()));
    }
    
    public I crop(BoundingBox bounds) {
        //bounds.trimToImage(this);
        I res = newImage(name, new SimpleImageProperties(bounds, scaleXY, scaleZ));
        res.setCalibration(this);
        res.translate(this); // bounds are relative to this image
        if (!BoundingBox.intersect(getBoundingBox().resetOffset(), bounds)) return res; // no data is copied
        int offXSource = bounds.xMin();
        int yMin = bounds.yMin();
        int zMin = bounds.zMin();
        int xMax = bounds.xMax();
        int yMax = bounds.yMax();
        int zMax = bounds.zMax();
        int sizeXDest = bounds.sizeX();
        int oZ = -zMin;
        int oY_I = 0;
        int offXDest = 0;
        if (offXSource <= -1) {
            offXDest=-offXSource;
            offXSource = 0;
        }
        if (xMax >= sizeX) {
            xMax = sizeX - 1;
        }
        if (yMin <= -1) {
            oY_I = -sizeXDest * yMin;
            yMin = 0;
        }
        if (yMax >= sizeY) {
            yMax = sizeY - 1;
        }
        if (zMin <= -1) {
            zMin = 0;
        }
        if (zMax >= sizeZ) {
            zMax = sizeZ - 1;
        }
        int sizeXCopyDest = xMax - offXSource + 1;
        Object[] sourcePixels = getPixelArray();
        Object[] destPixels = res.getPixelArray();
        for (int z = zMin; z <= zMax; ++z) {
            int offYSource = yMin * sizeX;
            int offYDest = oY_I;
            for (int y = yMin; y <= yMax; ++y) {
                System.arraycopy(sourcePixels[z], offYSource + offXSource, destPixels[z + oZ], offYDest + offXDest, sizeXCopyDest);
                offYDest += sizeXDest;
                offYSource += sizeX;
            }
        }
        return res;
    }

    @Override
    public String toString() {
        return byteCount()+";"+super.toString()+";"+this.hashCode();
    }
}
