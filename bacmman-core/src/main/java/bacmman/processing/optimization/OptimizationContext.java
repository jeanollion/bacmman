package bacmman.processing.optimization;

import java.util.*;
import java.util.function.Supplier;

/**
 * Cache shared by plugins during a parameter optimization, in which the same processing is run many times on the same objects with different parameters.
 * Plugins can cache intermediate results that do not depend on the optimized parameters (e.g. the spines of bacteria when spots are re-segmented). The cache is only active between {@link #start()} and {@link #stop()}: otherwise {@link #get} simply computes the value.
 */
public class OptimizationContext {
    static int active = 0;
    static final Map<Object, Object> cache = new HashMap<>();

    /**
     * Activates the cache (calls can be nested)
     */
    public static synchronized void start() {
        ++active;
    }

    /**
     * Deactivates the cache and clears it when the outermost optimization stops
     */
    public static synchronized void stop() {
        if (active > 0) --active;
        if (active == 0) cache.clear();
    }

    public static synchronized boolean isActive() {
        return active > 0;
    }

    /**
     * @param key identifies the value: it must include everything the value depends on (e.g. the object and the relevant parameters). Keys are compared with equals: use objects with identity equality or value lists
     * @return the cached value if an optimization is running and the value was computed before, otherwise the value computed by {@param compute} (cached if an optimization is running)
     */
    @SuppressWarnings("unchecked")
    public static <T> T get(Object key, Supplier<T> compute) {
        synchronized (OptimizationContext.class) {
            if (active == 0) return compute.get();
            if (cache.containsKey(key)) return (T) cache.get(key);
        }
        T value = compute.get(); // computed outside the lock
        synchronized (OptimizationContext.class) {
            if (active > 0) cache.put(key, value);
        }
        return value;
    }
}
