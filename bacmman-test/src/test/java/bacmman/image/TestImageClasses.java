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

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

public class TestImageClasses {

    /** image filled with increasing values (1..sizeX*sizeY*sizeZ), optionally with a z offset */
    private ImageByte makeImage(int sizeX, int sizeY, int sizeZ, int zMin) {
        ImageByte image = new ImageByte("test", new SimpleImageProperties(new SimpleBoundingBox(0, sizeX-1, 0, sizeY-1, zMin, zMin+sizeZ-1), 1, 1));
        int v = 1;
        for (int z = 0; z < sizeZ; ++z) for (int xy = 0; xy < sizeX*sizeY; ++xy) image.setPixel(xy, z, v++);
        return image;
    }

    // ------------------------------------------------------------------
    // item 1: Image.stream with an ImageMask2D must stream all planes
    // ------------------------------------------------------------------
    @Test
    public void testStream2DMaskSinglePlane() {
        ImageByte image = makeImage(2, 2, 1, 0);
        ImageMask2D mask = new ImageMask2D(new BlankMask(2, 2, 1));
        assertEquals(4, image.stream(mask, true).toArray().length);
        assertEquals(4, image.stream(mask, false).toArray().length);
    }

    @Test
    public void testStream2DMaskThreePlanes() {
        ImageByte image = makeImage(2, 2, 3, 0);
        ImageMask2D mask = new ImageMask2D(new BlankMask(2, 2, 1));
        assertEquals(12, image.stream(mask, true).toArray().length);
        assertEquals(12, image.stream(mask, false).toArray().length);
        // same with a z offset on the image (absolute mask)
        ImageByte imageOff = makeImage(2, 2, 3, 5);
        assertEquals(12, imageOff.stream(mask, true).toArray().length);
    }

    // ------------------------------------------------------------------
    // item 2: ImageInteger.streamInt must use image-local plane indices
    // ------------------------------------------------------------------
    @Test
    public void testStreamIntWithZOffset() {
        ImageByte image = makeImage(2, 2, 3, 5); // zMin = 5
        ImageMask mask = new BlankMask(image); // absolute mask with the same bounds
        int[] values = image.streamInt(mask, true).toArray();
        assertEquals(12, values.length);
        // relative 2D mask
        ImageMask2D mask2D = new ImageMask2D(new BlankMask(2, 2, 1));
        assertEquals(12, image.streamInt(mask2D, false).toArray().length);
    }

    // ------------------------------------------------------------------
    // item 3: relative-mask z-guard in streamPlane/streamIntPlane
    // ------------------------------------------------------------------
    @Test
    public void testRelativeMaskGuardZOffset() {
        ImageByte image = makeImage(2, 2, 3, 5); // zMin = 5
        // relative mask on the last plane only (mask coords are image-local)
        ImageMask mask = new BlankMask(new SimpleBoundingBox(0, 1, 0, 1, 2, 2), 1, 1);
        assertEquals(4, image.stream(mask, false).toArray().length);
        assertEquals(4, image.streamInt(mask, false).toArray().length);
        // same for ImageDouble
        ImageDouble imageD = new ImageDouble("testD", new SimpleImageProperties(new SimpleBoundingBox(0, 1, 0, 1, 5, 7), 1, 1));
        double[] valuesD = imageD.stream(mask, false).toArray();
        assertEquals(4, valuesD.length);
    }

    @Test
    public void testImageFormulaRelativeMaskGuardZOffset() {
        ImageByte a = makeImage(2, 2, 3, 5); // zMin = 5
        ImageFormula formula = new ImageFormula(values -> values[0] + 1, a);
        // relative mask on the last plane only (mask coords are image-local): the guard must not add zMin
        ImageMask mask = new BlankMask(new SimpleBoundingBox(0, 1, 0, 1, 2, 2), 1, 1);
        assertEquals(4, formula.stream(mask, false).toArray().length);
        assertEquals(0, formula.streamPlane(0, mask, false).count());
        assertEquals(4, formula.streamPlane(2, mask, false).count());
    }

