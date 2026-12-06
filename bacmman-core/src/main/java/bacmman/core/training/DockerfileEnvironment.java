package bacmman.core.training;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Content of a python environment, read from the dockerfile that builds the docker image of the same environment, so that
 * both stay identical: TensorFlow version (base image tensorflow/tensorflow:&lt;version&gt;), pip packages (RUN pip install),
 * scripts (RUN wget &lt;url&gt; -O &lt;name&gt;) and environment variables (ENV).
 * <br>Base images jeanollion/training_dnn:tf-&lt;version&gt; are read from the resources /training-environments/training_dnn--tf-&lt;version&gt;.dockerfile
 * <br>System packages (apt-get, dpkg) are not installed: TensorFlow installs its CUDA libraries as python packages.
 */
public class DockerfileEnvironment {
    public static final String BASE_RESOURCE_DIR = "/training-environments/";
    static final Pattern TRAINING_BASE = Pattern.compile("^jeanollion/training_dnn:(.+)$");
    static final Pattern TF_BASE = Pattern.compile("^tensorflow/tensorflow:(\\d+\\.\\d+\\.\\d+)(-gpu)?$");
    static final Pattern JUPYTER_BASE = Pattern.compile("^quay\\.io/jupyter/([a-z-]+):(?:[a-z0-9_]+-)?lab-(\\d+\\.\\d+\\.\\d+)$");
    static final Pattern PYTHON_BASE = Pattern.compile("^python:(\\d+\\.\\d+)(\\S*)$");
    /** setuptools is installed in the base docker images (and provides pkg_resources, used by previous versions of the scripts), not in virtual environments; pkg_resources was removed from setuptools 81 */
    static final String BASE_IMAGE_SETUPTOOLS = "setuptools<81";
    /** TensorFlow version of environments without TensorFlow (see the installer) */
    public static final String NO_TENSORFLOW = "none";
    public String tensorflowVersion;
    /** pip requirements, in installation order */
    public final List<String> packages = new ArrayList<>();
    /** url -> file name (in the directory of the scripts) */
    public final Map<String, String> downloads = new LinkedHashMap<>();
    public final Map<String, String> environmentVariables = new LinkedHashMap<>();
    /** instructions that are not reproduced (system packages...) */
    public final List<String> ignored = new ArrayList<>();

    public static DockerfileEnvironment parse(Class<?> resourceClass, String dockerfileResource) throws IOException {
        DockerfileEnvironment env = new DockerfileEnvironment();
        env.parseResource(resourceClass, dockerfileResource, 0);
        if (env.tensorflowVersion == null) throw new IOException("TensorFlow version not found in " + dockerfileResource + " (base image tensorflow/tensorflow:<version>)");
        return env;
    }

    public static DockerfileEnvironment parse(String dockerfileContent) throws IOException {
        DockerfileEnvironment env = new DockerfileEnvironment();
        env.parseContent(DockerfileEnvironment.class, dockerfileContent, 0);
        return env;
    }

