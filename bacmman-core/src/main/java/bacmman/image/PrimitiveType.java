package bacmman.image;

import java.util.Comparator;

/**
 * Interface for images whose pixels are stored in a primitive array, as declared by the
 * {@code getPixelArray()} method.
 * <br><b>Design principle:</b> the {@code ByteType}/{@code ShortType}/... sub-interfaces reflect the
 * PRIMITIVE ARRAY type only, not the meaning of the values it holds. Using {@code getPixelArray()}
 * is fine where the value encoding does not matter (paste, crop, copy, raw disk I/O of the same type).
 * Wherever the VALUE encoding matters (interpreting pixels as numbers, clamping, wrapping as ImgLib2
 * numeric types, writing to file formats), code must not assume that a {@code ByteType}/{@code ShortType}
 * image stores unsigned integers: lower-precision floating point images
 * (ImageFloat16 = IEEE half-float bits, ImageFloat16Scale = offset + unsigned raw * 1/scale,
 * ImageFloat8Scale/ImageFloatU8Scale = raw value * 1/scale) implement these interfaces
 * while returning {@code floatingPoint() == true}:
 * such images must be read/written through getPixel/setPixel (or converted to float/double first).
 */
public interface PrimitiveType {
    Object[] getPixelArray();
    int byteCount();
    boolean floatingPoint();
    default boolean typeEquals(PrimitiveType other) {
        return byteCount() == other.byteCount() && floatingPoint() == other.floatingPoint();
    }
    interface ByteType extends PrimitiveType {
        byte[][] getPixelArray();
        default int byteCount() {return 1;}
        default boolean floatingPoint() {return false;}
    }
    interface ShortType extends PrimitiveType {
        short[][] getPixelArray();
        default int byteCount() {return 2;}
        default boolean floatingPoint() {return false;}
    }
    interface FloatType extends PrimitiveType {
        float[][] getPixelArray();
        default int byteCount() {return 4;}
        default boolean floatingPoint() {return true;}
    }
    interface IntType extends PrimitiveType {
        int[][] getPixelArray();
        default int byteCount() {return 4;}
        default boolean floatingPoint() {return false;}
    }
    interface DoubleType extends PrimitiveType {
        double[][] getPixelArray();
        default int byteCount() {return 8;}
        default boolean floatingPoint() {return true;}
    }

    static Comparator<Image> typeComparator() { // floating point last,
        return (i1, i2) -> {
            int c = Boolean.compare(i1.floatingPoint(), i2.floatingPoint());
            if (c == 0) {
                return Integer.compare(i1.byteCount(), i2.byteCount());
            } else return c;
        };
    }
}