    @Test
    public void testImageFloatRelativeFullBoundsMask() {
        // ImageFloat relative branch must query the mask like its siblings (insideMask(i, z))
        ImageFloat image = makeImageFloat(2, 2, 3, 5);
        ImageMask mask = new BlankMask(2, 2, 3); // relative, full bounds
        assertEquals(12, image.stream(mask, false).toArray().length);
    }

    private ImageFloat makeImageFloat(int sizeX, int sizeY, int sizeZ, int zMin) {
        ImageFloat image = new ImageFloat("test", new SimpleImageProperties(new SimpleBoundingBox(0, sizeX-1, 0, sizeY-1, zMin, zMin+sizeZ-1), 1, 1));
        int v = 1;
        for (int z = 0; z < sizeZ; ++z) for (int xy = 0; xy < sizeX*sizeY; ++xy) image.setPixel(xy, z, (float)v++);
        return image;
    }

    // ------------------------------------------------------------------
    // item 4: ImageDouble must store exact doubles
    // ------------------------------------------------------------------
    @Test
    public void testImageDoublePrecision() {
        ImageDouble image = new ImageDouble("test", 2, 2, 1);
        image.setPixel(0, 0, 0, 1.0/3);
        assertEquals(1.0/3, image.getPixel(0, 0, 0), 0.0);
        image.setPixelWithOffset(0, 0, 0, 1.0/3);
        assertEquals(1.0/3, image.getPixelWithOffset(0, 0, 0), 0.0);
        image.addPixel(0, 0, 0, 0.1);
        image.addPixel(1, 0, 0, 0.1);
        image.addPixel(1, 0, 0, 0.2);
        image.addPixelWithOffset(1, 0, 0, 0.0);
        assertEquals(0.30000000000000004, image.getPixel(1, 0, 0), 0.0);
        // linear interpolation must keep double precision
        ImageDouble li = new ImageDouble("li", 2, 1, 1);
        li.setPixel(0, 0, 0, 1.0/3);
        li.setPixel(1, 0, 0, 2.0/3);
        assertEquals(0.5, li.getPixelLinInterX(0, 0, 0, 0.5f), 0.0);
        // invert must keep double precision
        ImageDouble inv = new ImageDouble("inv", 2, 1, 1);
        inv.setPixel(0, 0, 0, 0.0);
        inv.setPixel(1, 0, 0, 2.0/3);
        inv.invert();
        assertEquals(2.0/3, inv.getPixel(0, 0, 0), 0.0);
        assertEquals(0.0, inv.getPixel(1, 0, 0), 0.0);
    }

    // ------------------------------------------------------------------
    // item 5: ImageView.invert must only invert the view's voxels
    // ------------------------------------------------------------------
    @Test
    public void testImageViewInvert() {
        ImageByte source = new ImageByte("source", 4, 4, 1);
        for (int y = 0; y < 4; ++y) for (int x = 0; x < 4; ++x) source.setPixel(x, y, 0, x + y*4); // values 0..15
        ImageView<ImageByte> view = new ImageView<>(source, new SimpleBoundingBox(1, 2, 1, 2, 0, 0));
        view.invert();
        // outside voxels are untouched
        assertEquals(0.0, source.getPixel(0, 0, 0), 0.0);
        assertEquals(3.0, source.getPixel(3, 0, 0), 0.0);
        assertEquals(4.0, source.getPixel(0, 1, 0), 0.0);
        assertEquals(15.0, source.getPixel(3, 3, 0), 0.0);
        // inside voxels: max over the view is 2+2*4 = 10, so value -> 10 - value
        assertEquals(5.0, source.getPixel(1, 1, 0), 0.0);  // 10 - (1+1*4)
        assertEquals(4.0, source.getPixel(2, 1, 0), 0.0);  // 10 - (2+1*4)
        assertEquals(1.0, source.getPixel(1, 2, 0), 0.0);  // 10 - (1+2*4)
        assertEquals(0.0, source.getPixel(2, 2, 0), 0.0);  // 10 - (2+2*4)
    }



