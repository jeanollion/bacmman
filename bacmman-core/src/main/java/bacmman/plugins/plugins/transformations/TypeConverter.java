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
package bacmman.plugins.plugins.transformations;

import bacmman.configuration.parameters.*;
import bacmman.configuration.parameters.ConditionalParameter;
import bacmman.image.*;
import bacmman.plugins.MultichannelTransformation;
import bacmman.plugins.Hint;
import bacmman.processing.ImageOperations;
import bacmman.utils.Utils;

/**
 *
 * @author Jean Ollion
 */
public class TypeConverter implements MultichannelTransformation, Hint {

    public enum METHOD {
        FLOAT16_SCALE("Default. 32-bit and 64-bit floating point images are converted to 16 bits with a linear scale and an offset computed for each image: the range [min, max] of the image is mapped to 65536 levels, so the precision is (max-min)/65535 and min and max are exactly preserved. Halves storage and memory compared to 32-bit floats. Images are saved as 16-bit TIFF with an ImageJ calibration, so ImageJ/Fiji display the original values. 8-bit, 16-bit and 32-bit integer images, and images already stored with 16-bit or 8-bit floating point types, are not modified"),
        HALF_FLOAT("32-bit and 64-bit floating point images are converted to IEEE half-precision floats (16 bits): relative precision ~0.05%, range \u00b165504, values beyond are saturated. Precision is relative to the value (unlike FLOAT16_SCALE whose precision is uniform over the range of the image). Halves storage and memory compared to 32-bit floats. Images are saved as standard 16-bit floating point TIFF (Deflate compressed), readable by Python (tifffile/numpy) and by Fiji through the Bio-Formats importer, but NOT by the plain ImageJ opener. 8-bit, 16-bit and 32-bit integer images, and images already stored with 16-bit or 8-bit floating point types, are not modified"),
        LIMIT_TO_16("Floating point and 32-bit integer images are converted to 16-bit integers: values are multiplied by <em>Scale</em>, then <em>Add value</em> is added, then they are rounded to the nearest integer and saturated to [0; 65535]. 8-bit and 16-bit images are not modified"),
        LIMIT_TO_8("Images with more than 8 bits (16-bit, 32-bit integer and floating point images) are converted to 8-bit integers: values are rounded to the nearest integer and saturated to [0; 255]. 8-bit images are not modified"),
        FLOAT("All images are converted to 32-bit floating point (no loss of precision, except for 32-bit integers and 64-bit floats beyond float precision)");
        public final String hint;
        METHOD(String hint) {this.hint = hint;}
    }
    ChoiceParameter method = new ChoiceParameter("Method", Utils.toStringArray(METHOD.values()), METHOD.FLOAT16_SCALE.toString(), false)
            .setChoiceHints(m -> METHOD.valueOf(m).hint)
            .setEmphasized(true).setHint("Target type of the conversion. Hover over each method in the menu for details:<ul>" +
            "<li><b>"+METHOD.FLOAT16_SCALE+"</b> (default): floating point images \u2192 16 bits with a per-image linear scale and offset (saved as calibrated 16-bit TIFF)</li>" +
            "<li><b>"+METHOD.HALF_FLOAT+"</b>: floating point images \u2192 IEEE half-precision floats (saved as 16-bit float TIFF)</li>" +
            "<li><b>"+METHOD.LIMIT_TO_16+"</b>: floating point and 32-bit images \u2192 16-bit integers (scale, add, round, saturate)</li>" +
            "<li><b>"+METHOD.LIMIT_TO_8+"</b>: images with more than 8 bits \u2192 8-bit integers (round, saturate)</li>" +
            "<li><b>"+METHOD.FLOAT+"</b>: all images \u2192 32-bit floats</li></ul>");
    NumberParameter constantValue = new BoundedNumberParameter("Add value", 1, 0, 0, Short.MAX_VALUE).setHint("Value added to all pixels after multiplication by <em>Scale</em> and before rounding. Use it to shift negative values into the range [0; 65535] of 16-bit integers, which would otherwise be saturated to 0. No check is done to ensure that values stay within the 16-bit range: values outside are saturated");
    NumberParameter scale = new BoundedNumberParameter("Scale", 3, 1, 1, null).setHint("Factor by which all pixels are multiplied before <em>Add value</em> is added and before rounding to integers. Use it to keep decimals of floating point images: e.g. with a scale of 10, a precision of 0.1 is kept. No check is done to ensure that values stay within the 16-bit range: values outside are saturated");
    ConditionalParameter<String> cond = new ConditionalParameter<>(method).setActionParameters(METHOD.LIMIT_TO_16.toString(), constantValue, scale);
    Parameter[] parameters = new Parameter[]{cond};
    
    public TypeConverter() {
    }
    @Override
    public String getHintText() {
        return "Converts bit-depth of all images. <br />Some transformations such as rotations convert the images in 32-bit floats. This transformation allows for instance lowering the bit-depth in order to save memory. By default (FLOAT16_SCALE), only 32/64-bit floating point images are converted to 16-bit (linear scale + offset per image), which halves storage and memory compared to 32-bit floats; 8-bit and 16-bit images are left unchanged.";
    }

    @Override
    public OUTPUT_SELECTION_MODE getOutputChannelSelectionMode() {
        return OUTPUT_SELECTION_MODE.MULTIPLE_DEFAULT_ALL;
    }

    @Override
    public Image applyTransformation(int channelIdx, int timePoint, Image image) {
        switch(METHOD.valueOf(method.getSelectedItem())) {
            case LIMIT_TO_16:
            default: {
                if (image.floatingPoint() || image.byteCount()>2) {
                    Image output = new ImageShort(image.getName(), image);
                    ImageOperations.affineOpMulAdd(image, output, scale.getValue().doubleValue(), constantValue.getValue().doubleValue());
                    return output;
                } else return image;
            }
            case LIMIT_TO_8: {
                if (image.floatingPoint() || image.byteCount()>1) {
                    Image output = new ImageByte(image.getName(), image);
                    ImageOperations.affineOpMulAdd(image, output, scale.getValue().doubleValue(), constantValue.getValue().doubleValue());
                    return output;
                } else return image;
            }
            case FLOAT: {
                return bacmman.image.TypeConverter.toFloat(image, null, false);
            }
            case HALF_FLOAT: {
                if (isFullPrecisionFloat(image)) return bacmman.image.TypeConverter.toHalfFloat(image, null);
                else return image;
            }
            case FLOAT16_SCALE: {
                if (isFullPrecisionFloat(image)) return bacmman.image.TypeConverter.toFloat16(image, null);
                else return image;
            }
        }
    }

    /**
     * @return true for 32-bit or 64-bit floating point images (ImageFloat, ImageDouble): only those are converted by the 16-bit floating point methods.
     * Integer images (8, 16, 32 bits) and images already stored with lower precision floating point types are left unchanged
     */
    public static boolean isFullPrecisionFloat(Image image) {
        return image.floatingPoint() && image.byteCount() >= 4;
    }

    @Override
    public Parameter[] getParameters() {
        return parameters;
    }

}
