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
package bacmman.configuration.parameters;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Matching of the items of two lists of parameters, used to compare two configurations: an item deleted from (or inserted into) a list does not make the other items look different.
 * The similarity of two items is: identical, same kind (same plugin, or same name), same class. Items of different classes are never matched.
 * In lists in which order matters (default, see {@link ListParameter#orderMatters()}) items are aligned in order, as in a text diff: no swap. In other lists (e.g. measurements) an item can be matched with an item located anywhere in the other list.
 */
public class ListAlignment {
    static final int IDENTICAL = 5, SAME_KIND = 2, SAME_CLASS = 1; // an identical match counts more than two partial matches (e.g. a moved item is not shown as two modified items)

    /**
     * @return similarity of two items: 0 if they cannot be matched
     */
    public static int similarity(Parameter a, Parameter b) {
        if (a == null || b == null || !a.getClass().equals(b.getClass())) return 0;
        if (a.sameContent(b)) return IDENTICAL;
        if (a instanceof PluginParameter) {
            String na = ((PluginParameter<?>) a).getPluginName(), nb = ((PluginParameter<?>) b).getPluginName();
            if (na != null && na.equals(nb)) return SAME_KIND;
        } else if (a.getName() != null && a.getName().equals(b.getName())) return SAME_KIND;
        return SAME_CLASS;
    }

    /**
     * @return true if the order of the items of both lists matters (see {@link ListParameter#orderMatters()})
     */
    public static boolean ordered(ListParameter<?, ?> a, ListParameter<?, ?> b) {
        return a.orderMatters() && b.orderMatters();
    }

    /**
     * @param ordered whether items are aligned in order ({@link #align(List, List)}) or can be matched anywhere ({@link #matchUnordered(List, List)})
     */
    public static int[][] match(List<? extends Parameter> a, List<? extends Parameter> b, boolean ordered) {
        return ordered ? align(a, b) : matchUnordered(a, b);
    }

    /**
     * @param forced matches imposed (e.g. given by the user): index in {@param a} → index in {@param b}, -1: no equivalent. null or empty: none. Other items are matched with {@link #match(List, List, boolean)}
     */
    public static int[][] match(List<? extends Parameter> a, List<? extends Parameter> b, boolean ordered, Map<Integer, Integer> forced) {
        if (forced == null || forced.isEmpty()) return match(a, b, ordered);
        int n = a.size(), m = b.size();
        int[] aToB = new int[n], bToA = new int[m];
        java.util.Arrays.fill(aToB, -1);
        java.util.Arrays.fill(bToA, -1);
        boolean[] fixedA = new boolean[n];
        for (Map.Entry<Integer, Integer> e : forced.entrySet()) {
            int i = e.getKey(), j = e.getValue() == null ? -1 : e.getValue();
            if (i < 0 || i >= n || fixedA[i]) continue;
            if (j >= 0 && (j >= m || bToA[j] >= 0)) continue;
            fixedA[i] = true;
            if (j >= 0) {
                aToB[i] = j;
                bToA[j] = i;
            }
        }
        List<Integer> freeA = new java.util.ArrayList<>(), freeB = new java.util.ArrayList<>();
        for (int i = 0; i < n; ++i) if (!fixedA[i]) freeA.add(i);
        for (int j = 0; j < m; ++j) if (bToA[j] < 0) freeB.add(j);
        List<Parameter> subA = new java.util.ArrayList<>(), subB = new java.util.ArrayList<>();
        for (int i : freeA) subA.add(a.get(i));
        for (int j : freeB) subB.add(b.get(j));
        int[] sub = match(subA, subB, ordered)[0];
        for (int k = 0; k < sub.length; ++k) {
            if (sub[k] < 0) continue;
            int i = freeA.get(k), j = freeB.get(sub[k]);
            aToB[i] = j;
            bToA[j] = i;
        }
        return new int[][]{aToB, bToA};
    }

    /**
     * Items can be matched in any order: identical items are matched first, then items of the same kind, then items of the same class. Among candidates of the same similarity, the closest index is chosen.
     * @return two arrays: index in {@param b} of the item matched with each item of {@param a} (-1 if none), and index in {@param a} of the item matched with each item of {@param b}
     */
    public static int[][] matchUnordered(List<? extends Parameter> a, List<? extends Parameter> b) {
        int n = a.size(), m = b.size();
        int[][] w = new int[n][m];
        for (int i = 0; i < n; ++i) for (int j = 0; j < m; ++j) w[i][j] = similarity(a.get(i), b.get(j));
        int[] aToB = new int[n], bToA = new int[m];
        java.util.Arrays.fill(aToB, -1);
        java.util.Arrays.fill(bToA, -1);
        for (int level : new int[]{IDENTICAL, SAME_KIND, SAME_CLASS}) {
            for (int i = 0; i < n; ++i) {
                if (aToB[i] >= 0) continue;
                int best = -1;
                for (int j = 0; j < m; ++j) {
                    if (bToA[j] >= 0 || w[i][j] != level) continue;
                    if (best < 0 || Math.abs(i - j) < Math.abs(i - best)) best = j;
                }
                if (best >= 0) {
                    aToB[i] = best;
                    bToA[best] = i;
                }
            }
        }
        return new int[][]{aToB, bToA};
    }

    /**
     * Items are matched in order: an item is never matched with an item located before the item matched with a previous item (no swap)
     * @return two arrays: index in {@param b} of the item matched with each item of {@param a} (-1 if none), and index in {@param a} of the item matched with each item of {@param b}
     */
    public static int[][] align(List<? extends Parameter> a, List<? extends Parameter> b) {
        int n = a.size(), m = b.size();
        int[][] w = new int[n][m];
        int k = Math.min(n, m) + 1; // similarity prevails, then the number of items matched at the same index (e.g. when several items have the same similarity)
        for (int i = 0; i < n; ++i) for (int j = 0; j < m; ++j) {
            int sim = similarity(a.get(i), b.get(j));
            w[i][j] = sim > 0 ? sim * k + (i == j ? 1 : 0) : 0;
        }
        int[][] s = new int[n + 1][m + 1]; // s[i][j]: best score of the alignment of the first i items of a with the first j items of b
        for (int i = 1; i <= n; ++i) {
            for (int j = 1; j <= m; ++j) {
                int best = Math.max(s[i - 1][j], s[i][j - 1]);
                if (w[i - 1][j - 1] > 0) best = Math.max(best, s[i - 1][j - 1] + w[i - 1][j - 1]);
                s[i][j] = best;
            }
        }
        int[] aToB = new int[n], bToA = new int[m];
        java.util.Arrays.fill(aToB, -1);
        java.util.Arrays.fill(bToA, -1);
        int i = n, j = m;
        while (i > 0 && j > 0) {
            if (w[i - 1][j - 1] > 0 && s[i][j] == s[i - 1][j - 1] + w[i - 1][j - 1]) {
                aToB[i - 1] = j - 1;
                bToA[j - 1] = i - 1;
                --i;
                --j;
            } else if (s[i][j] == s[i - 1][j]) --i;
            else --j;
        }
        return new int[][]{aToB, bToA};
    }

    /**
     * Stores the alignments of pairs of lists. Alignments are computed in an order that does not depend on the order of the arguments, so that two configurations compared with each other show the same matching. Must be cleared when one of the lists is modified.
     */
    public static class Cache {
        final Map<Parameter, Map<Parameter, int[]>> alignments = new IdentityHashMap<>();
        java.util.function.BiFunction<ListParameter<?, ?>, ListParameter<?, ?>, Map<Integer, Integer>> forcedMatches;

        /**
         * @param forcedMatches matches imposed between the items of two lists (see {@link #match(List, List, boolean, Map)}), e.g. mapping of object classes / channels given by the user. Must return consistent results when arguments are swapped. null: none
         */
        public synchronized void setForcedMatches(java.util.function.BiFunction<ListParameter<?, ?>, ListParameter<?, ?>, Map<Integer, Integer>> forcedMatches) {
            this.forcedMatches = forcedMatches;
            alignments.clear();
        }

        public synchronized int[] get(ListParameter<?, ?> a, ListParameter<?, ?> b) {
            Map<Parameter, int[]> m = alignments.get(a);
            if (m != null && m.containsKey(b)) return m.get(b);
            boolean swap = System.identityHashCode(a) > System.identityHashCode(b);
            boolean ordered = ordered(a, b);
            ListParameter<?, ?> first = swap ? b : a, second = swap ? a : b;
            Map<Integer, Integer> forced = forcedMatches == null ? null : forcedMatches.apply(first, second);
            int[][] al = match(first.getChildren(), second.getChildren(), ordered, forced);
            int[] aToB = swap ? al[1] : al[0], bToA = swap ? al[0] : al[1];
            alignments.computeIfAbsent(a, k -> new IdentityHashMap<>()).put(b, aToB);
            alignments.computeIfAbsent(b, k -> new IdentityHashMap<>()).put(a, bToA);
            return aToB;
        }

        public synchronized void clear() {
            alignments.clear();
        }
    }

    /**
     * Result of the search for the equivalent of a parameter in another configuration
     */
    public static class Correspondence {
        /**
         * equivalent parameter, null if none
         */
        public final Parameter counterpart;
        /**
         * true if the parameter (or one of its parents) is an item of a list that has no equivalent in the corresponding list of the other configuration (i.e. it was inserted or deleted)
         */
        public final boolean absentFromList;

        Correspondence(Parameter counterpart, boolean absentFromList) {
            this.counterpart = counterpart;
            this.absentFromList = absentFromList;
        }
    }

    static final Correspondence NONE = new Correspondence(null, false);

    /**
     * Looks for the equivalent of {@param p} in {@param otherRoot}: goes down from {@param root} to {@param p}, and from {@param otherRoot} in parallel. In lists, items are matched by {@link #match(List, List, boolean)}; in other containers, by index.
     * @param cache optional: stores the alignments of lists
     */
    public static Correspondence getCorrespondingParameter(Parameter root, Parameter otherRoot, Parameter p, Cache cache) {
        if (root == null || otherRoot == null || p == null) return NONE;
        List<Integer> path = ParameterUtils.getPath(root, p);
        if (path == null) return NONE;
        Parameter cur = root, other = otherRoot;
        for (int idx : path) {
            if (!(cur instanceof ContainerParameter) || !(other instanceof ContainerParameter)) return NONE;
            List<? extends Parameter> children = ((ContainerParameter<?, ?>) cur).getChildren();
            List<? extends Parameter> otherChildren = ((ContainerParameter<?, ?>) other).getChildren();
            if (idx < 0 || idx >= children.size()) return NONE;
            int otherIdx = idx;
            if (cur instanceof ListParameter && other instanceof ListParameter) {
                ListParameter<?, ?> l = (ListParameter<?, ?>) cur, ol = (ListParameter<?, ?>) other;
                int[] aToB = cache != null ? cache.get(l, ol) : match(children, otherChildren, ordered(l, ol))[0];
                otherIdx = idx < aToB.length ? aToB[idx] : -1;
                if (otherIdx < 0) return new Correspondence(null, true);
            }
            if (otherIdx >= otherChildren.size()) return NONE;
            cur = children.get(idx);
            other = otherChildren.get(otherIdx);
        }
        return new Correspondence(other, false);
    }
}