    // ------------------------------------------------------------------
    // item 7: getPixelWithOffset with negative coordinates
    // ------------------------------------------------------------------
    @Test
    public void testGetPixelWithOffsetNegativeCoordinate() {
        // image of sizeX=10 with xMin=-5: local x=4 is global x=-1, local x=5 is global x=0
        ImageByte image = new ImageByte("test", new SimpleImageProperties(new SimpleBoundingBox(-5, 4, 0, 0, 0, 0), 1, 1));
        image.setPixel(4, 0, 0, 10);
        image.setPixel(5, 0, 0, 20);
        assertEquals(15.0, image.getPixelWithOffset(-0.5, 0, 0), 1e-9);
        assertEquals(10.0, image.getPixelWithOffset(-1.0, 0, 0), 1e-9);
        assertEquals(20.0, image.getPixelWithOffset(0.0, 0, 0), 1e-9);
    }

    // ------------------------------------------------------------------
    // item 8: pasteImageView must not mutate the caller's offset
    // ------------------------------------------------------------------
    @Test
    public void testPasteImageViewDoesNotMutateOffset() {
        ImageByte source = new ImageByte("source", 4, 4, 1);
        for (int y = 0; y < 4; ++y) for (int x = 0; x < 4; ++x) source.setPixel(x, y, 0, x + y*4);
        ImageByte dest = new ImageByte("dest", 6, 6, 1);
        Offset offset = new MutableBoundingBox(2, 1, 0);
        BoundingBox sourceView = new SimpleBoundingBox(1, 2, 1, 2, 0, 0);
        Image.pasteImageView(source, dest, offset, sourceView);
        // the offset object must be unchanged
        assertEquals(2, offset.xMin());
        assertEquals(1, offset.yMin());
        assertEquals(0, offset.zMin());
        // and the paste itself must be correct
        assertEquals(5.0, dest.getPixel(2, 1, 0), 0.0); // source (1,1) = 1+1*4
        assertEquals(10.0, dest.getPixel(3, 2, 0), 0.0); // source (2,2) = 2+2*4
        assertEquals(0.0, dest.getPixel(0, 0, 0), 0.0); // outside the paste zone
    }

    // ------------------------------------------------------------------
    // item 9: mergeZPlanes supports lower-precision float types
    // ------------------------------------------------------------------
    @Test
    public void testMergeZPlanesFloat16Scale() {
        ImageFloat source = new ImageFloat("source", 2, 2, 2);
        source.setPixel(0, 0, 0, 1.5f);
        source.setPixel(1, 0, 0, -2.25f);
        source.setPixel(0, 1, 1, 3.5f);
        ImageFloat16Scale scaled = TypeConverter.toFloat16(source, null);
        List<ImageFloat16Scale> planes = Arrays.asList(scaled.getZPlane(0), scaled.getZPlane(1));
        ImageFloat16Scale merged = Image.mergeZPlanes(planes);
        assertNotNull("mergeZPlanes must support ImageFloat16Scale", merged);
        assertEquals(2, merged.sizeZ());
        // scale and value offset are kept
        assertEquals(scaled.getScale(), merged.getScale(), 0.0);
        assertEquals(scaled.getValueOffset(), merged.getValueOffset(), 0.0);
        // values are preserved exactly (same raw encoding)
        assertEquals(scaled.getPixel(0, 0, 0), merged.getPixel(0, 0, 0), 0.0);
        assertEquals(scaled.getPixel(1, 0, 0), merged.getPixel(1, 0, 0), 0.0);
        assertEquals(scaled.getPixel(0, 1, 1), merged.getPixel(0, 1, 1), 0.0);
        assertEquals(scaled.getPixel(0, 1, 0), merged.getPixel(0, 1, 0), 0.0);
    }

