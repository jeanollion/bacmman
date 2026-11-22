package bacmman.processing.optimization;

import bacmman.data_structure.MasterDAOFactory;
import bacmman.data_structure.dao.MasterDAO;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Headless execution of a parameter optimization run file ({@link OptimizationRun}), e.g. on a remote computer:
 * <pre>java ... bacmman.processing.optimization.OptimizationRunner [--list] &lt;run.json&gt; [dataset directory]</pre>
 * {@code --list}: only prints the parameters that would be optimized (hints of the plugins merged with the settings of the run) and their stage.
 * The dataset is the one of the run file, or the one given as argument (e.g. the path differs on the remote computer). Results are written to the library of the dataset ({@link OptimizationLibrary}); the dataset is opened read-only.
 */
public class OptimizationRunner {
    public static void main(String[] args) throws Exception {
        boolean list = args.length > 0 && args[0].equals("--list");
        if (list) args = java.util.Arrays.copyOfRange(args, 1, args.length);
        if (args.length < 1) {
            System.err.println("usage: OptimizationRunner [--list] <run.json> [dataset directory]");
            System.exit(2);
        }
        OptimizationRun run = OptimizationRun.read(Paths.get(args[0]));
        Path dataset = args.length > 1 ? Paths.get(args[1]) : Paths.get(run.dataset);
        if (list) {
            bacmman.core.Core.getCore();
            MasterDAO<?, ?> db = MasterDAOFactory.getDAO(dataset);
            int oc = run.objectClass != null ? db.getExperiment().getStructureIdx(run.objectClass) : run.objectClassIdx;
            for (OptimizationSettings.Resolved r : run.settings.resolve(db.getExperiment().getStructure(oc).getProcessingPipelineParameter())) {
                System.out.println((r.spec.isOptimized() ? "[x] " : r.spec.isDerived() ? "[=] " : "[ ] ") + r);
            }
            System.exit(0);
        }
        OptimizationRun res = run(run, dataset);
        System.out.println("optimization " + res.name + ": " + res.status + (res.message == null ? "" : " " + res.message));
        System.out.println("metrics: " + res.metrics);
        System.exit(res.status == OptimizationRun.STATUS.DONE ? 0 : 1);
    }

    /**
     * Runs {@param run} on the dataset {@param dataset} (opened read-only), in the current thread
     */
    public static OptimizationRun run(OptimizationRun run, Path dataset) throws Exception {
        bacmman.core.Core.getCore(); // plugins and dataset modules
        MasterDAO<?, ?> db = MasterDAOFactory.getDAO(dataset);
        if (db == null) throw new IllegalArgumentException("Could not open dataset " + dataset);
        try {
            run.status = OptimizationRun.STATUS.CREATED;
            run.optimizedValues.clear();
            run.initialValues.clear();
            run.metrics.clear();
            OptimizationJob job = new OptimizationJob(db, run).setLogger(System.out::println);
            Runtime.getRuntime().addShutdownHook(new Thread(job::cancel)); // interrupted: best values are kept
            job.run();
            return job.getRun();
        } finally {
            db.clearCache(true, true, true);
        }
    }
}
