package bacmman.processing.linking.ilp;

import bacmman.data_structure.GraphObject;
import bacmman.plugins.Linker;
import bacmman.processing.linking.CandidateGraph;
import bacmman.processing.linking.LinkingProblem;
import bacmman.utils.UnaryPair;
import bacmman.utils.Utils;

import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.Collectors;

/**
 * Linking problems with ground truth (curated objects and links), for evaluating and learning costs. Candidate graphs are built once and solved for each set of costs.
 * Errors are counted with identity matching (the candidate objects contain the ground-truth objects), with the weights of the Cell Tracking Challenge: FN (ground-truth object not kept) 10, FP (kept object that is not in the ground truth) 1, ED (link not in the ground truth) 1, EA (missing ground-truth link) 1.5.
 * Only objects of the evaluation scope (e.g. objects in curated bacteria) and links between them are counted.
 * @param <S> graph object type
 */
public class LinkingTrainingSet<S extends GraphObject<S>> {
    public static class Instance<S extends GraphObject<S>> {
        public final LinkingProblem<S> problem;
        final CandidateGraph<S> graph;
        final Set<S> scope, gtObjects;
        final Set<UnaryPair<S>> gtLinks;
        /** ground-truth objects (resp. links) of the scope that have no matching candidate (e.g. missed by the segmentation): counted as FN (resp. EA) */
        public int unmatchedObjects, unmatchedLinks;
        /**
         * @param scope objects that are evaluated
         * @param gtObjects ground-truth objects (subset of the problem's objects)
         * @param gtLinks ground-truth links (earlier object first)
         */
        public Instance(LinkingProblem<S> problem, Set<S> scope, Set<S> gtObjects, Set<UnaryPair<S>> gtLinks) {
            this.problem = problem;
            this.graph = new CandidateGraph<>(problem, false);
            this.scope = scope;
            this.gtObjects = gtObjects;
            this.gtLinks = gtLinks;
        }
        /** @return number of ground-truth links that are not candidate links (cannot be found by any solver) */
        public int missingCandidates() {
            Set<UnaryPair<S>> cand = graph.edges.stream().map(e -> new UnaryPair<>(graph.nodes.get(e.source), graph.nodes.get(e.target))).collect(Collectors.toSet());
            return (int) gtLinks.stream().filter(l -> !cand.contains(l)).count();
        }
    }

    public static class Errors {
        public int fn, fp, ed, ea, gtObjects, gtLinks;
        public long timeMs;
        public double aogm() {return 10 * fn + fp + ed + 1.5 * ea;}
        public double aogm0() {return 10 * gtObjects + 1.5 * gtLinks;}
        public double tra() {return 1 - Math.min(aogm(), aogm0()) / aogm0();}
        synchronized void add(Errors o) {
            fn += o.fn; fp += o.fp; ed += o.ed; ea += o.ea; gtObjects += o.gtObjects; gtLinks += o.gtLinks; timeMs += o.timeMs;
        }
        @Override public String toString() {
            return String.format("TRA=%.4f AOGM=%.1f FN=%d FP=%d ED=%d EA=%d (GT objects=%d links=%d) time=%dms", tra(), aogm(), fn, fp, ed, ea, gtObjects, gtLinks, timeMs);
        }
    }

    public final List<Instance<S>> instances = new ArrayList<>();

    public void add(Instance<S> instance) {
        instances.add(instance);
    }

    /**
     * Errors of a solution (kept objects and links) of an instance
     */
    public static <S extends GraphObject<S>> Errors errors(Instance<S> inst, Collection<S> kept, Collection<UnaryPair<S>> links) {
        Errors e = new Errors();
        Set<S> keptScope = kept.stream().filter(inst.scope::contains).collect(Collectors.toSet());
        for (S o : inst.scope) {
            boolean gt = inst.gtObjects.contains(o), k = keptScope.contains(o);
            if (gt) ++e.gtObjects;
            if (gt && !k) ++e.fn;
            if (!gt && k) ++e.fp;
        }
        Set<UnaryPair<S>> sel = new HashSet<>();
        for (UnaryPair<S> l : links) if (inst.scope.contains(l.key) && inst.scope.contains(l.value)) sel.add(l);
        for (UnaryPair<S> l : inst.gtLinks) {
            if (!inst.scope.contains(l.key) || !inst.scope.contains(l.value)) continue;
            ++e.gtLinks;
            if (!sel.contains(l)) ++e.ea;
        }
        for (UnaryPair<S> l : sel) if (!inst.gtLinks.contains(l)) ++e.ed;
        e.fn += inst.unmatchedObjects;
        e.gtObjects += inst.unmatchedObjects;
        e.ea += inst.unmatchedLinks;
        e.gtLinks += inst.unmatchedLinks;
        return e;
    }

    /**
     * Solves all instances with the given costs and method
     * @param threads instances solved in parallel
     */
    public Errors evaluate(ILPCosts costs, boolean columnGeneration, int threads) {
        Errors total = new Errors();
        Runnable r = () -> Utils.parallel(instances.stream(), threads > 1).forEach(inst -> {
            long t0 = System.currentTimeMillis();
            AbstractLinkingSolver<S> solver = columnGeneration ? new ColumnGenerationSolver<>(inst.graph, costs) : new ILPSolver<>(inst.graph, costs);
            solver.setNumThreads(1);
            solver.solve();
            List<UnaryPair<S>> links = new ArrayList<>();
            for (int e = 0; e < inst.graph.edges.size(); ++e) if (solver.isEdgeSelected(e)) links.add(new UnaryPair<>(inst.graph.nodes.get(inst.graph.edges.get(e).source), inst.graph.nodes.get(inst.graph.edges.get(e).target)));
            Errors err = errors(inst, solver.getSelectedObjects(), links);
            err.timeMs = System.currentTimeMillis() - t0;
            total.add(err);
        });
        if (threads > 1) {
            ForkJoinPool pool = new ForkJoinPool(threads);
            try {
                pool.submit(r).get();
            } catch (InterruptedException | ExecutionException ex) {
                throw new RuntimeException(ex.getCause() == null ? ex : ex.getCause());
            } finally {
                pool.shutdown();
            }
        } else r.run();
        return total;
    }

    /**
     * Solves all instances with any linker (e.g. LAP)
     */
    public Errors evaluate(Linker linker) {
        Errors total = new Errors();
        for (Instance<S> inst : instances) {
            long t0 = System.currentTimeMillis();
            Linker.LinkingResult<S> res = linker.link(inst.problem);
            List<UnaryPair<S>> links = new ArrayList<>();
            for (S o : inst.graph.nodes) res.graph.getAllNextsAsStream(o).forEach(n -> links.add(new UnaryPair<>(o, n)));
            List<S> kept = inst.graph.nodes.stream().filter(res::isSelected).collect(Collectors.toList());
            Errors err = errors(inst, kept, links);
            err.timeMs = System.currentTimeMillis() - t0;
            total.add(err);
        }
        return total;
    }

    /**
     * @return a training set with every {@param k}-th instance (offset {@param offset}): to split into training / test sets
     */
    public LinkingTrainingSet<S> subset(int k, int offset) {
        LinkingTrainingSet<S> res = new LinkingTrainingSet<>();
        for (int i = offset; i < instances.size(); i += k) res.add(instances.get(i));
        return res;
    }
}
