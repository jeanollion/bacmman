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
package bacmman.image.io;

import bacmman.image.*;
import bacmman.image.wrappers.IJImageWrapper;
import ij.ImagePlus;
import ij.ImageStack;
import ij.io.FileInfo;
import ij.io.FileSaver;
import ij.io.TiffEncoder;
import ij.measure.Calibration;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.logging.Level;
import java.util.logging.Logger;
import loci.common.DataTools;
import loci.formats.FormatException;
import loci.formats.FormatTools;
import loci.formats.IFormatWriter;
import loci.formats.MetadataTools;
import loci.formats.meta.IMetadata;
import loci.formats.tiff.IFD;
import loci.formats.tiff.TiffCompression;
import loci.formats.tiff.TiffRational;
import loci.formats.tiff.TiffSaver;
import ome.units.UNITS;
import ome.units.quantity.Length;
import org.slf4j.LoggerFactory;

/**
 *
 * @author Jean Ollion
 */
public class ImageWriter {
    private final static org.slf4j.Logger logger = LoggerFactory.getLogger(Image.class);
    public static ImageFormat defExtension = ImageFormat.OMETIF;
    /**
     * Marker written as an extra line of the ImageJ description of TIFF files written from an
     * {@link ImageFloat16Scale}: the file stores the raw unsigned 16-bit values (not the float values) and
     * the affine encoding (value = offset + raw/scale) as an ImageJ calibration (STRAIGHT_LINE, c0 = offset,
     * c1 = 1/scale). Readers that find this marker return an ImageFloat16Scale; ImageJ ignores unknown keys.
     */
    public static final String FLOAT16_SCALE_ENCODING_MARKER = "bacmman_encoding=ImageFloat16Scale";

    /**
     * Marker written as an extra line of the ImageJ description of TIFF files written from an
     * {@link ImageFloat16}: the file is a standard half-float TIFF (BitsPerSample 16, SampleFormat 3) storing the
     * raw IEEE-754 half bits. Readers that find this marker know the file was written by BACMMAN; ImageJ ignores
     * unknown keys (and refuses 16-bit float TIFFs anyway, see {@link ImageReaderFile#openHalfFloatTif}).
     */
    public static final String FLOAT16_ENCODING_MARKER = "bacmman_encoding=ImageFloat16";
    
    public static void writeToFile(Image image, String fullPath, ImageFormat extension) {
        File f= new File(fullPath);
        
        String path  = f.getParent();
        String imageTitle = f.getName();
        int extIdx = imageTitle.indexOf(".");
        if (extIdx>0) {
            imageTitle = f.getName().substring(0, extIdx);
            ImageFormat e=ImageFormat.getExtension(f.getName().substring(extIdx));
            if (e!=null) extension = e;
        } else if (extension==null) extension = defExtension;
        writeToFile(image, path, imageTitle, extension);
    }
    
    /**
     * 
     * @param image image that will be written
     * @param path path of the folder
     * @param fileName without the extension
     * @param extension defines the output format
     */
    public static void writeToFile(Image image, String path, String fileName, ImageFormat extension) {
        if (fileName==null) fileName=image.getName();
        new File(path).mkdirs();
        File f = Paths.get(path, fileName+extension.getExtension()).toFile();
        if (extension.equals(ImageFormat.TIF) && image instanceof ImageFloat16Scale) {
            writeCalibratedTiff((ImageFloat16Scale) image, f.toString()); // keep the raw values and the encoding, do not cast to float
            return;
        }
        if (extension.equals(ImageFormat.TIF) && image instanceof ImageFloat16) {
            writeHalfFloatTiff((ImageFloat16) image, f.toString()); // standard half-float TIFF: keep the raw IEEE half bits, do not cast to float
            return;
        }
        image = TypeConverter.castToIJ1ImageType(image);
        if (image instanceof ImageFloat && extension.equals(ImageFormat.PNG)) throw new IllegalArgumentException("Float image cannot be written as PNG");
        String fullPath = f.toString();
        if (f.exists()) f.delete();
        if (extension.equals(ImageFormat.TIF)) writeToFileTIF(image, fullPath);
        else writeToFileBioFormat(image, fullPath);
    }

