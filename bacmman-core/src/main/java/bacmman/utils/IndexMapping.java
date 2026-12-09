package bacmman.utils;

import java.util.*;
import java.util.function.Function;
import java.util.function.IntPredicate;

/**
 * Mapping between items identified by their index in two lists of names (e.g. object classes or channels of two configurations).
 * Each displayed key (item of the first list) is associated to a candidate (item of the second list) or to none.
 * By default, keys are matched to the candidate of the same name (see {@link #byName(List, Collection, List, IntPredicate)}).
 * A mapping is edited with {@link bacmman.ui.gui.MappingPanel}.
 */
public class IndexMapping {
    public final String title;
    final List<String> keys, candidates;
    final List<Integer> rows;
    final Map<Integer, String> hints = new HashMap<>(), labels = new HashMap<>();
    final Map<Integer, Integer> mapping = new LinkedHashMap<>();
    boolean allowNone = true, injective = false;
    String arrow = "→", note;
    Function<Map<Integer, Integer>, List<String>> validator;

    /**
     * @param title title of the mapping (e.g. "Object classes")
     * @param keys names of the items that need a mapping
     * @param rows indices of {@param keys} that need a mapping (the others are not displayed and not mapped), null: all
     * @param candidates names of the items the keys can are mapped to
     */
    public IndexMapping(String title, List<String> keys, Collection<Integer> rows, List<String> candidates) {
        this.title = title;
        this.keys = new ArrayList<>(keys);
        this.candidates = new ArrayList<>(candidates);
        this.rows = rows == null ? java.util.stream.IntStream.range(0, keys.size()).boxed().collect(java.util.stream.Collectors.toList()) : new ArrayList<>(rows);
        for (int r : this.rows) mapping.put(r, null);
    }

    /**
     * Default mapping: candidate with the same name, then with the same name ignoring case and spaces, then (for the keys that satisfy {@param indexFallback}, e.g. keys without a real name) the candidate with the same index if it is not already matched
     * @param indexFallback keys matched by index when no candidate has their name, null: none
     */
    public IndexMapping matchByName(IntPredicate indexFallback) {
        mapping.putAll(byName(keys, rows, candidates, indexFallback));
        return this;
    }

    /**
     * @return for each key of {@param rows}: index of the candidate it is mapped to, null if none. A candidate is matched to a single key
     * @see #matchByName(IntPredicate)
     */
    public static Map<Integer, Integer> byName(List<String> keys, Collection<Integer> rows, List<String> candidates, IntPredicate indexFallback) {
        Map<Integer, Integer> res = new LinkedHashMap<>();
        Set<Integer> used = new HashSet<>();
        for (int r : rows) {
            res.put(r, null);
            if (r < 0 || r >= keys.size() || keys.get(r) == null) continue;
            int c = candidates.indexOf(keys.get(r));
            if (c >= 0 && used.add(c)) res.put(r, c);
        }
        for (int r : rows) { // ignoring case and spaces
            if (res.get(r) != null || r < 0 || r >= keys.size() || keys.get(r) == null) continue;
            String k = normalize(keys.get(r));
            for (int c = 0; c < candidates.size(); ++c) {
                if (!used.contains(c) && candidates.get(c) != null && normalize(candidates.get(c)).equals(k)) {
                    res.put(r, c);
                    used.add(c);
                    break;
                }
            }
        }
        if (indexFallback != null) for (int r : rows) {
            if (res.get(r) == null && r >= 0 && r < candidates.size() && indexFallback.test(r) && used.add(r)) res.put(r, r);
        }
        return res;
    }

    static String normalize(String name) {
        return name.replaceAll("\\s+", "").toLowerCase();
    }

    /**
     * @return whether all {@param names} are placeholders: {@param prefix} followed by their index (e.g. object classes of a configuration block that has no object class)
     */
    public static boolean placeholders(List<String> names, String prefix) {
        for (int i = 0; i < names.size(); ++i) if (!(prefix + i).equals(names.get(i))) return false;
        return true;
    }

    // ---------- parameters ----------

    /**
     * @param allowNone whether a key can have no mapping (otherwise {@link #errors()} reports it)
     */
    public IndexMapping setAllowNone(boolean allowNone) {
        this.allowNone = allowNone;
        return this;
    }

    /**
     * @param injective whether a candidate can are mapped to a single key only (otherwise {@link #errors()} reports it)
     */
    public IndexMapping setInjective(boolean injective) {
        this.injective = injective;
        return this;
    }

