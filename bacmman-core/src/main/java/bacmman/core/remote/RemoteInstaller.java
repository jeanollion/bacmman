package bacmman.core.remote;

import bacmman.configuration.parameters.ContainerParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.data_structure.dao.MasterDAO;
import bacmman.plugins.PluginFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Installs on a remote host the libraries of this application that are needed to run bacmman jobs on a dataset, so that they run with the same version:
 * <ul>
 *     <li><b>minimal set</b> ({@link #required}): bacmman core, the database module of the dataset (e.g. ObjectBox but not MapDB), the modules of the plugins of its configuration, and their dependencies. Dependencies are read from the Maven descriptors embedded in the jars ({@code META-INF/maven/.../pom.xml}): compile and runtime, non-optional dependencies, resolved to the jars of this application by artifact id. GUI modules and unrelated libraries (e.g. of a Fiji installation) are not installed</li>
 *     <li>jars are copied to {@code <work directory>/lib} of the host (rsync, incremental); the installation is cumulative: jars needed by another dataset (e.g. MapDB) are kept. A manifest on the host lists installed jars and sizes, so that missing or changed jars can be listed ({@link #diff}) and synchronized</li>
 *     <li>class directories (development builds) are copied to {@code lib-classes/<i>}</li>
 * </ul>
 * Native libraries are those of the jars: the platform of the host must be supported by them (e.g. linux).
 */
public class RemoteInstaller {
    static final Logger logger = LoggerFactory.getLogger(RemoteInstaller.class);
    public static final String LIB_DIR = "lib", CLASSES_DIR = "lib-classes", MANIFEST = "bacmman-install.txt";

    // ---------- local libraries ----------

    /**
     * Jars and class directories of this application
     */
    public static class LocalClasspath {
        public final Set<Path> jars = new TreeSet<>(), directories = new LinkedHashSet<>();

        public long size() {
            return jars.stream().mapToLong(RemoteInstaller::size).sum();
        }

        @Override
        public String toString() {
            return jars.size() + " jars (" + size() / (1024 * 1024) + " MB)" + (directories.isEmpty() ? "" : ", " + directories.size() + " class directories");
        }
    }

    static long size(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * @return all jars and class directories of this application: classpath, class loader, locations of the plugin classes, and for an ImageJ / Fiji installation all jars of its jars and plugins directories
     */
    public static LocalClasspath collect() {
        LocalClasspath res = new LocalClasspath();
        Set<Path> entries = new LinkedHashSet<>();
        String cp = System.getProperty("java.class.path");
        if (cp != null) for (String e : cp.split(File.pathSeparator)) if (!e.isEmpty()) entries.add(Paths.get(e));
        for (ClassLoader cl = RemoteInstaller.class.getClassLoader(); cl != null; cl = cl.getParent()) {
            if (cl instanceof URLClassLoader) for (URL u : ((URLClassLoader) cl).getURLs()) addURL(u, entries);
        }
        List<Class> classes = new ArrayList<>(PluginFactory.getPluginClasses());
        classes.add(RemoteInstaller.class);
        for (Class c : classes) entries.add(location(c));
        entries.remove(null);
        Set<Path> fijiDirs = new LinkedHashSet<>();
        for (Path e : entries) {
            for (Path p = e.getParent(); p != null; p = p.getParent()) {
                String n = p.getFileName() == null ? "" : p.getFileName().toString();
                if (n.equals("jars") || n.equals("plugins")) {
                    Path root = p.getParent();
                    if (root != null && Files.isDirectory(root.resolve("jars")) && Files.isDirectory(root.resolve("plugins"))) {
                        fijiDirs.add(root.resolve("jars"));
                        fijiDirs.add(root.resolve("plugins"));
                    }
                    break;
                }
            }
        }
        for (Path d : fijiDirs) {
            try (Stream<Path> s = Files.walk(d)) {
                s.filter(f -> f.toString().endsWith(".jar")).forEach(entries::add);
            } catch (IOException e) {
                logger.warn("Could not list {}", d);
            }
        }
        String javaHome = System.getProperty("java.home");
        Path jdk = javaHome == null ? null : Paths.get(javaHome).toAbsolutePath().normalize();
        for (Path e : entries) {
            Path a = e.toAbsolutePath().normalize();
            if (jdk != null && a.startsWith(jdk)) continue;
            if (Files.isRegularFile(a) && a.toString().endsWith(".jar")) res.jars.add(a);
            else if (Files.isDirectory(a)) res.directories.add(a);
        }
        return res;
    }

    static Path location(Class c) {
        try {
            if (c.getProtectionDomain() == null || c.getProtectionDomain().getCodeSource() == null) return null;
            URL u = c.getProtectionDomain().getCodeSource().getLocation();
            return "file".equals(u.getProtocol()) ? Paths.get(u.toURI()).toAbsolutePath().normalize() : null;
        } catch (Exception e) {
            return null;
        }
    }

    static void addURL(URL u, Set<Path> entries) {
        try {
            if ("file".equals(u.getProtocol())) entries.add(Paths.get(u.toURI()));
        } catch (Exception e) {
            logger.debug("ignored classpath url {}", u);
        }
    }

    // ---------- minimal set ----------

    /**
     * Libraries needed to run jobs on a dataset
     */
    public static class Required {
        /** jars and class directories to install */
        public final Set<Path> jars = new TreeSet<>(), directories = new LinkedHashSet<>();
        /** dependencies declared by the descriptors that were not found among the jars of this application (artifact ids) */
        public final Set<String> unresolved = new TreeSet<>();
        /** classes that must load on the host (database module, plugins of the configuration), see {@link #verify} */
        public final Set<String> classes = new TreeSet<>();

        public long size() {
            return jars.stream().mapToLong(RemoteInstaller::size).sum();
        }

        @Override
        public String toString() {
            return jars.size() + " jars (" + size() / (1024 * 1024) + " MB)" + (directories.isEmpty() ? "" : ", " + directories.size() + " class directories");
        }
    }

    /**
     * @param db dataset whose jobs will run on the host: its database module and the modules of the plugins of its configuration are needed
     * @return minimal set of libraries (dependency closure)
     */
    public static Required required(LocalClasspath cp, MasterDAO<?, ?> db) {
        return required(cp, db, Collections.emptyList());
    }

    /**
     * @param extraRoots other classes needed on the host (their modules and dependencies are included)
     */
    public static Required required(LocalClasspath cp, MasterDAO<?, ?> db, Collection<Class> extraRoots) {
        Set<Class> roots = new LinkedHashSet<>(extraRoots);
        roots.add(RemoteInstaller.class); // core
        roots.add(bacmman.processing.optimization.OptimizationRunner.class);
        if (db != null) {
            roots.add(db.getClass()); // database module
            if (db.getSelectionDAO() != null) roots.add(db.getSelectionDAO().getClass());
            for (String p : db.getExperiment().getPositionsAsString()) {
                try {
                    Object dao = db.getDao(p);
                    if (dao != null) {
                        roots.add(dao.getClass());
                        break;
                    }
                } catch (RuntimeException e) { }
            }
            collectPluginClasses(db.getExperiment(), roots);
        }
        Required res = new Required();
        roots.forEach(c -> res.classes.add(c.getName()));
        Index index = new Index(cp);
        Deque<Path> queue = new ArrayDeque<>();
        for (Class c : roots) {
            Path l = location(c);
            if (l == null) continue;
            if (Files.isDirectory(l)) {
                if (res.directories.add(l)) queue.addAll(index.dependenciesOfDirectory(l, res.unresolved));
            } else if (res.jars.add(l)) queue.add(l);
        }
        while (!queue.isEmpty()) {
            Path j = queue.poll();
            for (Path d : index.dependencies(j, res.unresolved)) {
                if (Files.isDirectory(d)) {
                    if (res.directories.add(d)) queue.addAll(index.dependenciesOfDirectory(d, res.unresolved));
                } else if (res.jars.add(d)) queue.add(d);
            }
        }
        return res;
    }

    static void collectPluginClasses(Parameter p, Set<Class> classes) {
        if (p instanceof PluginParameter && ((PluginParameter<?>) p).isOnePluginSet()) {
            try {
                classes.add(((PluginParameter<?>) p).getSelectedPluginClass());
            } catch (RuntimeException e) { }
        }
        if (p instanceof ContainerParameter) for (Object c : ((ContainerParameter<?, ?>) p).getChildren()) collectPluginClasses((Parameter) c, classes);
    }

    /**
     * Artifacts of the local jars and class directories, and their declared dependencies (embedded Maven descriptors)
     */
    static class Index {
        final Map<String, Path> byArtifact = new HashMap<>();
        final Map<Path, List<String[]>> descriptors = new HashMap<>(); // dependencies: artifactId, scope, optional

        Index(LocalClasspath cp) {
            for (Path j : cp.jars) {
                Set<String> artifacts = new HashSet<>();
                try (JarFile jar = new JarFile(j.toFile())) {
                    Enumeration<JarEntry> en = jar.entries();
                    List<String[]> deps = new ArrayList<>();
                    while (en.hasMoreElements()) {
                        JarEntry e = en.nextElement();
                        String n = e.getName();
                        if (!n.startsWith("META-INF/maven/")) continue;
                        if (n.endsWith("/pom.properties")) {
                            Properties prop = new Properties();
                            try (InputStream in = jar.getInputStream(e)) {
                                prop.load(in);
                            }
                            if (prop.getProperty("artifactId") != null) artifacts.add(prop.getProperty("artifactId"));
                        } else if (n.endsWith("/pom.xml")) {
                            try (InputStream in = jar.getInputStream(e)) {
                                deps.addAll(parsePom(in));
                            }
                        }
                    }
                    descriptors.put(j, deps);
                } catch (IOException e) {
                    logger.debug("could not read {}", j);
                }
                if (artifacts.isEmpty()) artifacts.add(artifactFromFileName(j.getFileName().toString()));
                for (String a : artifacts) byArtifact.putIfAbsent(a, j);
            }
            for (Path d : cp.directories) { // development build: <module>/target/classes, descriptor in <module>/pom.xml
                Path pom = d.getParent() != null && d.getParent().getParent() != null ? d.getParent().getParent().resolve("pom.xml") : null;
                if (pom != null && Files.exists(pom)) {
                    try (InputStream in = Files.newInputStream(pom)) {
                        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(in);
                        String a = directChild(doc.getDocumentElement(), "artifactId");
                        if (a != null) byArtifact.putIfAbsent(a, d);
                    } catch (Exception e) {
                        logger.debug("could not read {}", pom);
                    }
                    try (InputStream in = Files.newInputStream(pom)) {
                        descriptors.put(d, parsePom(in));
                    } catch (Exception e) {
                        logger.debug("could not read {}", pom);
                    }
                }
            }
        }

        static String artifactFromFileName(String name) {
            String n = name.endsWith(".jar") ? name.substring(0, name.length() - 4) : name;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(.+?)-\\d.*$").matcher(n);
            return m.matches() ? m.group(1) : n;
        }

        List<Path> dependencies(Path jar, Set<String> unresolved) {
            List<Path> res = new ArrayList<>();
            for (String[] d : descriptors.getOrDefault(jar, Collections.emptyList())) {
                String scope = d[1];
                if (scope != null && !scope.equals("compile") && !scope.equals("runtime")) continue;
                if ("true".equals(d[2])) continue;
                Path p = byArtifact.get(d[0]);
                if (p == null && d[0].contains("${")) continue;
                if (p == null) unresolved.add(d[0]);
                else res.add(p);
            }
            return res;
        }

        List<Path> dependenciesOfDirectory(Path dir, Set<String> unresolved) {
            return dependencies(dir, unresolved);
        }

        /**
         * @return dependencies of a pom: artifactId, scope, optional (dependencyManagement is ignored)
         */
        static List<String[]> parsePom(InputStream in) {
            List<String[]> res = new ArrayList<>();
            try {
                Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(in);
                Element project = doc.getDocumentElement();
                for (Element deps : children(project, "dependencies")) {
                    for (Element dep : children(deps, "dependency")) {
                        String a = directChild(dep, "artifactId");
                        if (a != null) res.add(new String[]{a, directChild(dep, "scope"), directChild(dep, "optional")});
                    }
                }
                for (Element profiles : children(project, "profiles")) { // profiles active by default (e.g. modules of a build profile)
                    for (Element profile : children(profiles, "profile")) {
                        boolean active = children(profile, "activation").stream().anyMatch(a -> "true".equals(directChild(a, "activeByDefault")));
                        if (!active) continue;
                        for (Element deps : children(profile, "dependencies")) for (Element dep : children(deps, "dependency")) {
                            String a = directChild(dep, "artifactId");
                            if (a != null) res.add(new String[]{a, directChild(dep, "scope"), directChild(dep, "optional")});
                        }
                    }
                }
            } catch (Exception e) {
                logger.debug("invalid pom", e);
            }
            return res;
        }

        static List<Element> children(Element e, String name) {
            List<Element> res = new ArrayList<>();
            NodeList nl = e.getChildNodes();
            for (int i = 0; i < nl.getLength(); ++i) if (nl.item(i) instanceof Element && ((Element) nl.item(i)).getTagName().equals(name)) res.add((Element) nl.item(i));
            return res;
        }

        static String directChild(Element e, String name) {
            List<Element> c = children(e, name);
            return c.isEmpty() ? null : c.get(0).getTextContent().trim();
        }
    }

    /**
     * @return all libraries of this application (fallback when the minimal set misses a dependency)
     */
    public static Required all(LocalClasspath cp, Required minimal) {
        Required res = new Required();
        res.jars.addAll(cp.jars);
        res.directories.addAll(cp.directories);
        if (minimal != null) res.classes.addAll(minimal.classes);
        return res;
    }

    /**
     * Loads the classes of {@param required} on the host with its current classpath ({@link RemoteCheck})
     * @return errors (one per class that could not be loaded), empty if all classes load
     */
    public static List<String> verify(RemoteHost host, Required required) throws IOException {
        if (host.getClasspath() == null) return Collections.singletonList("bacmman is not installed");
        List<String> cmd = new ArrayList<>(Arrays.asList(host.getJavaCommand(), "-cp", host.getClasspath(), RemoteCheck.class.getName()));
        cmd.addAll(required.classes);
        RemoteHost.Result r = host.execShell(300, null, null, RemoteHost.commandLine(cmd.toArray(new String[0])) + " 2>/dev/null");
        List<String> errors = Arrays.stream(r.stdout.split("\n")).filter(l -> l.startsWith("MISSING ")).map(l -> l.substring(8)).collect(Collectors.toList());
        if (!r.ok() && errors.isEmpty()) errors.add("the check could not run on the host (bacmman missing or outdated in classpath " + host.getClasspath() + "): " + r);
        return errors;
    }

    /**
     * Fixes common mistakes of a classpath entered by hand: java expands neither {@code ~} nor a directory of jars, so {@code ~} is replaced by the home directory of the host, and a directory that contains jars (and no classes) is replaced by {@code <directory>/*}
     * @return normalized classpath of the host (null if not set)
     */
    public static String normalizeClasspath(RemoteHost host) throws IOException {
        String cp = host.getClasspath();
        if (cp == null || cp.trim().isEmpty()) return null;
        String home = null;
        List<String> res = new ArrayList<>();
        for (String e : cp.trim().split(":")) {
            if (e.isEmpty()) continue;
            if (e.equals("~") || e.startsWith("~/")) {
                if (home == null) {
                    RemoteHost.Result r = host.execShell(60, null, null, "echo $HOME");
                    if (!r.ok()) throw new IOException("Could not read the home directory on " + host.getName() + ": " + r);
                    home = r.stdout.trim();
                }
                e = home + e.substring(1);
            }
            while (e.length() > 1 && e.endsWith("/")) e = e.substring(0, e.length() - 1);
            if (!e.endsWith("*") && !e.endsWith(".jar")) {
                String q = RemoteHost.quote(e);
                RemoteHost.Result r = host.execShell(60, null, null, "ls " + q + "/*.jar >/dev/null 2>&1 && [ ! -d " + q + "/bacmman ]");
                if (r.ok()) e = e + "/*";
            }
            res.add(e);
        }
        return String.join(":", res);
    }

    /**
     * Before a remote job: normalizes the classpath of the host ({@link #normalizeClasspath}), synchronizes the libraries needed by the dataset if they are missing or changed (when {@param confirm} accepts the message, null: without asking), then checks that the classes load on the host. The host configuration is saved when it changes.
     * @throws IOException if bacmman is not installed (or not synchronized) or classes do not load on the host
     */
    public static void ensureInstalled(RemoteHost host, MasterDAO<?, ?> db, Consumer<String> log, java.util.function.Predicate<String> confirm) throws IOException {
        String cp = normalizeClasspath(host);
        if (cp != null && !cp.equals(host.getClasspath())) {
            log.accept("classpath of " + host.getName() + ": " + host.getClasspath() + " → " + cp);
            host.setJava(host.getJavaCommand(), host.getJavaOptions(), cp);
            RemoteHosts.save(host);
        }
        LocalClasspath local = collect();
        Required req = required(local, db);
        Diff diff = diff(host, req);
        if (!diff.upToDate() || host.getClasspath() == null) {
            String msg = "bacmman on " + host.getName() + ": " + (host.getClasspath() == null ? "not installed" : diff.toString()) + ". Synchronize the libraries of this application?";
            if (confirm == null || confirm.test(msg)) {
                install(host, req, log);
                RemoteHosts.save(host);
            } else if (host.getClasspath() == null) throw new IOException("bacmman is not installed on " + host.getName() + " (Hosts… > Install bacmman)");
            else log.accept("warning: the installation of " + host.getName() + " differs from this application (" + diff + ")");
        }
        List<String> errors = verify(host, req);
        if (!errors.isEmpty()) {
            log.accept("classes that do not load on " + host.getName() + ": " + errors);
            if (confirm == null || confirm.test(errors.size() + " class(es) do not load on " + host.getName() + " (e.g. " + errors.get(0) + "). Install all the libraries of this application?")) {
                Required all = all(local, req);
                install(host, all, log);
                RemoteHosts.save(host);
                errors = verify(host, all);
            }
            if (!errors.isEmpty()) throw new IOException(errors.size() + " class(es) do not load on " + host.getName() + " with classpath " + host.getClasspath() + ": " + errors + " (Hosts… > Install bacmman)");
        }
    }

    /**
     * @return absolute path on the host (relative paths are relative to the home directory): jobs run in other directories
     */
    static String absolute(RemoteHost host, String path) throws IOException {
        if (path.startsWith("/")) return path;
        RemoteHost.Result r = host.execShell(60, null, null, "mkdir -p " + RemoteHost.quote(path) + " && cd " + RemoteHost.quote(path) + " && pwd");
        if (!r.ok()) throw new IOException("Could not resolve " + path + " on " + host.getName() + ": " + r);
        return r.stdout.trim();
    }

    // ---------- remote installation ----------

    /**
     * Difference between the libraries needed and the installation of a host
     */
    public static class Diff {
        /** jars (installed name) that are missing on the host or whose size differs */
        public final List<Path> missing = new ArrayList<>(), changed = new ArrayList<>();
        /** class directories of a development build (e.g. target/classes) that were never copied to the host, or whose content changed since they were copied */
        public final List<Path> newDirectories = new ArrayList<>(), changedDirectories = new ArrayList<>();

        public boolean upToDate() {
            return missing.isEmpty() && changed.isEmpty() && newDirectories.isEmpty() && changedDirectories.isEmpty();
        }

        public long size() {
            return Stream.concat(missing.stream(), changed.stream()).mapToLong(RemoteInstaller::size).sum();
        }

        @Override
        public String toString() {
            if (upToDate()) return "up to date";
            List<String> parts = new ArrayList<>();
            if (!missing.isEmpty() || !changed.isEmpty()) parts.add(missing.size() + " missing, " + changed.size() + " changed jar(s) (" + size() / (1024 * 1024) + " MB)");
            if (!changedDirectories.isEmpty()) parts.add("compiled classes changed since the last synchronization: " + changedDirectories.stream().map(RemoteInstaller::directoryName).collect(Collectors.joining(", ")));
            if (!newDirectories.isEmpty()) parts.add("compiled classes never copied: " + newDirectories.stream().map(RemoteInstaller::directoryName).collect(Collectors.joining(", ")));
            return String.join("; ", parts);
        }
    }

    /**
     * @return installed jars of the host (name → size), empty if bacmman was not installed
     */
    public static Map<String, Long> installed(RemoteHost host) throws IOException {
        RemoteHost.Result r = host.execShell(60, null, null, "cat " + RemoteHost.quote(host.getRemotePath(LIB_DIR, MANIFEST)) + " 2>/dev/null");
        Map<String, Long> res = new LinkedHashMap<>();
        if (!r.ok()) return res;
        for (String l : r.stdout.split("\n")) {
            String[] f = l.trim().split("\t");
            if (f.length == 2) try {
                res.put(f[0], Long.parseLong(f[1]));
            } catch (NumberFormatException e) { }
        }
        return res;
    }

    public static Diff diff(RemoteHost host, Required required) throws IOException {
        Map<String, Long> inst = installed(host);
        Diff d = new Diff();
        for (Path j : required.jars) {
            Long s = inst.get(j.getFileName().toString());
            if (s == null) d.missing.add(j);
            else if (s != size(j)) d.changed.add(j);
        }
        int i = 0;
        for (Path dir : required.directories) { // class directories of a development build: copied again only if their content changed since the last installation
            Long f = inst.get(directoryKey(i++, dir));
            if (f == null) d.newDirectories.add(dir);
            else if (f != fingerprint(dir)) d.changedDirectories.add(dir);
        }
        return d;
    }

    /** @return short name of a class directory: module name for a maven build (e.g. bacmman-core for bacmman-core/target/classes), otherwise its path */
    static String directoryName(Path dir) {
        Path d = dir.toAbsolutePath().normalize();
        if (d.getFileName() != null && d.getFileName().toString().equals("classes") && d.getParent() != null && d.getParent().getFileName() != null && d.getParent().getFileName().toString().equals("target") && d.getParent().getParent() != null) return d.getParent().getParent().getFileName().toString();
        return d.toString();
    }

    /** prefix of the manifest entries of the class directories (the others are jars) */
    static final String DIRECTORY_ENTRY = "classes ";

    /** @return manifest entry of class directory {@param dir} installed at index {@param idx} (see {@link #CLASSES_DIR}) */
    static String directoryKey(int idx, Path dir) {
        return DIRECTORY_ENTRY + idx + " " + dir.toAbsolutePath().normalize();
    }

    /**
     * @return fingerprint of the content of a class directory: relative path, size and modification time of its files (changes when a class is compiled again, added or removed)
     */
    static long fingerprint(Path dir) {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        try (Stream<Path> s = Files.walk(dir)) {
            s.filter(Files::isRegularFile).map(f -> {
                try {
                    return dir.relativize(f) + "|" + Files.size(f) + "|" + Files.getLastModifiedTime(f).toMillis();
                } catch (IOException e) {
                    return dir.relativize(f).toString();
                }
            }).sorted().forEach(e -> crc.update((e + "\n").getBytes(StandardCharsets.UTF_8)));
        } catch (IOException e) {
            return -1;
        }
        return crc.getValue();
    }

    /**
     * Copies the missing / changed jars of {@param required} (and its class directories) to the host and sets its classpath. Jars installed before are kept (cumulative installation); the configuration of the host is not saved (see {@link RemoteHosts#save})
     * @return the classpath on the host
     */
    public static String install(RemoteHost host, Required required, Consumer<String> log) throws IOException {
        if (required.jars.isEmpty() && required.directories.isEmpty()) throw new IOException("No library to install");
        if (!required.unresolved.isEmpty()) log.accept("warning: dependencies not found in this application (they may be provided by other jars): " + required.unresolved);
        Map<String, Long> inst = installed(host);
        Path staging = Files.createTempDirectory("bacmman-install");
        try {
            int count = 0;
            for (Path j : required.jars) {
                String n = j.getFileName().toString();
                Long s = inst.get(n);
                if (s != null && s == size(j)) continue;
                Files.createSymbolicLink(staging.resolve(n), j);
                inst.put(n, size(j));
                ++count;
            }
            inst.keySet().removeIf(n -> n.startsWith(DIRECTORY_ENTRY)); // replaced by the directories of this installation
            String lib = absolute(host, host.getRemotePath(LIB_DIR));
            log.accept("copying " + count + " jar(s) to " + host.getName() + ":" + lib);
            host.push(staging, lib, new RemoteHost.Sync().copyLinks(true));
            List<String> classpath = new ArrayList<>();
            int i = 0;
            for (Path d : required.directories) { // first: classes of a development build override jars
                long f = fingerprint(d); // before the copy: a class compiled during the copy is copied at the next installation
                String key = directoryKey(i, d);
                String rd = absolute(host, host.getRemotePath(CLASSES_DIR, Integer.toString(i++)));
                log.accept("copying classes " + d + " to " + host.getName() + ":" + rd);
                host.push(d, rd, new RemoteHost.Sync().delete(true));
                inst.put(key, f);
                classpath.add(rd);
            }
            // manifest written last: it describes only what was copied
            StringBuilder manifest = new StringBuilder();
            inst.forEach((n, s) -> manifest.append(n).append('\t').append(s).append('\n'));
            Files.write(staging.resolve(MANIFEST), manifest.toString().getBytes(StandardCharsets.UTF_8));
            host.pushFile(staging.resolve(MANIFEST), lib);
            classpath.add(lib + "/*");
            String res = String.join(":", classpath);
            host.setJava(host.getJavaCommand(), host.getJavaOptions(), res);
            log.accept("bacmman installed on " + host.getName() + " (classpath " + res + ")");
            return res;
        } finally {
            try (Stream<Path> s = Files.walk(staging)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }
}
