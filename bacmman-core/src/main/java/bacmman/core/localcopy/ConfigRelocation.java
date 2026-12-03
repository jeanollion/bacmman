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
package bacmman.core.localcopy;

import bacmman.configuration.experiment.Experiment;
import bacmman.configuration.experiment.Position;
import bacmman.configuration.parameters.ContainerParameter;
import bacmman.configuration.parameters.FileChooser;
import bacmman.data_structure.dao.PersistentMasterDAOImpl;
import bacmman.data_structure.image_container.MultipleImageContainer;
import bacmman.ui.logger.ExperimentSearchUtils;
import bacmman.utils.JSONUtils;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.ParseException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;

/**
 * Relocation of a dataset configuration to another dataset folder: paths of files used by the configuration (parameters selecting files, output folders, input images) are re-written so that they designate the intended files from the new folder.
 * Paths are stored relative to the dataset folder by the configuration, so that a configuration cannot simply be copied to another folder.
 */
public class ConfigRelocation {

    /**
     * @return configuration file of the dataset {@param datasetDir}, null if there is none
     */
    public static Path getConfigFile(Path datasetDir) {
        return ExperimentSearchUtils.getExistingConfigFile(datasetDir);
    }

    /**
     * Same format as datasets (see {@link PersistentMasterDAOImpl#readConfigurationFile(Path)})
     */
    public static JSONObject readConfig(Path configFile) throws IOException {
        String s = PersistentMasterDAOImpl.readConfigurationFile(configFile);
        if (s == null || s.trim().isEmpty()) throw new IOException("Empty or missing configuration file: " + configFile);
        try {
            return JSONUtils.parse(s.trim());
        } catch (ParseException e) {
            throw new IOException("Invalid configuration file: " + configFile + " (" + e + ")", e);
        }
    }

    /**
     * Same safe write as datasets (see {@link PersistentMasterDAOImpl#writeConfigurationFile(Path, String)})
     */
    public static void writeConfig(Path configFile, JSONObject config) throws IOException {
        PersistentMasterDAOImpl.writeConfigurationFile(configFile, config.toJSONString());
    }

    /**
     * @return configuration of the dataset located in {@param datasetDir}
     */
    public static Experiment load(JSONObject config, Path datasetDir) {
        Experiment xp = new Experiment(datasetDir.getFileName().toString()).setPath(datasetDir);
        xp.initFromJSONEntry(config);
        return xp;
    }

    /**
     * @return all parameters of the configuration that select files, including the output folders of the dataset
     */
    public static List<FileChooser> getFileParameters(Experiment xp) {
        List<FileChooser> res = new ArrayList<>();
        collect(xp, res);
        return res;
    }

    static void collect(ContainerParameter<?, ?> container, List<FileChooser> res) {
        for (Object o : container.getChildren()) {
            if (o instanceof FileChooser) res.add((FileChooser) o);
            else if (o instanceof ContainerParameter) collect((ContainerParameter<?, ?>) o, res);
        }
    }

    /**
     * Re-writes the configuration of a dataset located in {@param fromDir} so that it can be stored in {@param toDir}.
     * Positions are re-written from their JSON entry (and not through the configuration object), so that images of positions are never accessed.
     * @param fileMapping (parameter, absolute path selected by the parameter) -> new absolute path, null: same file
     * @param inputFolderMapping absolute folder of input images -> new absolute folder, null: same folder
     * @return the configuration for {@param toDir}
     */
    public static JSONObject relocate(JSONObject config, Path fromDir, Path toDir, BiFunction<FileChooser, String, String> fileMapping, UnaryOperator<String> inputFolderMapping) {
        Experiment xp = load(config, fromDir);
        // record absolute paths before the dataset folder changes
        Map<FileChooser, String[]> files = new LinkedHashMap<>();
        for (FileChooser fc : getFileParameters(xp)) files.put(fc, fc.getSelectedFilePath());
        List<Position> positions = new ArrayList<>(xp.getPositionParameter().getChildren());
        for (Position p : positions) {
            MultipleImageContainer images = p.getSourceImages();
            if (images != null && !images.fromOmero()) images.relocateInputFolders(inputFolderMapping);
        }
        xp.setPath(toDir);
        for (Map.Entry<FileChooser, String[]> e : files.entrySet()) {
            String[] paths = e.getValue();
            if (paths.length == 0) continue;
            String[] newPaths = new String[paths.length];
            for (int i = 0; i < paths.length; ++i) {
                String m = paths[i] == null ? null : fileMapping.apply(e.getKey(), paths[i]);
                newPaths[i] = m == null ? paths[i] : m;
            }
            e.getKey().setSelectedFilePath(newPaths); // stored relative to the new folder if the parameter uses relative paths
        }
        // positions
        JSONArray positionsJSON = new JSONArray();
        List oldPositions = config.get("positions") instanceof List ? (List) config.get("positions") : Collections.emptyList();
        for (int i = 0; i < positions.size(); ++i) {
            Position p = positions.get(i);
            JSONObject pj = new JSONObject();
            if (i < oldPositions.size() && oldPositions.get(i) instanceof Map) pj.putAll((Map) oldPositions.get(i));
            MultipleImageContainer images = p.getSourceImages();
            if (images != null) {
                images.setPath(toDir);
                pj.put("images", images.toJSONEntry());
            }
            pj.put("preProcessingChain", p.getPreProcessingChain().toJSONEntry());
            positionsJSON.add(pj);
        }
        xp.getPositionParameter().removeAllElements();
        JSONObject res = (JSONObject) xp.toJSONEntry();
        res.put("positions", positionsJSON);
        return res;
    }

    /**
     * @return (absolute) output directory of the configuration, or of the images if {@param images} is true. Default output directory if not set
     */
    public static Path getOutputDirectory(Experiment xp, boolean images) {
        // read from the parameters: getters of Experiment create the folders
        String out = getOutputParameter(xp, false).getFirstSelectedFilePath();
        Path outDir = out == null ? xp.getPath().resolve("Output") : Paths.get(out);
        if (images) {
            String im = getOutputParameter(xp, true).getFirstSelectedFilePath();
            if (im != null) outDir = Paths.get(im);
        }
        return outDir.toAbsolutePath().normalize();
    }

    public static final String OUTPUT_PARAMETER = "Output Path", OUTPUT_IMAGE_PARAMETER = "Output Image Path";

    /**
     * @return parameter of the output folder of the dataset (images: of the pre-processed images)
     */
    public static FileChooser getOutputParameter(Experiment xp, boolean images) {
        String name = images ? OUTPUT_IMAGE_PARAMETER : OUTPUT_PARAMETER;
        for (Object o : xp.getChildren()) if (o instanceof FileChooser && ((FileChooser) o).getName().equals(name)) return (FileChooser) o;
        throw new IllegalStateException("No parameter: " + name);
    }

    public static boolean isOutputParameter(FileChooser fc, boolean images) {
        return fc.getParent() instanceof Experiment && fc.getName().equals(images ? OUTPUT_IMAGE_PARAMETER : OUTPUT_PARAMETER);
    }

    /**
     * @return absolute paths of the input images of the configuration (files, or folders for images that are folders), Omero images excluded
     */
    public static List<String> getInputPaths(Experiment xp) {
        List<String> res = new ArrayList<>();
        for (Position p : xp.getPositionParameter().getChildren()) {
            MultipleImageContainer images = p.getSourceImages();
            if (images != null && !images.fromOmero()) res.addAll(images.getInputPaths());
        }
        return res;
    }
}
