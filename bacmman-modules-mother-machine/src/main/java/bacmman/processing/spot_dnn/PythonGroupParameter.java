package bacmman.processing.spot_dnn;

import bacmman.configuration.parameters.*;
import org.json.simple.JSONObject;

import java.util.Collection;
import java.util.List;

/**
 * Group of parameters passed to python as a JSON object (keys: snake case of the parameter names, see {@link PythonConfiguration#putParameters})
 */
public class PythonGroupParameter extends GroupParameterAbstract<PythonGroupParameter> implements PythonConfiguration {
    final String key;

    public PythonGroupParameter(String name, String pythonKey, Parameter... parameters) {
        super(name, parameters);
        this.key = pythonKey;
    }

    public PythonGroupParameter(String name, String pythonKey, Collection<Parameter> parameters) {
        super(name, parameters);
        this.key = pythonKey;
    }

    @Override
    public PythonGroupParameter duplicate() {
        List<Parameter> dup = ParameterUtils.duplicateList(children);
        PythonGroupParameter res = new PythonGroupParameter(name, key, dup);
        transferStateArguments(this, res);
        return res;
    }

    @Override
    public JSONObject getPythonConfiguration() {
        JSONObject res = new JSONObject();
        PythonConfiguration.putParameters(children, res);
        return res;
    }

    @Override
    public String getPythonConfigurationKey() {
        return key;
    }
}
