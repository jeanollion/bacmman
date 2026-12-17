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

import bacmman.utils.ArrayUtil;

import java.util.stream.DoubleStream;
import java.util.stream.IntStream;

public class ImageFloat16Scale extends ImageFloatingPoint<ImageFloat16Scale> implements PrimitiveType.ShortType{

    final private short[][] pixels;
    private double scale;
    private double invScale;
    private double offset;

    /**
     * Builds a new blank image with same properties as {@param properties}
     * @param name name of the new image
     * @param properties properties of the new image
     */
    public ImageFloat16Scale(String name, ImageProperties properties, double scale) {
        this(name, properties, scale, 0);
    }
    public ImageFloat16Scale(String name, ImageProperties properties, double scale, double offset) {
        super(name, properties);
        this.pixels=new short[sizeZ][sizeXY];
        this.scale = scale;
        this.invScale = 1 / scale;
        this.offset = offset;
    }
    public ImageFloat16Scale(String name, int sizeX, int sizeY, int sizeZ, double scale) {
        this(name, sizeX, sizeY, sizeZ, scale, 0);
    }
    public ImageFloat16Scale(String name, int sizeX, int sizeY, int sizeZ, double scale, double offset) {
        super(name, sizeX, sizeY, sizeZ);
        if (sizeZ>0 && sizeX>0 && sizeY>0) this.pixels=new short[sizeZ][sizeX*sizeY];
        else pixels = null;
        this.scale = scale;
        this.invScale = 1 / scale;
        this.offset = offset;
    }

    public ImageFloat16Scale(String name, int sizeX, short[][] pixels, double scale) {
        this(name, sizeX, pixels, scale, 0);
    }
    public ImageFloat16Scale(String name, int sizeX, short[][] pixels, double scale, double offset) {
        super(name, sizeX, sizeX>0?pixels[0].length/sizeX:0, pixels.length);
        this.pixels=pixels;
        this.scale = scale;
        this.invScale = 1 / scale;
        this.offset = offset;
    }

