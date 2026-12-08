package bacmman.configuration.experiment;

import bacmman.configuration.parameters.BooleanParameter;
import bacmman.configuration.parameters.Parameter;
import bacmman.configuration.parameters.PluginParameter;
import bacmman.github.gist.GistConfiguration;
import bacmman.plugins.ProcessingPipeline;
import org.json.simple.JSONObject;

import java.util.Objects;

public class ProcessingChain extends PluginParameter<ProcessingPipeline> implements ConfigIDAware<PluginParameter<ProcessingPipeline>> {
    String configID;
    int configObjectClassIdx=-1;
    BooleanParameter autoUpdate = ConfigIDAware.getAutoUpdateParameter();
    /** settings of the parameter optimization of this processing chain: stored only when not empty, and copied with the processing chain */
    final bacmman.processing.optimization.OptimizationSettings optimizationSettings = new bacmman.processing.optimization.OptimizationSettings();

    public ProcessingChain(String name) {
        super(name, ProcessingPipeline.class, true);
        setEmphasized(true);
    }
    
    public bacmman.processing.optimization.OptimizationSettings getOptimizationSettings() {
        return optimizationSettings;
    }

    @Override
    public void setContentFrom(Parameter other) {
        super.setContentFrom(other);
        if (other instanceof ProcessingChain) optimizationSettings.setContentFrom(((ProcessingChain) other).optimizationSettings);
    }

    public ProcessingChain setConfigID(String configID) {
        this.configID = configID;
        return this;
    }

    public String getConfigID() {
        return ConfigIDAware.resolveLink(this, configID); // links to local repositories are stored relative to the dataset folder
    }

    /** comparisons shown to the user that ignore the optimization settings (e.g. configuration library: the settings are not displayed), see {@link #ignoringOptimizationSettings} */
    static final ThreadLocal<Boolean> IGNORE_OPTIMIZATION_SETTINGS = ThreadLocal.withInitial(() -> false);

    /**
     * Runs {@param comparison} with {@link #sameContent} ignoring the optimization settings of processing chains (they are not displayed in comparison views, e.g. the configuration library). Other comparisons (e.g. unsaved changes of the configuration) include them
     */
    public static <T> T ignoringOptimizationSettings(java.util.function.Supplier<T> comparison) {
        boolean prev = IGNORE_OPTIMIZATION_SETTINGS.get();
        IGNORE_OPTIMIZATION_SETTINGS.set(true);
        try {
            return comparison.get();
        } finally {
            IGNORE_OPTIMIZATION_SETTINGS.set(prev);
        }
    }

    @Override
    public boolean sameContent(Parameter other) {
        if (!super.sameContent(other)) return false;
        if (!IGNORE_OPTIMIZATION_SETTINGS.get() && other instanceof ProcessingChain && !optimizationSettings.sameContent(((ProcessingChain) other).optimizationSettings)) return false;
        return bacmman.github.gist.GistConfiguration.sameLink(this.getConfigID(), ((ConfigIDAware)other).getConfigID())
                && Objects.equals(this.getConfigItemIdx(), ((ConfigIDAware)other).getConfigItemIdx());
    }

    @Override
    public BooleanParameter getAutoUpdate() {
        return autoUpdate;
    }

    public void setConfigItemIdx(int configItemIdx) {
        this.configObjectClassIdx = configItemIdx;
    }

    public int getConfigItemIdx() {
        return configObjectClassIdx;
    }

    @Override
    public GistConfiguration.TYPE getType() {
        return GistConfiguration.TYPE.PROCESSING;
    }

    @Override
    public JSONObject toJSONEntry() {
        JSONObject res= super.toJSONEntry();
        if (configID!=null) {
            res.put(ConfigIDAware.key, ConfigIDAware.storedLink(this, getConfigID()));
            res.put(ConfigIDAware.autoUpdateKey, autoUpdate.toJSONEntry());
            if (configObjectClassIdx>=0) res.put(ConfigIDAware.idxKey, configObjectClassIdx);
        }
        if (!optimizationSettings.isEmpty()) res.put(bacmman.processing.optimization.OptimizationSettings.JSON_KEY, optimizationSettings.toJSONEntry());
        return res;
    }

    @Override
    public void initFromJSONEntry(Object jsonEntry) {
        this.initFromJSONEntry(jsonEntry, false);
    }

    // partial init only updates key
    @Override
    public void initFromJSONEntry(Object jsonEntry, boolean partialInit) {
        if (!partialInit) super.initFromJSONEntry(jsonEntry);
        JSONObject jsonO = (JSONObject)jsonEntry;
        if (jsonO.containsKey(ConfigIDAware.key)) configID = (String)jsonO.get(ConfigIDAware.key);
        if (jsonO.containsKey(ConfigIDAware.idxKey)) configObjectClassIdx = ((Number)jsonO.get(ConfigIDAware.idxKey)).intValue();
        if (jsonO.containsKey(ConfigIDAware.autoUpdateKey)) autoUpdate.initFromJSONEntry(jsonO.get(ConfigIDAware.autoUpdateKey));
        if (!partialInit) optimizationSettings.initFromJSONEntry(jsonO.get(bacmman.processing.optimization.OptimizationSettings.JSON_KEY)); // cleared if absent
    }
}