    // ------------------------------------------------------------------
    // item 10: ImageFormula values unchanged (plain-loop evaluation)
    // ------------------------------------------------------------------
    @Test
    public void testImageFormulaValues() {
        ImageByte a = new ImageByte("a", 2, 1, 1);
        ImageByte b = new ImageByte("b", 2, 1, 1);
        a.setPixel(0, 0, 0, 1); a.setPixel(1, 0, 0, 2);
        b.setPixel(0, 0, 0, 10); b.setPixel(1, 0, 0, 20);
        ImageFormula formula = new ImageFormula(values -> values[0] + values[1] / 10.0, a, b);
        assertEquals(2.0, formula.getPixel(0, 0, 0), 1e-9);
        assertEquals(4.0, formula.getPixel(1, 0, 0), 1e-9);
        assertEquals(2.0, formula.getPixelWithOffset(0, 0, 0), 1e-9);
        assertEquals(3.0, formula.getPixelLinInterX(0, 0, 0, 0.5f), 1e-9);
        double[] values = formula.stream().toArray();
        assertEquals(2, values.length);
        assertEquals(2.0, values[0], 1e-9);
        assertEquals(4.0, values[1], 1e-9);
    }

    // ------------------------------------------------------------------
    // follow-up 1: integer rounding (Math.round semantics: floor(v+0.5)) and saturation
    // ------------------------------------------------------------------
    @Test
    public void testImageIntRoundingAndSaturation() {
        ImageInt im = new ImageInt("ii", 2, 2, 1);
        im.setPixel(0, 0, 0, 2.5);
        assertEquals("2.5 rounds to 3", 3, im.getPixel(0, 0, 0), 0.0);
        im.setPixel(1, 0, 0, 2.4);
        assertEquals("2.4 rounds to 2", 2, im.getPixel(1, 0, 0), 0.0);
        im.setPixel(0, 1, 0, -0.7);
        assertEquals("-0.7 rounds to -1", -1, im.getPixel(0, 1, 0), 0.0);
        im.setPixel(1, 1, 0, Double.NaN);
        assertEquals("NaN rounds to 0", 0, im.getPixel(1, 1, 0), 0.0);
        im.setPixel(0, 0, 0, 3e9); // > Integer.MAX_VALUE
        assertEquals("saturates at Integer.MAX_VALUE", Integer.MAX_VALUE, im.getPixel(0, 0, 0), 0.0);
        im.setPixel(1, 0, 0, -3e9);
        assertEquals("saturates at Integer.MIN_VALUE", Integer.MIN_VALUE, im.getPixel(1, 0, 0), 0.0);
        // setPixelWithOffset variants
        im.translate(10, 10, 0);
        im.setPixelWithOffset(10, 10, 0, 2.5);
        assertEquals("offset 2.5 -> 3", 3, im.getPixelWithOffset(10, 10, 0), 0.0);
        im.setPixelWithOffset(11, 10, 0, -0.7);
        assertEquals("offset -0.7 -> -1", -1, im.getPixelWithOffset(11, 10, 0), 0.0);
        im.setPixelWithOffset(10, 11, 0, Double.NaN);
        assertEquals("offset NaN -> 0", 0, im.getPixelWithOffset(10, 11, 0), 0.0);
        // addPixel: new = clamp(current + round(value)), both signs
        im.setPixel(0, 0, 0, 20);
        im.addPixel(0, 0, 0, -5);
        assertEquals("20 + (-5) -> 15", 15, im.getPixel(0, 0, 0), 0.0);
        im.setPixel(1, 0, 0, 10);
        im.addPixel(1, 0, 0, -0.7);
        assertEquals("10 + round(-0.7) -> 9", 9, im.getPixel(1, 0, 0), 0.0);
        im.setPixel(0, 1, 0, Integer.MAX_VALUE);
        im.addPixel(0, 1, 0, 1e18);
        assertEquals("MAX + huge -> MAX", Integer.MAX_VALUE, im.getPixel(0, 1, 0), 0.0);
        im.setPixel(1, 1, 0, Integer.MIN_VALUE);
        im.addPixel(1, 1, 0, -1e18);
        assertEquals("MIN + huge negative -> MIN", Integer.MIN_VALUE, im.getPixel(1, 1, 0), 0.0);
        // addPixelWithOffset variants
        // pixel (0,0) currently holds 15 (20 - 5)
        im.addPixelWithOffset(10, 10, 0, 2.5);
        assertEquals("offset add 2.5 -> 15+3=18", 18, im.getPixelWithOffset(10, 10, 0), 0.0);
        im.addPixelWithOffset(10, 10, 0, -10);
        assertEquals("offset add -10 -> 8", 8, im.getPixelWithOffset(10, 10, 0), 0.0);
    }