    /**
     * Writes an {@link ImageFloat16Scale} as an uncompressed ImageJ 16-bit TIFF (written by ImageJ's {@link TiffEncoder},
     * planes stored contiguously) carrying the raw unsigned values and the affine encoding (value = offset + raw/scale) as an ImageJ
     * calibration: the ImageJ description is generated by {@link FileSaver#getDescriptionString()} from an ImagePlus built
     * on the raw data with a {@link Calibration} (STRAIGHT_LINE, c0 = offset, c1 = 1/scale, written with full double
     * precision), plus pixel size (XResolution/YResolution = 1/pixel size, unit um) and an extra
     * {@link #FLOAT16_SCALE_ENCODING_MARKER} line. ImageJ and other ImageJ-compatible readers open the file as a
     * calibrated 16-bit image; BACMMAN reads it back as an ImageFloat16Scale (see {@link ImageReaderFile#openIJTif}).
     */
    private static void writeCalibratedTiff(ImageFloat16Scale image, String fullPath) {
        Calibration cal = new Calibration();
        if (image.getScaleXY() != 0) {
            cal.pixelWidth = image.getScaleXY();
            cal.pixelHeight = image.getScaleXY();
            cal.setUnit("um");
        }
        if (image.getScaleZ() != 0) cal.pixelDepth = image.getScaleZ();
        cal.setFunction(Calibration.STRAIGHT_LINE, new double[]{image.getValueOffset(), 1.0/image.getScale()}, "Gray Value");
        ImagePlus imp = rawImagePlus(image, cal);
        FileInfo fi = imp.getFileInfo();
        String description = new FileSaver(imp).getDescriptionString();
        fi.description = description.substring(0, description.length()-1) + FLOAT16_SCALE_ENCODING_MARKER + "\n\0"; // before the trailing NUL
        File f = new File(fullPath);
        if (f.exists()) f.delete(); // LocalTIFImageDAO creates the path as an (empty) directory
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(fullPath))) {
            new TiffEncoder(fi).write(out); // uncompressed, planes stored contiguously (ImageJ reads an ImageJ stack as contiguous planes): decoding a Deflate strip costs ~7x a plain read, and partial reads need direct pixel access
        } catch (IOException ex) {
            logger.error("error writing TIF: {}", fullPath, ex);
        }
    }

    /**
     * Writes an {@link ImageFloat16} as a standard half-float TIFF: BitsPerSample 16, SampleFormat 3 (IEEE floating
     * point), one Deflate-compressed strip per z plane, no predictor, little endian, the raw IEEE-754 half bits as-is
     * (no cast to float), pixel size in XResolution/YResolution and an ImageJ-style description (images/slices/unit/
     * spacing, without value calibration) plus a {@link #FLOAT16_ENCODING_MARKER} line. Bio-Formats and other
     * standard readers open the file as a float image; ImageJ's TIF reader refuses 16-bit float TIFFs, so BACMMAN
     * reads these files with {@link ImageReaderFile#openHalfFloatTif} instead of the ImageJ Opener.
     */
    private static void writeHalfFloatTiff(ImageFloat16 image, String fullPath) {
        Calibration cal = new Calibration();
        if (image.getScaleXY() != 0) {
            cal.pixelWidth = image.getScaleXY();
            cal.pixelHeight = image.getScaleXY();
            cal.setUnit("um");
        }
        if (image.getScaleZ() != 0) cal.pixelDepth = image.getScaleZ();
        // no value calibration (the stored bits are the values)
        writePlanesTiff(fullPath, image.sizeX(), image.sizeY(), image.getPixelArray(), imageJDescription(image, cal) + FLOAT16_ENCODING_MARKER + "\n", image.getScaleXY(), 3);
    }

    /**
     * ImageJ description of an image stored as 16-bit planes: an ImagePlus is built on the raw data with the given
     * calibration so that {@link FileSaver#getDescriptionString()} writes the description the ImageJ way
     * (images/slices, unit, spacing, and cf/c0/c1/vunit if a value function is set). The trailing NUL character
     * (Bio-Formats adds its own) is removed so that a marker can be appended.
     */
    private static String imageJDescription(Image image, Calibration cal) {
        String description = new FileSaver(rawImagePlus(image, cal)).getDescriptionString();
        return description.substring(0, description.length()-1);
    }

    /** ImagePlus on the raw 16-bit planes of the image (no copy) with the given calibration */
    private static ImagePlus rawImagePlus(Image image, Calibration cal) {
        int sizeX = image.sizeX(), sizeY = image.sizeY(), sizeZ = image.sizeZ();
        short[][] pixels = (short[][]) image.getPixelArray();
        ImageStack stack = new ImageStack(sizeX, sizeY, sizeZ);
        for (int z = 0; z < sizeZ; ++z) stack.setPixels(pixels[z], z + 1);
        ImagePlus imp = new ImagePlus(image.getName(), stack);
        imp.setCalibration(cal);
        return imp;
    }

    /**
     * Writes 16-bit planes as a TIFF (one IFD per z plane, one strip per plane, no predictor, little endian),
     * Deflate-compressed, with the given description and resolution.
     * @param pixelSizeXY pixel size in um written in XResolution/YResolution (= 1/pixel size), 0 to skip
     * @param sampleFormat TIFF SampleFormat tag value: 1 (integer, default) or 3 (IEEE floating point, half float).
     *        It must be set explicitly because {@link TiffSaver#makeValidIFD} derives it from the pixel type passed
     *        to writeImage, which here is UINT16 (2 bytes per sample, the raw half bits).
     */
    private static void writePlanesTiff(String fullPath, int sizeX, int sizeY, short[][] pixels, String description, double pixelSizeXY, int sampleFormat) {
        int sizeZ = pixels.length;
        boolean littleEndian = true;
        TiffSaver saver = null;
        try {
            File f = new File(fullPath);
            if (f.exists()) f.delete();
            saver = new TiffSaver(fullPath);
            saver.setLittleEndian(littleEndian);
            saver.setWritingSequentially(true);
            saver.writeHeader();
            for (int z = 0; z < sizeZ; ++z) {
                saver.getStream().seek(saver.getStream().length()); // after writeImage the pointer is left inside the file: always write the IFD at the end (as TiffWriter.prepareToWriteImage does)
                IFD ifd = new IFD();
                ifd.put(IFD.LITTLE_ENDIAN, littleEndian);
                ifd.put(IFD.BIG_TIFF, false);
                ifd.put(IFD.IMAGE_WIDTH, (long) sizeX);
                ifd.put(IFD.IMAGE_LENGTH, (long) sizeY);
                ifd.put(IFD.COMPRESSION, TiffCompression.DEFLATE.getCode());
                ifd.put(IFD.ROWS_PER_STRIP, new long[]{sizeY});
                ifd.put(IFD.IMAGE_DESCRIPTION, description);
                if (sampleFormat != 1) ifd.put(IFD.SAMPLE_FORMAT, sampleFormat); // kept by TiffSaver.makeValidIFD (it only sets SampleFormat for float pixel types)
                if (pixelSizeXY != 0) { // XResolution = 1/pixel size, as ImageJ's TiffEncoder does
                    double xscale = 1.0 / pixelSizeXY;
                    long scale = 1000000L;
                    if (xscale * scale > Integer.MAX_VALUE) scale = (long) (Integer.MAX_VALUE / xscale);
                    ifd.put(IFD.X_RESOLUTION, new TiffRational((long) (xscale * scale), scale));
                    ifd.put(IFD.Y_RESOLUTION, new TiffRational((long) (xscale * scale), scale));
                    ifd.put(IFD.RESOLUTION_UNIT, 1);
                }
                saver.writeImage(DataTools.shortsToBytes(pixels[z], littleEndian), ifd, z, FormatTools.UINT16, z == sizeZ - 1);
            }
        } catch (IOException | FormatException ex) {
            logger.error("error writing TIF: {}", fullPath, ex);
        } finally {
            if (saver != null) try {
                saver.close();
            } catch (IOException ex) {
                logger.debug("error closing TiffSaver", ex);
            }
        }
    }
    /**
     * 
     * @param imageTC matrix of images (type float, short or byte only). First dimension = times, second dimension = channels. Each time must have the same number of channels
     * @param folderPath path of the folder file to be written to;
     * @param fileName name of the file without the extension
     * @param extension the extension of the file that must be compatible with multiple slices, timepoints and channels images. 
     */
    public static void writeToFile(String folderPath, String fileName, ImageFormat extension, Image[][]... imageTC) {
        //if (!extension.getSupportMultipleTimeAndChannel() && imageTC.length>1 || imageTC[0].length>1) throw new IllegalArgumentException("the format does not support multiple time points and channels");
        if (extension.equals(ImageFormat.TIF)) { // write as IJ tif
            if (imageTC.length>1) throw new IllegalArgumentException("TIF do not support series");
            writeToFileTIF(imageTC[0], 0, Paths.get(folderPath,fileName+".tif").toString());
            return;
        }
        try {
            logger.debug("write images series: #{}",imageTC.length);
            for (int s = 0; s<imageTC.length; ++s) {
                if (Arrays.stream(imageTC[s]).mapToInt(mx -> mx.length).distinct().count()>1) throw new IllegalArgumentException("at least 2 times points have different channel number");
                logger.debug("ImageWriter: serie #:"+s+ " time points: "+imageTC[s].length+ " channels: "+imageTC[s][0].length);
            }
            String fullPath = Paths.get(folderPath, fileName+extension).toString();
            IFormatWriter writer = new loci.formats.ImageWriter();
            writer.setMetadataRetrieve(generateMetadata(imageTC));
            new File(folderPath).mkdirs();
            writer.setId(fullPath);
            logger.debug("writing file:"+fullPath);
            logger.debug("image count: "+writer.getMetadataRetrieve().getImageCount());
            logger.debug("color model==null? "+(writer.getColorModel()==null));
            logger.debug("compression "+writer.getCompression());
            boolean littleEndian = !writer.getMetadataRetrieve().getPixelsBinDataBigEndian(0, 0);
            logger.debug("little endian: {}", littleEndian);
            for (int series = 0; series<imageTC.length; ++series) {
                logger.debug("setting series...");
                writer.setSeries(series);
                int i = 0;
                for (int t = 0; t<imageTC[series].length; t++){
                    for (int c = 0; c<imageTC[series][t].length; c++) {
                        logger.debug("save image: time: {} channel: {}", t, c);
                        Image curIm = imageTC[series][t][c];
                        for (int z = 0; z<curIm.sizeZ(); z++) {
                            writer.saveBytes(i++, getBytePlane(curIm, z, littleEndian));

                        }
                    }
                }
            }
            writer.close();
        } catch (FormatException ex) {
            Logger.getLogger(ImageWriter.class.getName()).log(Level.SEVERE, null, ex);
        } catch (IOException ex) {
            Logger.getLogger(ImageWriter.class.getName()).log(Level.SEVERE, null, ex);
        }
    }
    
    private static void writeToFileBioFormat(Image image, String fullPath) {
        try {
            IFormatWriter writer = new loci.formats.ImageWriter();
            writer.setMetadataRetrieve(generateMetadata(image, 1, 1));
            writer.setId(fullPath);
            logger.trace("writing file: {}, image count: {}, color model null ? {}, compression: {}, format: {}", fullPath, writer.getMetadataRetrieve().getImageCount(), (writer.getColorModel()==null), writer.getCompression(), writer.getFormat());
            boolean littleEndian = !writer.getMetadataRetrieve().getPixelsBinDataBigEndian(0, 0);
            writer.setSeries(0);
            int i=0;
            for (int z = 0; z<image.sizeZ(); z++) {
                writer.saveBytes(i++, getBytePlane(image, z, littleEndian));
            }
            writer.close();
        } catch (FormatException ex) {
            Logger.getLogger(ImageWriter.class.getName()).log(Level.SEVERE, null, ex);
        } catch (IOException ex) {
            Logger.getLogger(ImageWriter.class.getName()).log(Level.SEVERE, null, ex);
        }
    }
    
    /**
     * True for floating point images whose primitive array does not hold their values: ImageFloat16 (raw IEEE
     * half bits in short[][]), ImageFloat16Scale / ImageFloat8Scale / ImageFloatU8Scale (raw values with a
     * scale/offset). A single Bio-Formats series has one pixel type and no per-image scale/offset, so these
     * images must be written as float32 with their decoded values.
     */
    private static boolean isLowPrecisionFloat(Image image) {
        return image.floatingPoint() && !(image instanceof ImageFloat) && !(image instanceof ImageDouble);
    }

    private static byte[] getBytePlane(Image image, int z, boolean littleEndian) {
        if (isLowPrecisionFloat(image)) {
            float[] plane = new float[image.sizeXY()];
            for (int i = 0; i < plane.length; ++i) plane[i] = (float) image.getPixel(i, z);
            return DataTools.floatsToBytes(plane, littleEndian);
        }
        if (image instanceof PrimitiveType.ByteType) {
            return ((PrimitiveType.ByteType)image).getPixelArray()[z];
        } else if (image instanceof PrimitiveType.ShortType) {
            return DataTools.shortsToBytes(((PrimitiveType.ShortType)image).getPixelArray()[z], littleEndian);
        } else if (image instanceof PrimitiveType.FloatType) {
            return DataTools.floatsToBytes( ((PrimitiveType.FloatType)image).getPixelArray()[z], littleEndian);
        } else if (image instanceof PrimitiveType.DoubleType) {
            return DataTools.doublesToBytes( ((PrimitiveType.DoubleType)image).getPixelArray()[z], littleEndian);
        } else if (image instanceof PrimitiveType.IntType) {
            return DataTools.intsToBytes( ((PrimitiveType.IntType)image).getPixelArray()[z], littleEndian);
        } else return null;
    }
    
    public static IMetadata generateMetadata(Image image, int channelNumber, int timePointNumber) {
        IMetadata meta = MetadataTools.createOMEXMLMetadata();
        String pixelType;
        if (image instanceof ImageByte) pixelType=FormatTools.getPixelTypeString(FormatTools.UINT8);
        else if (image instanceof ImageShort) pixelType=FormatTools.getPixelTypeString(FormatTools.UINT16);
        else if (image instanceof ImageFloat || isLowPrecisionFloat(image)) pixelType=FormatTools.getPixelTypeString(FormatTools.FLOAT); //UINT32? (low precision floats: written as float32 with decoded values)
        else throw new IllegalArgumentException("Image should be of type byte, short or float");
        
        MetadataTools.populateMetadata(meta, 0, null, false, "XYZCT", pixelType, image.sizeX(), image.sizeY(), image.sizeZ(), channelNumber, timePointNumber, 1);
        //System.out.println("NTimes:"+timePointNumber+" NChannel:"+channelNumber);
        meta.setPixelsPhysicalSizeX(new Length(image.getScaleXY(), UNITS.MICROMETRE), 0);
        meta.setPixelsPhysicalSizeY(new Length(image.getScaleXY(), UNITS.MICROMETRE), 0);
        meta.setPixelsPhysicalSizeZ(new Length(image.getScaleZ(), UNITS.MICROMETRE), 0);

        if (meta.getPixelsBinDataCount(0) == 0 || meta.getPixelsBinDataBigEndian(0, 0) == null) {
            meta.setPixelsBinDataBigEndian(Boolean.TRUE, 0, 0);
        }

        return meta;
    }
    
    public static IMetadata generateMetadata(Image[][][] imageSTC) {
        IMetadata meta = MetadataTools.createOMEXMLMetadata();
        String pixelType;
        for (int series = 0; series < imageSTC.length; ++series) {
            if (imageSTC[series][0][0] instanceof ImageByte) pixelType=FormatTools.getPixelTypeString(FormatTools.UINT8);
            else if (imageSTC[series][0][0] instanceof ImageShort) pixelType=FormatTools.getPixelTypeString(FormatTools.UINT16);
            else if (imageSTC[series][0][0] instanceof ImageFloat || isLowPrecisionFloat(imageSTC[series][0][0])) pixelType=FormatTools.getPixelTypeString(FormatTools.FLOAT); //UINT32? (low precision floats: written as float32 with decoded values)
            else throw new IllegalArgumentException("Image should be of type byte, short or float");

            MetadataTools.populateMetadata(meta, series, null, false, "XYZCT", pixelType, imageSTC[series][0][0].sizeX(), imageSTC[series][0][0].sizeY(), imageSTC[series][0][0].sizeZ(), imageSTC[series][0].length, imageSTC[series].length, 1);
            //System.out.println("NTimes:"+timePointNumber+" NChannel:"+channelNumber);
            meta.setPixelsPhysicalSizeX(new Length(imageSTC[series][0][0].getScaleXY(), UNITS.MICROMETRE), 0);
            meta.setPixelsPhysicalSizeY(new Length(imageSTC[series][0][0].getScaleXY(), UNITS.MICROMETRE), 0);
            meta.setPixelsPhysicalSizeZ(new Length(imageSTC[series][0][0].getScaleZ(), UNITS.MICROMETRE), 0);
            if (meta.getPixelsBinDataCount(0) == 0 || meta.getPixelsBinDataBigEndian(0, 0) == null) {
                meta.setPixelsBinDataBigEndian(Boolean.TRUE, 0, 0);
            }

        }
        return meta;
    }
    public static void writeToFileTIF(Image[][] imageTC, double frameInterval, String fullPath) {
        ImagePlus img = IJImageWrapper.getImagePlus(imageTC, frameInterval);
        //System.out.println("image cal: x:"+img.getCalibration().pixelWidth+ " z:"+img.getCalibration().pixelDepth);
        FileInfo fi = img.getFileInfo();
        fi.info = img.getInfoProperty();
        FileSaver fs = new FileSaver(img);
        fi.description = fs.getDescriptionString();
        fi.sliceLabels = img.getStack().getSliceLabels();
        //System.out.println("fi image cal: x:"+fi.pixelWidth+ " z:"+fi.pixelDepth+ " nimages:"+fi.nImages);
        TiffEncoder te = new TiffEncoder(fi);
        try {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(fullPath)));
            te.write(out);
            out.close();
        } catch (IOException ex) {
            logger.debug("Error writing ij tif", ex);
        }
    }
    private static void writeToFileTIF(Image image, String fullPath) {
        ImagePlus img = IJImageWrapper.getImagePlus(image);
        //System.out.println("image cal: x:"+img.getCalibration().pixelWidth+ " z:"+img.getCalibration().pixelDepth);
        FileInfo fi = img.getFileInfo();
        fi.info = img.getInfoProperty();
        FileSaver fs = new FileSaver(img);
        fi.description = fs.getDescriptionString();
        fi.sliceLabels = img.getStack().getSliceLabels();
        //System.out.println("fi image cal: x:"+fi.pixelWidth+ " z:"+fi.pixelDepth+ " nimages:"+fi.nImages);
        TiffEncoder te = new TiffEncoder(fi);
        try {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(fullPath)));
            te.write(out);
            out.close();
        } catch (FileNotFoundException ex) {
            logger.debug("error writing", ex);
        } catch (IOException ex) {
            logger.debug("error writing", ex);
        }
        
    }
    /*
    public static IMetadata generateMetadata2(Image image) {
        ServiceFactory factory;
        IMetadata meta=null;
        try {
            factory = new ServiceFactory();
            OMEXMLService service = factory.getInstance(OMEXMLService.class);
            try {
                meta = service.createOMEXMLMetadata();
                meta.createRoot();
                meta.setImageID("Image:0", 0);
                meta.setPixelsID("Pixels:0", 0);
                if (meta.getPixelsBinDataCount(0) == 0 || meta.getPixelsBinDataBigEndian(0, 0) == null) {
                    meta.setPixelsBinDataBigEndian(Boolean.FALSE, 0, 0);
                }
                //meta.setPixelsBinDataBigEndian(Boolean.TRUE,0,0);
                meta.setPixelsDimensionOrder(DimensionOrder.XYZCT,0);
                if (image instanceof ImageByte) meta.setPixelsType(PixelType.UINT8,0);
                else if (image instanceof ImageShort) meta.setPixelsType(PixelType.UINT16,0);
                else if (image instanceof ImageFloat) meta.setPixelsType(PixelType.FLOAT,0); //UINT32?
                meta.setPixelsSizeX(new PositiveInteger(image.getSizeX()), 0);
                meta.setPixelsSizeY(new PositiveInteger(image.getSizeY()), 0);
                meta.setPixelsSizeZ(new PositiveInteger(image.getSizeZ()), 0);
                meta.setPixelsSizeT(new PositiveInteger(1), 0);
                meta.setPixelsSizeC(new PositiveInteger(1), 0);     
                meta.setChannelID("Channel:0:" + 0, 0, 0);
                meta.setChannelSamplesPerPixel(new PositiveInteger(1),0,0);
                meta.setPixelsPhysicalSizeX(new Length(image.getScaleXY(), UNITS.MICROM), 0);
                meta.setPixelsPhysicalSizeY(new Length(image.getScaleXY(), UNITS.MICROM), 0);
                meta.setPixelsPhysicalSizeZ(new Length(image.getScaleZ(), UNITS.MICROM), 0);
            } catch (ServiceException ex) {
                Logger.getLogger(ImageWriter.class.getName()).log(Level.SEVERE, null, ex);
            }
        } catch (DependencyException ex) {
            Logger.getLogger(ImageWriter.class.getName()).log(Level.SEVERE, null, ex);
        }
        return meta;
    }*/
}
