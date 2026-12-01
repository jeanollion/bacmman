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
package bacmman.ui.logger;

import bacmman.ui.PropertyUtils;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import bacmman.utils.Pair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 *
 * @author Jean Ollion
 */
public class ExperimentSearchUtils {
    private static final Logger logger = LoggerFactory.getLogger(ExperimentSearchUtils.class);

    public static Path getExistingConfigFile(Path dir) {
        Path res = dir.resolve("config.json");
        if (Files.exists(res)) return res;
        // legacy path
        res = dir.resolve(dir.getFileName() + "_config.json");
        if (Files.exists(res)) return res;
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().endsWith("_config.json")).findFirst().orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    public static void filter(List<String> list, String prefix) {
        Iterator<String> it = list.iterator();
        while(it.hasNext()) {
            if (!it.next().startsWith(prefix)) it.remove();
        }
    }

    public static String searchForLocalDir(String dbName) {
        String defPath = PropertyUtils.get(PropertyUtils.LOCAL_DATA_PATH);
        Path d = null;
        if (defPath!=null) d = searchLocalDirForDB(Paths.get(defPath), dbName);
        //logger.debug("searching db: {} in path: {}, res: {}", dbName, defPath, d );
        if (d==null) {
            for (String path : PropertyUtils.getStrings(PropertyUtils.LOCAL_DATA_PATH)) {
                if (path.equals(defPath)) continue;
                d = searchLocalDirForDB(Paths.get(path), dbName);
                //logger.debug("searching db: {} in path: {}, res: {}", dbName, path, d );
                if (d!=null) return d.toString();
            }
        } else return d.toString();
        return null;
    }

    public static Path searchLocalDirForDB(Path dir, String dbName) {
        Pair<Path, String> relpathAndName = convertRelPathToFilename(dir, dbName);
        dbName = relpathAndName.value;
        Path searchDir = relpathAndName.key == null ? dir : relpathAndName.key; // parent folder of the relative path, so that a dataset of same name located in another folder is not returned
        Path configDir = searchConfigDir(searchDir, dbName, 2);
        if (configDir!=null) return configDir;
        else if (relpathAndName.key == null) return searchConfigDir(dir.getParent(), dbName, 2);
        else return null;
    }

    /** Content of a directory, as needed by the dataset tree */
    private enum DirType {
        /** contains a configuration file */
        CONFIG,
        /** contains no configuration file, and at least one sub-directory */
        FOLDER,
        /** not a directory, not readable, or only contains files */
        OTHER
    }

    /**
     * Lists the sub-directories of {@param directory}, sorted by path. Each sub-directory is listed at most once, sub-directories are analyzed in parallel (costly on slow / remote drives).
     * Callbacks are called sequentially from the calling thread.
     * @param processConfigDir called on sub-directories that contain a configuration file
     * @param processSubDir called on sub-directories that contain no configuration file, and at least one sub-directory
     */
    public static void processDir(Path directory, Consumer<Path> processConfigDir, Consumer<Path> processSubDir) {
        List<Path> subs;
        try (Stream<Path> files = Files.list(directory)) {
            subs = files.sorted().collect(Collectors.toList());
        } catch (IOException | UncheckedIOException e) {
            return;
        }
        List<DirType> types = subs.parallelStream().map(ExperimentSearchUtils::getDirType).collect(Collectors.toList()); // order is preserved
        for (int i = 0; i<subs.size(); ++i) {
            switch (types.get(i)) {
                case CONFIG:
                    processConfigDir.accept(subs.get(i));
                    break;
                case FOLDER:
                    processSubDir.accept(subs.get(i));
                    break;
                default:
            }
        }
    }

    private static DirType getDirType(Path p) {
        if (!Files.isDirectory(p)) return DirType.OTHER;
        if (Files.isRegularFile(p.resolve("config.json"))) return DirType.CONFIG; // avoid listing datasets
        List<Path> withExtension = new ArrayList<>(); // most likely files: only tested if necessary
        List<Path> withoutExtension = new ArrayList<>(); // most likely directories
        try (Stream<Path> files = Files.list(p)) {
            for (Iterator<Path> it = files.iterator(); it.hasNext();) {
                Path f = it.next();
                String fn = f.getFileName().toString();
                if (isConfigFileName(fn) && Files.isRegularFile(f)) return DirType.CONFIG;
                (fn.lastIndexOf('.')>0 ? withExtension : withoutExtension).add(f);
            }
        } catch (IOException | UncheckedIOException e) {
            return DirType.OTHER;
        }
        boolean hasSubDir = withoutExtension.stream().anyMatch(Files::isDirectory) || withExtension.stream().anyMatch(Files::isDirectory);
        return hasSubDir ? DirType.FOLDER : DirType.OTHER;
    }

    private static boolean isConfigFileName(String fileName) {
        return fileName.equals("config.json") || fileName.endsWith("_config.json");
    }

    public static String removeLeadingSeparator(String path) {
        if (path==null) return path;
        String sep = FileSystems.getDefault().getSeparator();
        while (path.startsWith(sep)) path = path.substring(sep.length());
        if (path.isEmpty()) return null;
        return path;
    }

    private static Pair<Path, String> splitNameAndRelpath(String relPath) {
        relPath = removeLeadingSeparator(relPath);
        Path p = Paths.get(relPath);
        String fileName = p.getFileName().toString();
        Path path = p.getParent()==null? null: p.getParent();
        return new Pair<>(path, fileName);
    }

    protected static Pair<Path, String> convertRelPathToFilename(Path basePath, String relPath) {
        Pair<Path, String> split = splitNameAndRelpath(relPath);
        if (basePath==null) return split;
        if (split.key==null) {
            split.key = basePath;
            return split;
        }
        split.key = basePath.resolve(split.key);
        return split;
    }

    /**
     * Searches for a dataset by name. The name of a dataset is always the name of its folder, whatever the name of its configuration file (config.json or legacy: name_config.json)
     * @param path directory to search in
     * @param dirName name of the dataset
     * @param recLevels number of sub-directory levels to search in
     * @return the dataset folder or null if none was found
     */
    public static Path searchConfigDir(Path path, String dirName, int recLevels) {
        if (path==null || !Files.isDirectory(path)) return null;
        List<Path> candidates = Collections.singletonList(path);
        for (int level = 0; level<=recLevels && !candidates.isEmpty(); ++level) {
            List<Path> content = new ArrayList<>();
            for (Path cand : candidates) {
                try (Stream<Path> files = Files.list(cand)) {
                    files.forEach(content::add);
                } catch (IOException | UncheckedIOException e) {
                    // directory is not readable
                }
            }
            for (Path f : content) {
                if (f.getFileName().toString().equals(dirName) && isConfigDir(f)) return f;
            }
            if (level<recLevels) candidates = content.stream().filter(Files::isDirectory).collect(Collectors.toList());
        }
        return null;
    }

    public static boolean isConfigDir(Path p) {
        if (Files.isRegularFile(p.resolve("config.json"))) return true; // avoid listing the directory
        try (Stream<Path> files = Files.list(p)) { // file name is tested first: accessing attributes of each file is costly
            return files.anyMatch(f -> isConfigFileName(f.getFileName().toString()) && Files.isRegularFile(f));
        } catch (IOException | UncheckedIOException e) {
            return false;
        }
    }

}
