package bacmman.dl.training;

import bacmman.configuration.parameters.ChoiceParameter;
import bacmman.configuration.parameters.ConditionalParameterAbstract;
import bacmman.core.training.DockerTrainingContainer;
import bacmman.core.training.TrainingContainer;
import bacmman.ui.PropertyUtils;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Choice of the type of container in which training (and other python tools) run, with the parameters of the chosen type
 */
public class TrainingContainerParameter extends ConditionalParameterAbstract<String, TrainingContainerParameter> {
    final Map<String, TrainingContainer> containers;

    public TrainingContainerParameter(String persistenceKey) {
        this(persistenceKey, defaultContainers());
    }

    protected TrainingContainerParameter(String persistenceKey, Map<String, TrainingContainer> containers) {
        super(new ChoiceParameter("Container", containers.keySet().toArray(new String[0]), DockerTrainingContainer.NAME, false)
                .setHint("Where training runs.<br><b>Docker</b>: in a docker container (Docker must be installed and started). The software is installed in a docker image, built automatically.<br><b>Python Environment</b>: without Docker, in a python environment installed automatically (Linux and macOS: in the installation folder of the python engines, see Options; Windows: in a WSL Linux distribution). The same software as the docker image is installed."));
        this.containers = containers;
        containers.forEach((name, c) -> setActionParameters(name, c.getParameters()));
        if (persistenceKey != null) PropertyUtils.setPersistent((ChoiceParameter) getActionableParameter(), persistenceKey);
    }

    static Map<String, TrainingContainer> defaultContainers() {
        Map<String, TrainingContainer> res = new LinkedHashMap<>();
        res.put(DockerTrainingContainer.NAME, new DockerTrainingContainer());
        res.put(PythonTrainingContainer.NAME, new PythonTrainingContainer());
        return res;
    }

    public TrainingContainer getContainer() {
        return containers.get(getActionValue());
    }

    public TrainingContainer getContainer(String name) {
        return containers.get(name);
    }

    public <T extends TrainingContainer> T getContainer(Class<T> clazz) {
        return containers.values().stream().filter(clazz::isInstance).map(clazz::cast).findFirst().orElse(null);
    }

    public boolean isDocker() {
        return getContainer() instanceof DockerTrainingContainer;
    }

    @Override
    public TrainingContainerParameter duplicate() {
        Map<String, TrainingContainer> dup = new LinkedHashMap<>();
        dup.put(DockerTrainingContainer.NAME, new DockerTrainingContainer());
        dup.put(PythonTrainingContainer.NAME, new PythonTrainingContainer());
        TrainingContainerParameter res = new TrainingContainerParameter(null, dup);
        res.setContentFrom(this);
        transferStateArguments(this, res);
        return res;
    }

    @Override
    public String toString() {
        return "Container: " + getActionValue();
    }
}
