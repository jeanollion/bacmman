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

import bacmman.configuration.experiment.Experiment;

import java.util.Arrays;
import java.util.function.Supplier;

/**
 * Correspondence of the object classes and channels of two configurations, used to compare them: while it is active (see {@link #compare(IndexCorrespondence, Supplier)}), the {@link ObjectClassOrChannelParameter} of one configuration and of the other are equal if their selections correspond (instead of being equal).
 */
public class IndexCorrespondence {
    final Experiment a, b;
    final int[] objectClassesAtoB, channelsAtoB; // -1: no equivalent
    static final ThreadLocal<IndexCorrespondence> current = new ThreadLocal<>();

    /**
     * @param objectClassesAtoB index in {@param b} of the object class corresponding to each object class of {@param a} (-1: none)
     * @param channelsAtoB same for channels (channels then duplicated channels)
     */
    public IndexCorrespondence(Experiment a, Experiment b, int[] objectClassesAtoB, int[] channelsAtoB) {
        this.a = a;
        this.b = b;
        this.objectClassesAtoB = objectClassesAtoB;
        this.channelsAtoB = channelsAtoB;
    }

    /**
     * Correspondence given by the alignment of the lists of object classes and channels of {@param a} and {@param b} (see {@link ListAlignment})
     * @param cache optional: alignments (and matches imposed by the user, see {@link ListAlignment.Cache#setForcedMatches(java.util.function.BiFunction)})
     * @return null if {@param a} or {@param b} is null, or if the correspondence is the identity (the comparison is not modified)
     */
    public static IndexCorrespondence fromAlignment(Experiment a, Experiment b, ListAlignment.Cache cache) {
        if (a == null || b == null || a == b) return null;
        int[] oc = align(a.getStructures(), b.getStructures(), cache);
        int[] ch = align(a.getChannelImages(), b.getChannelImages(), cache);
        int[] dup = align(a.getChannelImagesDuplicated(), b.getChannelImagesDuplicated(), cache);
        int offB = b.getChannelImages().getChildCount();
        int[] chAll = Arrays.copyOf(ch, ch.length + dup.length);
        for (int i = 0; i < dup.length; ++i) chAll[ch.length + i] = dup[i] < 0 ? -1 : dup[i] + offB;
        if (identity(oc, b.getStructureCount()) && identity(chAll, b.getChannelImageCount(true))) return null;
        return new IndexCorrespondence(a, b, oc, chAll);
    }

    static int[] align(ListParameter<?, ?> a, ListParameter<?, ?> b, ListAlignment.Cache cache) {
        return cache != null ? cache.get(a, b) : ListAlignment.match(a.getChildren(), b.getChildren(), ListAlignment.ordered(a, b))[0];
    }

    static boolean identity(int[] aToB, int sizeB) {
        if (aToB.length != sizeB) return false;
        for (int i = 0; i < aToB.length; ++i) if (aToB[i] != i) return false;
        return true;
    }

    /**
     * Runs {@param comparison} with {@param correspondence} active (null: none)
     */
    public static <T> T compare(IndexCorrespondence correspondence, Supplier<T> comparison) {
        if (correspondence == null) return comparison.get();
        IndexCorrespondence prev = current.get();
        current.set(correspondence);
        try {
            return comparison.get();
        } finally {
            if (prev == null) current.remove();
            else current.set(prev);
        }
    }

    /**
     * @return whether the selections of {@param p} and {@param other} correspond, null if no correspondence is active or if it does not apply to them (the selected indices are then compared)
     */
    static Boolean sameSelection(ObjectClassOrChannelParameter<?> p, Parameter other) {
        IndexCorrespondence c = current.get();
        if (c == null || other == null || !p.getClass().equals(other.getClass())) return null;
        ObjectClassOrChannelParameter<?> q = (ObjectClassOrChannelParameter<?>) other;
        int[] map;
        if (p instanceof ChannelImageParameter) map = c.channelsAtoB;
        else if (p instanceof ObjectClassParameterAbstract) map = c.objectClassesAtoB;
        else return null;
        Experiment xp = ParameterUtils.getExperiment(p), xq = ParameterUtils.getExperiment(q);
        ObjectClassOrChannelParameter<?> inA, inB;
        if (xp == c.a && xq == c.b) {
            inA = p;
            inB = q;
        } else if (xp == c.b && xq == c.a) {
            inA = q;
            inB = p;
        } else return null;
        int[] selA = selection(inA), selB = selection(inB);
        if (selA.length != selB.length) return false;
        int[] mapped = new int[selA.length];
        for (int i = 0; i < selA.length; ++i) {
            int s = selA[i];
            if (s < 0) mapped[i] = s;
            else if (s >= map.length || map[s] < 0) return false; // no equivalent
            else mapped[i] = map[s];
        }
        Arrays.sort(mapped);
        int[] sb = Arrays.copyOf(selB, selB.length);
        Arrays.sort(sb);
        return Arrays.equals(mapped, sb);
    }

    /**
     * @return selected object classes / channels (for {@link SiblingObjectClassParameter}: object class index, not index among siblings)
     */
    static int[] selection(ObjectClassOrChannelParameter<?> p) {
        if (p instanceof SiblingObjectClassParameter) {
            int idx = p.getSelectedClassIdx();
            return idx < 0 ? new int[0] : new int[]{idx};
        }
        int[] s = p.getSelectedIndices();
        return s == null ? new int[0] : s;
    }
}