    void parseResource(Class<?> resourceClass, String resource, int depth) throws IOException {
        if (depth > 5) throw new IOException("too many base images");
        InputStream is = resourceClass.getResourceAsStream(resource);
        if (is == null) is = DockerfileEnvironment.class.getResourceAsStream(resource);
        if (is == null) throw new IOException("resource not found: " + resource);
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
        }
        parseContent(resourceClass, sb.toString(), depth);
    }

    void parseContent(Class<?> resourceClass, String content, int depth) throws IOException {
        for (String instruction : instructions(content)) {
            int i = instruction.indexOf(' ');
            String keyword = (i < 0 ? instruction : instruction.substring(0, i)).toUpperCase();
            String args = i < 0 ? "" : instruction.substring(i + 1).trim();
            switch (keyword) {
                case "FROM": {
                    Matcher m = TRAINING_BASE.matcher(args);
                    if (m.matches()) {
                        String version = m.group(1);
                        parseResource(resourceClass, BASE_RESOURCE_DIR + "training_dnn--" + version.replace('.', '-') + ".dockerfile", depth + 1);
                        break;
                    }
                    m = JUPYTER_BASE.matcher(args);
                    if (m.matches()) {
                        if (!m.group(1).equals("scipy-notebook")) throw new IOException("image " + args + " cannot be reproduced in a python environment (only python notebooks: scipy-notebook): use Docker");
                        parseResource(resourceClass, BASE_RESOURCE_DIR + "jupyter_" + m.group(1) + ".dockerfile", depth + 1);
                        packages.add("jupyterlab==" + m.group(2));
                        break;
                    }
                    m = PYTHON_BASE.matcher(args);
                    if (m.matches()) {
                        tensorflowVersion = NO_TENSORFLOW;
                        packages.add(0, BASE_IMAGE_SETUPTOOLS);
                        break;
                    }
                    m = TF_BASE.matcher(args);
                    if (m.matches()) {
                        tensorflowVersion = m.group(1);
                        packages.add(0, BASE_IMAGE_SETUPTOOLS);
                    }
                    else throw new IOException("unsupported base image: " + args);
                    break;
                }
                case "RUN":
                    for (String cmd : args.split("&&")) parseRun(cmd.trim());
                    break;
                case "ENV": {
                    List<String> t = tokenize(args);
                    if (t.size() == 2 && !t.get(0).contains("=")) environmentVariables.put(t.get(0), t.get(1)); // legacy syntax ENV key value
                    else for (String kv : t) {
                        int e = kv.indexOf('=');
                        if (e > 0) environmentVariables.put(kv.substring(0, e), kv.substring(e + 1));
                    }
                    break;
                }
                default:
                    ignored.add(instruction);
            }
        }
    }

    void parseRun(String cmd) {
        List<String> t = tokenize(cmd);
        if (t.isEmpty()) return;
        if (t.get(0).equals("pip") || t.get(0).equals("pip3") || (t.size() > 2 && t.get(0).startsWith("python") && t.get(1).equals("-m") && t.get(2).equals("pip"))) {
            int start = t.get(0).startsWith("python") ? 3 : 1;
            if (t.size() <= start || !t.get(start).equals("install")) {
                ignored.add(cmd);
                return;
            }
            List<String> pk = new ArrayList<>();
            for (String a : t.subList(start + 1, t.size())) {
                if (a.startsWith("-")) continue; // --upgrade, --no-cache-dir...
                pk.add(a);
            }
            if (pk.size() == 1 && (pk.get(0).equals("pip") || pk.get(0).equals("setuptools"))) return; // upgrade of pip: managed by the installer
            for (String p : pk) { // installed one after the other in docker: a later requirement of the same package replaces the earlier one
                String name = packageName(p);
                if (name != null) packages.removeIf(e -> name.equals(packageName(e)));
                packages.add(p);
            }
        } else if (t.get(0).equals("wget") || t.get(0).equals("curl")) {
            String url = null, out = null;
            for (int i = 1; i < t.size(); ++i) {
                String a = t.get(i);
                if ((a.equals("-O") || a.equals("-o")) && i + 1 < t.size()) out = t.get(++i);
                else if (a.startsWith("http://") || a.startsWith("https://")) url = a;
            }
            if (url != null && out == null) out = url.substring(url.lastIndexOf('/') + 1);
            if (url != null && isScriptName(out)) downloads.put(url, out.startsWith("/") ? out.substring(1) : out);
            else ignored.add(cmd);
        } else ignored.add(cmd);
    }

    /** @return normalized name of the package of a requirement (null for an url) */
    static String packageName(String requirement) {
        if (requirement.contains("://")) return null;
        Matcher m = Pattern.compile("^([A-Za-z0-9][A-Za-z0-9._-]*)").matcher(requirement.trim());
        return m.find() ? m.group(1).toLowerCase().replaceAll("[-_.]+", "-") : null;
    }

    /** files downloaded to the working directory of the image (WORKDIR /), not to system directories */
    static boolean isScriptName(String out) {
        if (out == null) return false;
        String n = out.startsWith("/") ? out.substring(1) : out;
        return !n.isEmpty() && !n.contains("/");
    }

    /**
     * @return instructions of the dockerfile: comments removed, continuation lines joined
     */
    static List<String> instructions(String content) {
        List<String> res = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : content.split("\\r?\\n")) {
            String l = line.trim();
            if (l.startsWith("#")) continue;
            l = stripComment(l);
            boolean cont = l.endsWith("\\");
            if (cont) l = l.substring(0, l.length() - 1).trim();
            if (current.length() > 0) current.append(' ');
            current.append(l);
            if (!cont) {
                if (current.toString().trim().length() > 0) res.add(current.toString().trim());
                current.setLength(0);
            }
        }
        if (current.toString().trim().length() > 0) res.add(current.toString().trim());
        return res;
    }

    /** removes a trailing comment " # ..." outside quotes */
    static String stripComment(String l) {
        boolean sq = false, dq = false;
        for (int i = 0; i < l.length(); ++i) {
            char c = l.charAt(i);
            if (c == '\'' && !dq) sq = !sq;
            else if (c == '"' && !sq) dq = !dq;
            else if (c == '#' && !sq && !dq && i > 0 && Character.isWhitespace(l.charAt(i - 1))) return l.substring(0, i).trim();
        }
        return l;
    }

    /** splits shell words (single / double quotes) */
    static List<String> tokenize(String s) {
        List<String> res = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean sq = false, dq = false, inWord = false;
        for (int i = 0; i < s.length(); ++i) {
            char c = s.charAt(i);
            if (c == '\'' && !dq) { sq = !sq; inWord = true; }
            else if (c == '"' && !sq) { dq = !dq; inWord = true; }
            else if (Character.isWhitespace(c) && !sq && !dq) {
                if (inWord) res.add(cur.toString());
                cur.setLength(0);
                inWord = false;
            } else { cur.append(c); inWord = true; }
        }
        if (inWord) res.add(cur.toString());
        return res;
    }

    /**
     * @return identifier of the content: an environment is re-installed when it changes
     */
    public String getId() {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            byte[] d = md.digest();
            for (int i = 0; i < 6; ++i) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(toString().hashCode());
        }
    }

    public String requirementsFile() {
        return String.join("\n", packages) + "\n";
    }

    public String downloadsFile() {
        StringBuilder sb = new StringBuilder();
        downloads.forEach((u, n) -> sb.append(u).append(' ').append(n).append('\n'));
        return sb.toString();
    }

    public String environmentVariablesFile() {
        StringBuilder sb = new StringBuilder();
        environmentVariables.forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        return sb.toString();
    }

    @Override
    public String toString() {
        return "tensorflow=" + tensorflowVersion + " packages=" + packages + " downloads=" + downloads + " env=" + environmentVariables;
    }
}