    /**
     * @param validator additional errors of a mapping (key → candidate, null if none), empty if valid
     */
    public IndexMapping setValidator(Function<Map<Integer, Integer>, List<String>> validator) {
        this.validator = validator;
        return this;
    }

    /**
     * @param arrow displayed between a key and its candidate (e.g. "→" when keys are copied to candidates, "←" when keys are taken from candidates)
     */
    public IndexMapping setArrow(String arrow) {
        this.arrow = arrow;
        return this;
    }

    /**
     * @param note text displayed below the title (e.g. how default mappings were found), null: none
     */
    public IndexMapping setNote(String note) {
        this.note = note;
        return this;
    }

    /**
     * @param label displayed name of a key, instead of its name (e.g. name and role)
     */
    public IndexMapping setLabel(int key, String label) {
        labels.put(key, label);
        return this;
    }

    /**
     * @param hint tool tip of a key
     */
    public IndexMapping setHint(int key, String hint) {
        hints.put(key, hint);
        return this;
    }

    public IndexMapping set(int key, Integer candidate) {
        if (!mapping.containsKey(key)) throw new IllegalArgumentException("key " + key + " is not displayed");
        mapping.put(key, candidate == null || candidate < 0 ? null : candidate);
        return this;
    }

    // ---------- accessors ----------

    public List<Integer> getRows() {
        return Collections.unmodifiableList(rows);
    }

    public List<String> getKeys() {
        return Collections.unmodifiableList(keys);
    }

    public List<String> getCandidates() {
        return Collections.unmodifiableList(candidates);
    }

    public String getLabel(int key) {
        String l = labels.get(key);
        if (l != null) return l;
        return key >= 0 && key < keys.size() ? keys.get(key) : "#" + key;
    }

    public String getHint(int key) {
        return hints.get(key);
    }

    public String getArrow() {
        return arrow;
    }

    public String getNote() {
        return note;
    }

    public boolean isAllowNone() {
        return allowNone;
    }

    /**
     * @return key → candidate (null: none), for the displayed keys
     */
    public Map<Integer, Integer> getMapping() {
        return new LinkedHashMap<>(mapping);
    }

    /**
     * @return candidate of {@param key}, null if none or if it is not displayed
     */
    public Integer get(int key) {
        return mapping.get(key);
    }

    /**
     * @return candidate of {@param key}, -1 if none, {@param key} if it is not displayed
     */
    public int map(int key) {
        if (!mapping.containsKey(key)) return key;
        Integer c = mapping.get(key);
        return c == null ? -1 : c;
    }

    /**
     * @return whether no key needs a mapping
     */
    public boolean isEmpty() {
        return rows.isEmpty();
    }

    /**
     * @return whether each key is mapped to the candidate of the same index and the same name: the mapping changes nothing
     */
    public boolean isIdentity() {
        for (int r : rows) {
            Integer c = mapping.get(r);
            if (c == null || c != r || r >= keys.size() || !Objects.equals(keys.get(r), candidates.get(c))) return false;
        }
        return true;
    }

    /**
     * @return whether each key has a candidate
     */
    public boolean isComplete() {
        return mapping.values().stream().allMatch(Objects::nonNull);
    }

    /**
     * @return errors of the current mapping (see {@link #setAllowNone(boolean)}, {@link #setInjective(boolean)}, {@link #setValidator(Function)}), empty if valid
     */
    public List<String> errors() {
        List<String> errors = new ArrayList<>();
        if (!allowNone) for (int r : rows) if (mapping.get(r) == null) errors.add("no mapping for " + getLabel(r));
        if (injective) {
            Map<Integer, List<Integer>> byCandidate = new LinkedHashMap<>();
            mapping.forEach((k, c) -> {
                if (c != null) byCandidate.computeIfAbsent(c, x -> new ArrayList<>()).add(k);
            });
            byCandidate.forEach((c, k) -> {
                if (k.size() > 1) errors.add((c < candidates.size() ? candidates.get(c) : "#" + c) + " is mapped to several items: " + String.join(", ", k.stream().map(this::getLabel).toArray(String[]::new)));
            });
        }
        if (validator != null && errors.isEmpty()) errors.addAll(validator.apply(getMapping()));
        return errors;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(title).append(": ");
        boolean first = true;
        for (int r : rows) {
            if (!first) sb.append(", ");
            first = false;
            Integer c = mapping.get(r);
            sb.append(getLabel(r)).append(' ').append(arrow).append(' ').append(c == null ? "none" : (c < candidates.size() ? candidates.get(c) : "#" + c));
        }
        return sb.toString();
    }
}