    @Test
    public void testImageByteRoundingAndSaturation() {
        ImageByte im = new ImageByte("ib", 2, 2, 1);
        im.setPixel(0, 0, 0, 300.0);
        assertEquals("300 saturates to 255", 255, im.getPixel(0, 0, 0), 0.0);
        im.setPixel(1, 0, 0, -5.0);
        assertEquals("-5 saturates to 0", 0, im.getPixel(1, 0, 0), 0.0);
        im.setPixel(0, 1, 0, 2.5);
        assertEquals("2.5 rounds to 3", 3, im.getPixel(0, 1, 0), 0.0);
        im.setPixel(1, 1, 0, Double.NaN);
        assertEquals("NaN -> 0", 0, im.getPixel(1, 1, 0), 0.0);
        // setPixelWithOffset variants
        im.translate(10, 10, 0);
        im.setPixelWithOffset(10, 10, 0, 300.0);
        assertEquals("offset 300 -> 255", 255, im.getPixelWithOffset(10, 10, 0), 0.0);
        im.setPixelWithOffset(11, 10, 0, -5.0);
        assertEquals("offset -5 -> 0", 0, im.getPixelWithOffset(11, 10, 0), 0.0);
        im.setPixelWithOffset(10, 11, 0, 2.5);
        assertEquals("offset 2.5 -> 3", 3, im.getPixelWithOffset(10, 11, 0), 0.0);
        // addPixel: saturation and negative deltas
        im.setPixel(0, 0, 0, 250);
        im.addPixel(0, 0, 0, 10);
        assertEquals("250 + 10 -> 255", 255, im.getPixel(0, 0, 0), 0.0);
        im.setPixel(1, 0, 0, 20);
        im.addPixel(1, 0, 0, -5);
        assertEquals("20 + (-5) -> 15", 15, im.getPixel(1, 0, 0), 0.0);
        im.setPixel(0, 1, 0, 5);
        im.addPixel(0, 1, 0, -100);
        assertEquals("5 + (-100) -> 0", 0, im.getPixel(0, 1, 0), 0.0);
        im.setPixel(1, 1, 0, 7);
        im.addPixel(1, 1, 0, Double.NaN);
        assertEquals("NaN add is a no-op", 7, im.getPixel(1, 1, 0), 0.0);
        // addPixelWithOffset variants
        im.setPixel(0, 0, 0, 100);
        im.addPixelWithOffset(10, 10, 0, 200);
        assertEquals("offset 100 + 200 -> 255", 255, im.getPixelWithOffset(10, 10, 0), 0.0);
        im.addPixelWithOffset(10, 10, 0, -300);
        assertEquals("offset 255 + (-300) -> 0", 0, im.getPixelWithOffset(10, 10, 0), 0.0);
    }

