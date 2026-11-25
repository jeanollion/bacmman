package bacmman.plugins;

public interface PersistentConfiguration { // when plugin is changed in pluginparameter, pre-configure the new plugin instance with the previously set plugin
    /**
     * Called after the parameters of the new plugin instance have been set from the parameters of the previous plugin with the same names: transfers parameters whose location differs between the two plugins
     * @param previousParameters parameters of the previous plugin
     */
    default void configureFrom(java.util.List<bacmman.configuration.parameters.Parameter> previousParameters) {}
}
