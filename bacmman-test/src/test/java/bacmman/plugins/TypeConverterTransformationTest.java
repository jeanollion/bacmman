/*
 * Copyright (C) 2026 Jean Ollion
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
package bacmman.plugins;

import bacmman.configuration.parameters.ChoiceParameter;
import bacmman.configuration.parameters.ConditionalParameter;
import bacmman.image.*;
import bacmman.plugins.plugins.transformations.TypeConverter;
import org.junit.Test;

import static org.junit.Assert.*;

public class TypeConverterTransformationTest {

    private static ConditionalParameter<String> cond(TypeConverter tc) {
        return (ConditionalParameter<String>) tc.getParameters()[0];
    }
    private static TypeConverter converter(TypeConverter.METHOD method) {
        TypeConverter tc = new TypeConverter();
        ((ChoiceParameter) cond(tc).getActionableParameter()).setSelectedItem(method.toString());
        return tc;
    }
    private static ImageFloat floatImage() {
        ImageFloat im = new ImageFloat("f", 4, 3, 2);
        int i = 0;
        for (int z = 0; z < 2; ++z) for (int xy = 0; xy < 12; ++xy) im.setPixel(xy, z, -12.5 + 37.3 * (i++));
        return im;
    }

    @Test
    public void testDefaultIsFloat16Scale() {
        TypeConverter tc = new TypeConverter();
        assertEquals(TypeConverter.METHOD.FLOAT16_SCALE.toString(), ((ChoiceParameter) cond(tc).getActionableParameter()).getSelectedItem());
        ImageFloat source = floatImage();
        Image res = tc.applyTransformation(0, 0, source);
        assertTrue("float images are converted to ImageFloat16Scale", res instanceof ImageFloat16Scale);
        double[] mm = source.getMinAndMax(null);
        double tol = (mm[1] - mm[0]) / 65535 / 2 + 1e-9; // half a quantization step
        for (int z = 0; z < source.sizeZ(); ++z) for (int xy = 0; xy < source.sizeXY(); ++xy) assertEquals(source.getPixel(xy, z), res.getPixel(xy, z), tol);
        assertEquals("min is exactly representable (offset)", mm[0], res.getMinAndMax(null)[0], 1e-9);
        // 64-bit floating point images are converted too
        ImageDouble d = new ImageDouble("d", 3, 1, 1);
        d.setPixel(0, 0, 0, 1.5); d.setPixel(1, 0, 0, -2.25); d.setPixel(2, 0, 0, 1000);
        assertTrue(tc.applyTransformation(0, 0, d) instanceof ImageFloat16Scale);
    }

    @Test
    public void testFloat16MethodsLeaveIntegerAndLowPrecisionImagesUnchanged() {
        for (TypeConverter.METHOD m : new TypeConverter.METHOD[]{TypeConverter.METHOD.FLOAT16_SCALE, TypeConverter.METHOD.HALF_FLOAT}) {
            TypeConverter tc = converter(m);
            Image[] unchanged = new Image[]{new ImageByte("b", 2, 2, 1), new ImageShort("s", 2, 2, 1), new ImageInt("i", 2, 2, 1),
                    new ImageFloat16("h", 2, 2, 1), new ImageFloat16Scale("hs", 2, 2, 1, 10, -1), new ImageFloatU8Scale("u8", 2, 2, 1, 2)};
            for (Image im : unchanged) assertSame(m + " must not modify " + im.getClass().getSimpleName(), im, tc.applyTransformation(0, 0, im));
        }
    }

    @Test
    public void testHalfFloat() {
        Image res = converter(TypeConverter.METHOD.HALF_FLOAT).applyTransformation(0, 0, floatImage());
        assertTrue(res instanceof ImageFloat16);
        ImageFloat source = floatImage();
        for (int xy = 0; xy < source.sizeXY(); ++xy) assertEquals(source.getPixel(xy, 0), res.getPixel(xy, 0), Math.abs(source.getPixel(xy, 0)) * 1e-3);
    }

    @Test
    public void testLimitTo16RoundsOnce() {
        ImageFloat source = new ImageFloat("f", 3, 1, 1);
        source.setPixel(0, 0, 0, 2.2); source.setPixel(1, 0, 0, 2.6); source.setPixel(2, 0, 0, 70000);
        Image res = converter(TypeConverter.METHOD.LIMIT_TO_16).applyTransformation(0, 0, source);
        assertTrue(res instanceof ImageShort);
        assertEquals("2.2 rounds to 2 (no double rounding)", 2, res.getPixel(0, 0, 0), 0);
        assertEquals("2.6 rounds to 3", 3, res.getPixel(1, 0, 0), 0);
        assertEquals("saturation", 65535, res.getPixel(2, 0, 0), 0);
    }

    @Test
    public void testEachMethodHasAHint() {
        ChoiceParameter method = (ChoiceParameter) cond(new TypeConverter()).getActionableParameter();
        for (String m : method.getChoiceList()) {
            String hint = method.getChoiceHint(m);
            assertNotNull(m + " has a hint", hint);
            assertFalse(m + " hint not empty", hint.trim().isEmpty());
        }
        assertEquals("hints are kept by duplicate", method.getChoiceHint(TypeConverter.METHOD.HALF_FLOAT.toString()), method.duplicate().getChoiceHint(TypeConverter.METHOD.HALF_FLOAT.toString()));
        assertNull("no hint by default", new ChoiceParameter("c", new String[]{"a"}, "a", false).getChoiceHint("a"));
    }

    @Test
    public void testExistingConfigurationKeepsItsMethod() {
        TypeConverter old = converter(TypeConverter.METHOD.LIMIT_TO_16);
        Object json = cond(old).toJSONEntry();
        TypeConverter loaded = new TypeConverter();
        cond(loaded).initFromJSONEntry(json);
        assertEquals(TypeConverter.METHOD.LIMIT_TO_16.toString(), ((ChoiceParameter) cond(loaded).getActionableParameter()).getSelectedItem());
    }
}