    @Test
    public void testImageShortRoundingAndSaturation() {
        ImageShort im = new ImageShort("is", 2, 2, 1);
        im.setPixel(0, 0, 0, 70000.0);
        assertEquals("70000 saturates to 65535", 65535, im.getPixel(0, 0, 0), 0.0);
        im.setPixel(1, 0, 0, 2.5);
        assertEquals("2.5 rounds to 3", 3, im.getPixel(1, 0, 0), 0.0);
        im.setPixel(0, 1, 0, -0.7);
        assertEquals("-0.7 saturates to 0", 0, im.getPixel(0, 1, 0), 0.0);
        im.setPixel(1, 1, 0, Double.NaN);
        assertEquals("NaN -> 0", 0, im.getPixel(1, 1, 0), 0.0);
        // setPixelWithOffset variants
        im.translate(10, 10, 0);
        im.setPixelWithOffset(10, 10, 0, 70000.0);
        assertEquals("offset 70000 -> 65535", 65535, im.getPixelWithOffset(10, 10, 0), 0.0);
        im.setPixelWithOffset(11, 10, 0, 2.5);
        assertEquals("offset 2.5 -> 3", 3, im.getPixelWithOffset(11, 10, 0), 0.0);
        // addPixel: must not overflow the short range
        im.setPixel(0, 0, 0, 65530);
        im.addPixel(0, 0, 0, 10);
        assertEquals("65530 + 10 -> 65535 (no overflow)", 65535, im.getPixel(0, 0, 0), 0.0);
        im.setPixel(1, 0, 0, 20);
        im.addPixel(1, 0, 0, -5);
        assertEquals("20 + (-5) -> 15", 15, im.getPixel(1, 0, 0), 0.0);
        im.setPixel(0, 1, 0, 3);
        im.addPixel(0, 1, 0, -10);
        assertEquals("3 + (-10) -> 0", 0, im.getPixel(0, 1, 0), 0.0);
        // addPixelWithOffset variants
        im.setPixel(0, 0, 0, 65530);
        im.addPixelWithOffset(10, 10, 0, 10);
        assertEquals("offset 65530 + 10 -> 65535", 65535, im.getPixelWithOffset(10, 10, 0), 0.0);
        im.addPixelWithOffset(10, 10, 0, -70000);
        assertEquals("offset 65535 + (-70000) -> 0", 0, im.getPixelWithOffset(10, 10, 0), 0.0);
    }

    @Test
    public void testTypeConverterRoundsWithoutDoubleRounding() {
        ImageDouble src = new ImageDouble("src", 1, 3, 1);
        src.setPixel(0, 0, 0, 2.6);
        src.setPixel(1, 0, 0, 2.2);
        src.setPixel(2, 0, 0, -0.7);
        ImageInt ii = TypeConverter.toInt(src, null);
        assertEquals("toInt(2.6) -> 3", 3, ii.getPixel(0, 0, 0), 0.0);
        assertEquals("toInt(2.2) -> 2", 2, ii.getPixel(1, 0, 0), 0.0);
        assertEquals("toInt(-0.7) -> -1", -1, ii.getPixel(2, 0, 0), 0.0);
        ImageShort is = TypeConverter.toShort(src, null);
        assertEquals("toShort(2.6) -> 3", 3, is.getPixel(0, 0, 0), 0.0);
        assertEquals("toShort(2.2) -> 2", 2, is.getPixel(1, 0, 0), 0.0);
        ImageByte ib = TypeConverter.toByte(src, null);
        assertEquals("toByte(2.6) -> 3", 3, ib.getPixel(0, 0, 0), 0.0);
        assertEquals("toByte(2.2) -> 2", 2, ib.getPixel(1, 0, 0), 0.0);
    }

    // ------------------------------------------------------------------
    // follow-up 2: streamIntPlane absolute branch must exempt ImageMask2D
    // ------------------------------------------------------------------
    @Test
    public void testStreamInt2DMaskAbsoluteOffsetAllPlanes() {
        ImageMask2D mask = new ImageMask2D(new BlankMask(2, 2, 1));
        ImageByte imByte = makeImage(2, 2, 3, 5); // zMin = 5
        assertEquals("ImageByte: 2D mask with useOffset=true streams all 3 planes", 12, imByte.streamInt(mask, true).toArray().length);
        ImageShort imShort = new ImageShort("is", 2, 2, 3);
        imShort.translate(0, 0, 5);
        int v = 1;
        for (int z = 0; z < 3; ++z) for (int xy = 0; xy < 4; ++xy) imShort.setPixel(xy, z, v++);
        assertEquals("ImageShort: 2D mask with useOffset=true streams all 3 planes", 12, imShort.streamInt(mask, true).toArray().length);
        ImageInt imInt = new ImageInt("ii", 2, 2, 3);
        imInt.translate(0, 0, 5);
        v = 1;
        for (int z = 0; z < 3; ++z) for (int xy = 0; xy < 4; ++xy) imInt.setPixel(xy, z, v++);
        assertEquals("ImageInt: 2D mask with useOffset=true streams all 3 planes", 12, imInt.streamInt(mask, true).toArray().length);
    }

