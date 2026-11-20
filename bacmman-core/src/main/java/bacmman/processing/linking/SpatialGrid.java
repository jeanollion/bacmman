package bacmman.processing.linking;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Uniform grid index of objects by position (2D or 3D), to find the objects within a radius of a point
 * @param <S> object type
 */
public class SpatialGrid<S> {
    final double cellSize;
    final Map<Long, List<S>> cells = new HashMap<>();
    final Map<S, double[]> positions = new HashMap<>();

    /**
     * @param cellSize side of a grid cell: queries with radius r visit (2·ceil(r / cellSize) + 1)^d cells
     */
    public SpatialGrid(Collection<S> objects, Function<S, double[]> position, double cellSize) {
        this.cellSize = cellSize;
        for (S o : objects) {
            double[] p = position.apply(o);
            positions.put(o, p);
            cells.computeIfAbsent(key(cell(p, 0), cell(p, 1), cell(p, 2)), k -> new ArrayList<>()).add(o);
        }
    }

    int cell(double[] p, int dim) {
        return p.length > dim ? (int) Math.floor(p[dim] / cellSize) : 0;
    }

    static long key(int x, int y, int z) {
        return (((long) x & 0x1FFFFF) << 42) | (((long) y & 0x1FFFFF) << 21) | ((long) z & 0x1FFFFF);
    }

    /**
     * Calls {@param consumer} for each indexed object whose position is within {@param radius} of {@param p} (euclidean distance)
     */
    public void forEachWithin(double[] p, double radius, Consumer<S> consumer) {
        int r = (int) Math.ceil(radius / cellSize);
        int cx = cell(p, 0), cy = cell(p, 1), cz = cell(p, 2);
        int rz = p.length > 2 ? r : 0;
        double r2 = radius * radius;
        for (int dz = -rz; dz <= rz; ++dz) {
            for (int dy = -r; dy <= r; ++dy) {
                for (int dx = -r; dx <= r; ++dx) {
                    List<S> l = cells.get(key(cx + dx, cy + dy, cz + dz));
                    if (l == null) continue;
                    for (S o : l) {
                        double[] q = positions.get(o);
                        double d2 = 0;
                        for (int i = 0; i < Math.min(p.length, q.length); ++i) d2 += (p[i] - q[i]) * (p[i] - q[i]);
                        if (d2 <= r2) consumer.accept(o);
                    }
                }
            }
        }
    }
}