    public ImageFloat16Scale(String name, int sizeX, short[] pixels, double scale) {
        this(name, sizeX, pixels, scale, 0);
    }
    public ImageFloat16Scale(String name, int sizeX, short[] pixels, double scale, double offset) {
        super(name, sizeX, sizeX>0?pixels.length/sizeX:0, 1);
        this.pixels=new short[][]{pixels};
        this.scale = scale;
        this.invScale = 1 / scale;
        this.offset = offset;
    }
    public double getScale() {return scale;}
    /**
     * @return the affine offset of the encoding (value = this + raw*invScale).
     * Named getValueOffset because getOffset() is already taken by the spatial offset (SimpleImageProperties).
     */
    public double getValueOffset() {return offset;}
    /**
     * Multiplies every pixel value by {@param factor} without touching the raw values:
     * value = offset + raw*invScale becomes (offset*factor) + raw*(invScale*factor)
     */
    public void multiply(double factor) {
        offset *= factor;
        invScale *= factor;
        scale /= factor;
    }
    /**
     * @return {scale, offset} so that values in [{@param min}, {@param max}] are encoded onto the full
     * unsigned raw range [0, 65535] (offset = min, scale = 65535 / (max - min); no safety margin is needed
     * because the encoding clamps).
     * Degenerate cases: max == min (constant image) -&gt; {1, min}; NaN or infinite min/max -&gt; {1, 0}
     */
    public static double[] getOptimalScaleAndOffset(double min, double max) {
        if (Double.isNaN(min) || Double.isNaN(max) || Double.isInfinite(min) || Double.isInfinite(max)) return new double[]{1, 0};
        if (max == min) return new double[]{1, min}; // constant image: avoid an infinite scale
        return new double[]{65535. / (max - min), min};
    }
    /**
     * Encodes a value as an unsigned raw short: raw = clamp(round((value - offset) * scale), 0, 65535);
     * NaN encodes to raw 0. The raw value is stored in a short but must be read back as unsigned (raw &amp; 0xffff).
     */
    private short encode(double value) {
        if (Double.isNaN(value)) return 0;
        long raw = Math.round((value - offset) * scale);
        if (raw > 65535) return (short)65535;
        if (raw < 0) return 0;
        return (short)raw;
    }
    /**
     * Decodes an unsigned raw short to its value: offset + raw * invScale
     */
    private double decode(short raw) {
        return offset + (raw & 0xffff) * invScale;
    }
    @Override
    public ImageFloat16Scale getZPlane(int z) {
        if (z >=sizeZ) throw new IllegalArgumentException("Z-plane cannot be superior to sizeZ");
        else {
            ImageFloat16Scale res = new ImageFloat16Scale(name+"_z"+String.format("%05d", z), sizeX, pixels[z], scale, offset);
            res.setCalibration(this);
            res.translate(xMin, yMin, zMin+ z);
            return res;
        }
    }
    @Override public DoubleStream streamPlane(int z) {
        return IntStream.range(0, sizeXY).mapToDouble(i->decode(pixels[z][i]));
    }
    @Override public DoubleStream streamPlane(int z, ImageMask mask, boolean maskHasAbsoluteOffset) {
        if (maskHasAbsoluteOffset) {
            if (!(mask instanceof ImageMask2D) && (z<0 || z>=sizeZ || z+zMin-mask.zMin()<0 || z+zMin-mask.zMin()>=mask.sizeZ())) return DoubleStream.empty();
            SimpleBoundingBox inter = BoundingBox.getIntersection2D(this, mask);
            if (inter.isEmpty()) return DoubleStream.empty();
            if (inter.sameBounds(this) && (inter.sameBounds(mask) || (mask instanceof ImageMask2D && inter.sameBounds2D(mask)))) {
                if (mask instanceof BlankMask) return this.streamPlane(z);
                else return IntStream.range(0,sizeXY).mapToDouble(i->mask.insideMask(i, z)?decode(pixels[z][i]):Double.NaN).filter(v->!Double.isNaN(v));
            }
            else { // loop within intersection
                int sX = inter.sizeX();
                int offX = inter.xMin();
                int offY = inter.yMin();
                return IntStream.range(0,inter.getSizeXY()).mapToDouble(i->{
                        int x = i%sX+offX;
                        int y = i/sX+offY;
                        return mask.insideMaskWithOffset(x, y, z+zMin)?decode(pixels[z][x+y*sizeX-offsetXY]):Double.NaN;}
                ).filter(v->!Double.isNaN(v));
            }
        }
        else { // masks is relative to image
            if (!(mask instanceof ImageMask2D) && (z<0 || z>=sizeZ || z-mask.zMin()<0 || z-mask.zMin()>=mask.sizeZ())) return DoubleStream.empty();
            SimpleBoundingBox inter = BoundingBox.getIntersection2D(new SimpleBoundingBox(this).resetOffset(), mask);
            if (inter.isEmpty()) return DoubleStream.empty();
            if (inter.sameBounds(this) && (inter.sameBounds(mask) || (mask instanceof ImageMask2D && inter.sameBounds2D(mask)))) {
                if (mask instanceof BlankMask) return this.streamPlane(z);
                else return IntStream.range(0, sizeXY).mapToDouble(i->mask.insideMask(i, z)?decode(pixels[z][i]):Double.NaN).filter(v->!Double.isNaN(v));
            }
            else {
                int sX = inter.sizeX();
                int offX = inter.xMin();
                int offY = inter.yMin();
                return IntStream.range(0,inter.getSizeXY()).mapToDouble(i->{
                        int x = i%sX+offX;
                        int y = i/sX+offY;
                        return mask.insideMaskWithOffset(x, y, z)?decode(pixels[z][x+y*sizeX]):Double.NaN;}
                ).filter(v->!Double.isNaN(v));
            }
        }
    }
    @Override
    public double getPixel(int x, int y, int z) {
        return decode(pixels[z][x+y*sizeX]);
    }

    @Override
    public double getPixelLinInterX(int x, int y, int z, float dx) {
        if (dx==0) return decode(pixels[z][x + y * sizeX]);
        return  offset + ((pixels[z][x + y * sizeX] & 0xffff) * (1-dx) + dx * (pixels[z][x + 1 + y * sizeX] & 0xffff)) * invScale;
    }

    @Override
    public double getPixel(int xy, int z) {
        return decode(pixels[z][xy]);
    }
    
    @Override
    public void setPixel(int x, int y, int z, double value) {
        pixels[z][x+y*sizeX]=encode(value);
    }

    @Override
    public void addPixel(int x, int y, int z, double value) {
        if (Double.isNaN(value)) return; // NaN: pixel unchanged
        pixels[z][x+y*sizeX]=encode(decode(pixels[z][x+y*sizeX]) + value); // value-correct and saturating
    }