    // ------------------------------------------------------------------
    // follow-up 3: getPixel/getPixelWithOffset robust at the borders
    // ------------------------------------------------------------------
    @Test
    public void testGetPixelBorderRobustness() {
        ImageByte image = makeImage(10, 10, 1, 0); // pixel (x,y) = 1 + y*10 + x
        assertEquals("slightly negative x clamps to first pixel", 1.0, image.getPixel(-1e-9, 0, 0), 1e-9);
        assertEquals("negative fractional x clamps to first pixel", 1.0, image.getPixel(-0.3, 0, 0), 1e-9);
        assertEquals("last pixel x does not read past the end", 10.0, image.getPixel(9, 0, 0), 1e-9);
        assertEquals("last pixel + 0.5 clamps to last pixel", 10.0, image.getPixel(9.5, 0, 0), 1e-9);
        assertEquals("negative y clamps", 1.0, image.getPixel(0, -0.3, 0), 1e-9);
        assertEquals("last y row + 0.5 clamps", 91.0, image.getPixel(0, 9.5, 0), 1e-9);
        assertEquals("negative z clamps", 1.0, image.getPixel(0, 0, -0.3), 1e-9);
        assertEquals("z + 0.5 on single plane clamps", 1.0, image.getPixel(0, 0, 0.5), 1e-9);
        // interior interpolation is unchanged: pixels (0,0)=1 and (1,0)=2 -> 1.5
        assertEquals(1.5, image.getPixel(0.5, 0, 0), 1e-9);
    }

    @Test
    public void testGetPixelWithOffsetBorderRobustness() {
        // sizeX=10, xMin=-5: global x=-5 is local 0, global x=4 is local 9
        ImageByte image = new ImageByte("test", new SimpleImageProperties(new SimpleBoundingBox(-5, 4, 0, 0, 0, 0), 1, 1));
        image.setPixel(0, 0, 0, 10);
        image.setPixel(9, 0, 0, 20);
        assertEquals("slightly negative global x clamps to first local pixel", 10.0, image.getPixelWithOffset(-5 - 1e-9, 0, 0), 1e-9);
        assertEquals("negative fractional global x clamps to first local pixel", 10.0, image.getPixelWithOffset(-5.3, 0, 0), 1e-9);
        assertEquals("last local pixel does not read past the end", 20.0, image.getPixelWithOffset(4, 0, 0), 1e-9);
        assertEquals("last local pixel + 0.5 clamps to last pixel", 20.0, image.getPixelWithOffset(4.5, 0, 0), 1e-9);
        // interior interpolation is unchanged: x=-4.5 -> local xi=0, frac 0.5 -> 10*0.5 + 0*0.5
        assertEquals(5.0, image.getPixelWithOffset(-4.5, 0, 0), 1e-9);
    }

    // ------------------------------------------------------------------
    // item 10: getMinAndMax / crop regression
    // ------------------------------------------------------------------
    @Test
    public void testGetMinAndMaxAndCrop() {
        ImageByte image = makeImage(3, 3, 2, 0); // values 1..18
        double[] minMax = image.getMinAndMax(null);
        assertEquals(1.0, minMax[0], 0.0);
        assertEquals(18.0, minMax[1], 0.0);
        ImageByte crop = image.crop(new SimpleBoundingBox(1, 2, 0, 1, 0, 1));
        assertEquals(2, crop.sizeX());
        assertEquals(2, crop.sizeY());
        assertEquals(2, crop.sizeZ());
        assertEquals(image.getPixel(1, 0, 0), crop.getPixel(0, 0, 0), 0.0);
        assertEquals(image.getPixel(2, 1, 1), crop.getPixel(1, 1, 1), 0.0);
    }
}