    @Override
    public void setPixel(int xy, int z, double value) {
        pixels[z][xy]=encode(value);
    }
    
    public void setPixel(int x, int y, int z, float value) {
        pixels[z][x+y*sizeX]=encode(value);
    }

    public void setPixelWithOffset(int x, int y, int z, float value) {
        pixels[z-zMin][x-offsetXY + y * sizeX] = encode(value);
    }
    
    @Override
    public void setPixelWithOffset(int x, int y, int z, double value) {
        pixels[z-zMin][x-offsetXY + y * sizeX] = encode(value);
    }
    @Override
    public void addPixelWithOffset(int x, int y, int z, double value) {
        if (Double.isNaN(value)) return; // NaN: pixel unchanged
        pixels[z-zMin][x-offsetXY + y * sizeX] = encode(decode(pixels[z-zMin][x-offsetXY + y * sizeX]) + value); // value-correct and saturating
    }

    public void setPixel(int xy, int z, float value) {
        pixels[z][xy]=encode(value);
    }
    
    @Override
    public double getPixelWithOffset(int x, int y, int z) {
        return decode(pixels[z-zMin][x-offsetXY + y * sizeX]);
    }

    @Override
    public ImageFloat16Scale duplicate(String name) {
        short[][] newPixels = new short[sizeZ][sizeXY];
        for (int z = 0; z< sizeZ; ++z) System.arraycopy(pixels[z], 0, newPixels[z], 0, sizeXY);
        return new ImageFloat16Scale(name, sizeX, newPixels, scale, offset).setCalibration(this).translate(this);
    }
    
    @Override
    public short[][] getPixelArray() {
        return pixels;
    }

    @Override
    protected boolean encodingParametersEqual(Image other) {
        ImageFloat16Scale o = (ImageFloat16Scale) other;
        return scale == o.scale && invScale == o.invScale && offset == o.offset;
    }
    @Override
    public boolean floatingPoint() {return true;}

    @Override
    public ImageFloat16Scale newImage(String name, ImageProperties properties) {
        return new ImageFloat16Scale(name, properties, scale, offset);
    }
    
    /**
     * Inverts every pixel value (new value = max - value where max is the current maximum) by changing the
     * affine parameters only, without touching the raw values: offset' = max - offset, invScale' = -invScale,
     * scale' = -scale (a negative scale works in encode/decode).
     */
    @Override
    public void invert() {
        invert(this.getMinAndMax(null)[1]);
    }

    /**
     * Inverts every pixel value relatively to {@param max} (new value = max - value) by changing the affine parameters only
     * (see {@link #invert()}); used when the maximum is computed over a larger image (e.g. all the tiles of a tiled image)
     */
    public void invert(double max) {
        offset = max - offset;
        invScale = -invScale;
        scale = -scale;
    }

    // image mask implementation

    /**
     * @return the raw value that 0 is encoded to, or -1 if 0 is not within the encoded range: a voxel is inside the mask iff its raw value differs from it
     * (comparing the decoded value to 0 would fail: with an offset, 0 is generally not exactly representable)
     */
    private int zeroRaw() {
        double x = (0 - offset) * scale; // same expression as encode(0)
        if (Double.isNaN(x)) return -1;
        long r = Math.round(x);
        if (r < 0 || r > 65535) return -1;
        return (int)r;
    }
    // a voxel is inside the mask iff its VALUE != 0 (with an offset, raw==0 no longer means value 0)
    
    @Override
    public boolean insideMask(int x, int y, int z) {
        return (pixels[z][x+y*sizeX] & 0xffff)!=zeroRaw();
    }

    @Override
    public boolean insideMask(int xy, int z) {
        return (pixels[z][xy] & 0xffff)!=zeroRaw();
    }
    
    @Override
    public boolean insideMaskWithOffset(int x, int y, int z) {
        return (pixels[z-zMin][x-offsetXY + y * sizeX] & 0xffff)!=zeroRaw();
    }

    @Override
    public int count() {
        int count = 0;
        int zr = zeroRaw();
        for (int z = 0; z< sizeZ; ++z) {
            for (int xy=0; xy<sizeXY; ++xy) {
                if ((pixels[z][xy] & 0xffff)!=zr) ++count;
            }
        }
        return count;
    }

    @Override
    public ImageMask duplicateMask() {
        return duplicate("");
    }
}
