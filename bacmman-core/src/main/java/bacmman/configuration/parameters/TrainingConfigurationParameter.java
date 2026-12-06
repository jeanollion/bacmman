package bacmman.configuration.parameters;

import bacmman.utils.FileIO;
import bacmman.core.DockerGateway;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static bacmman.configuration.parameters.PythonConfiguration.toSnakeCase;
public class TrainingConfigurationParameter extends GroupParameterAbstract<TrainingConfigurationParameter> implements PythonConfiguration {
    private final static Logger logger = LoggerFactory.getLogger(TrainingConfigurationParameter.class);
    TrainingParameter trainingParameters;
    GlobalDatasetParameters globalDatasetParameters;
    SimpleListParameter<? extends DatasetParameter> datasetList;
    BooleanParameter testConstantView;
    ArrayNumberParameter testInputShape;
    GroupParameter testDataAug;
    Parameter[] otherParameters;
    Supplier<Path> refPathFun;

    public TrainingConfigurationParameter(String name, boolean multipleInputChannels, boolean inputLabel, boolean allow3D, Parameter[] trainingParameters, Parameter[] globalDatasetParameters, Parameter[] dataAugmentationParameters, Parameter[] otherDatasetParameters, Parameter[] otherParameters, Parameter[] testDataAugmentationParameters) {
        this(name, multipleInputChannels, inputLabel, allow3D, true, trainingParameters, globalDatasetParameters, dataAugmentationParameters, otherDatasetParameters, otherParameters, testDataAugmentationParameters);
    }
    
    public TrainingConfigurationParameter(String name, boolean multipleInputChannels, boolean inputLabel, boolean allow3D, boolean scaling, Parameter[] trainingParameters, Parameter[] globalDatasetParameters, Parameter[] dataAugmentationParameters, Parameter[] otherDatasetParameters, Parameter[] otherParameters, Parameter[] testDataAugmentationParameters) {
        super(name);
        this.trainingParameters = new TrainingParameter("Training", trainingParameters);
        this.globalDatasetParameters = new GlobalDatasetParameters("Dataset", allow3D, globalDatasetParameters);
        this.datasetList = new SimpleListParameter<>("Dataset List", new DatasetParameter("Dataset", multipleInputChannels, inputLabel, scaling, dataAugmentationParameters, otherDatasetParameters))
            .addchildrenPropertyValidation(DatasetParameter::getChannelNumber, true)
            .addchildrenPropertyValidation(DatasetParameter::getLabelNumber, true)
            .setChildrenNumber(1)
            .addValidationFunction(l -> !l.getActivatedChildren().isEmpty() || isDatasetListOptional(l));
        if (otherParameters == null) otherParameters = new Parameter[0];
        this.otherParameters = otherParameters;
        List<Parameter> testAugParams = new ArrayList<>();
        testAugParams.add(new BoundedNumberParameter("Iteration Number", 0, 10, 1, null).setHint("Number of random versions of the same mini batch"));
        testAugParams.add(new BoundedNumberParameter("Batch Index", 0, -1, -1, null)
            .setHint("Index of batch on which augmentation parameters will be tested. -1 = random idx"));
            /*.addValidationFunction(b -> {
                Object tp = ((ContainerParameter)b.getParent().getParent()).getChildren().stream().filter(p -> p instanceof TrainingParameter).findAny().orElse(null);
                if (tp==null) return true;
                return b.getIntValue() < ((TrainingParameter)tp).getStepNumber();
            }))*/
        testAugParams.add(new BooleanParameter("Input Only", true).setHint("Only return augmented input images"));
        testAugParams.add(new BoundedNumberParameter("Batch Size", 0, 1, 1, null).setHint("size of test mini-batch for testing"));
        testAugParams.add(new BoundedNumberParameter("Concat Batch Size", 0, 1, 1, null).setHint("size of concatenated test mini-batch for testing"));
        testConstantView = new BooleanParameter("Constant View", false).setHint("Disable some augmentation parameters so that images have same view field, in order to facilitate comparison between iterations");
        testAugParams.add(testConstantView);
        testInputShape = InputShapesParameter.getInputShapeParameter(false, true, new int[]{256, 256}, null)
            .setMaxChildCount(3)
            .setName("Input Shape").setHint("Shape (Y, X) of the input image of the neural network");
        testAugParams.add(testInputShape);
        if (testDataAugmentationParameters!=null) testAugParams.addAll(Arrays.asList(testDataAugmentationParameters));
        this.testDataAug = new GroupParameter("Test Data Augmentation", testAugParams).setHint("These parameters will override the training parameter when testing data augmentation");
        this.children = new ArrayList<>();
        this.children.add(this.trainingParameters);
        this.children.add(this.globalDatasetParameters);
        this.children.add(datasetList);
        this.children.addAll(Arrays.asList(otherParameters));
        this.children.add(testDataAug);
        initChildList();
    }

    public TrainingConfigurationParameter setBatchSize(int batchSize) {
        this.globalDatasetParameters.batchSize.setValue(batchSize);
        return this;
    }
    public TrainingConfigurationParameter setConcatBatchSize(int batchSize) {
        this.globalDatasetParameters.concatBatchSize.setValue(batchSize);
        return this;
    }

    public TrainingConfigurationParameter setInputShape(int... inputShape) {
        this.globalDatasetParameters.inputShape.setValue(inputShape);
        return this;
    }

    public TrainingConfigurationParameter setTestInputShape(int... inputShape) {
        this.testInputShape.setValue(inputShape);
        return this;
    }

    public TrainingConfigurationParameter setEpochNumber(int value) {
        this.trainingParameters.epochNumber.setValue(value);
        return this;
    }
    public TrainingConfigurationParameter setStepNumber(int value) {
        this.trainingParameters.stepNumber.setValue(value);
        return this;
    }
    public TrainingConfigurationParameter setLearningRate(double value) {
        this.trainingParameters.learningRate.setValue(value);
        return this;
    }
    public TrainingConfigurationParameter setWorkers(int value) {
        this.trainingParameters.workers.setValue(value);
        return this;
    }

    protected TrainingConfigurationParameter(String name, TrainingParameter tp, GlobalDatasetParameters gdp,  SimpleListParameter<? extends DatasetParameter> dl, Parameter[] otherParameters, GroupParameter testDataAug) {
        super(name);
        this.trainingParameters = tp.duplicate();
        this.globalDatasetParameters = gdp.duplicate();
        this.datasetList = dl.duplicate();
        this.otherParameters =  otherParameters == null ? new Parameter[0] : ParameterUtils.duplicateArray(otherParameters);
        this.testDataAug = testDataAug.duplicate();
        this.children = Arrays.asList(this.trainingParameters, this.globalDatasetParameters, datasetList);
        this.children.addAll(Arrays.asList(this.otherParameters));
        this.children.add(testDataAug);
        initChildList();
    }

    public TrainingConfigurationParameter setReferencePathFunction(Supplier<Path> refPathFun) {
        this.refPathFun = refPathFun;
        datasetList.getChildren().forEach(c -> c.setRefPathFun(refPathFun));
        trainingParameters.setRefPathFun(refPathFun);
        return this;
    }

    public TrainingConfigurationParameter setDockerImageRequirements(String imageName, String versionPrefix, int[] minimalVersion, int[] maximalVersion) {
        trainingParameters.dockerImage.setImageRequirement(imageName, versionPrefix, minimalVersion, maximalVersion);
        trainingParameters.dockerImageExport.setImageRequirement(imageName, versionPrefix, minimalVersion, maximalVersion);
        return this;
    }

    /**
     * @param gateway gateway on which the image is checked (installed or not), e.g. docker daemon of a remote host
     */
    public DockerGateway.DockerImage getSelectedDockerImage(boolean export, DockerGateway gateway) {
        if (export && trainingParameters.dockerImageExport.getSelectedIndex()>=0) {
            trainingParameters.dockerImageExport.refreshImageList(gateway);
            return trainingParameters.dockerImageExport.getValue();
        }
        trainingParameters.dockerImage.refreshImageList(gateway);
        return trainingParameters.dockerImage.getValue();
    }

    /**
     * Version for a python environment: its packages are those of the dockerfile shipped with BACMMAN for this version
     * @return selected version (for export if one is selected for export) with its dockerfile; without dockerfile if there is none for this version (e.g. docker image built on a host); the default version if none is selected
     */
    public DockerGateway.DockerImage getPythonEnvironmentImage(boolean export) {
        DockerImageParameter p = export && trainingParameters.dockerImageExport.getSelectedImage() != null ? trainingParameters.dockerImageExport : trainingParameters.dockerImage;
        DockerGateway.DockerImage sel = p.getSelectedImage();
        if (sel == null) {
            p.refreshImageList((DockerGateway) null); // versions that have a dockerfile: default one selected
            return p.getValue();
        }
        String file = p.getDockerFileForTag(sel.getTag());
        return file == null ? sel : new DockerGateway.DockerImage(sel.getTag(), null, file);
    }

    /**
     * @return true if the model is exported with the version used for training (no other version selected for export): it is then exported at the end of training
     */
    public boolean exportWithTrainingVersion() {
        DockerGateway.DockerImage export = trainingParameters.dockerImageExport.getSelectedImage();
        if (export == null) return true;
        DockerGateway.DockerImage train = trainingParameters.dockerImage.getSelectedImage();
        return train != null && export.getTag().equals(train.getTag());
    }

    public DockerGateway.DockerImage getSelectedDockerImage(boolean export) {
        if (export && trainingParameters.dockerImageExport.getSelectedIndex()>=0) {
            trainingParameters.dockerImageExport.refreshImageList();
            return trainingParameters.dockerImageExport.getValue();
        }
        trainingParameters.dockerImage.refreshImageList();
        return trainingParameters.dockerImage.getValue();
    }

    public Parameter[] getChildParameters() {
        return children.toArray(new Parameter[0]);
    }

    @Override
    public TrainingConfigurationParameter duplicate() {
        TrainingConfigurationParameter res = new TrainingConfigurationParameter(name, trainingParameters, globalDatasetParameters, datasetList, otherParameters, testDataAug);
        ParameterUtils.setContent(res.children, children);
        transferStateArguments(this, res);
        return res;
    }

    @Override
    public JSONObject getPythonConfiguration() {
        JSONObject res = new JSONObject();
        res.put(trainingParameters.getPythonConfigurationKey(), trainingParameters.getPythonConfiguration());
        res.put(globalDatasetParameters.getPythonConfigurationKey(), globalDatasetParameters.getPythonConfiguration());
        JSONArray dsList = new JSONArray();
        for (DatasetParameter ds : datasetList.getActivatedChildren()) dsList.add(ds.getPythonConfiguration());
        res.put("dataset_list", dsList);
        for (Parameter p : otherParameters) {
            if (p instanceof PythonConfiguration) res.put(((PythonConfiguration)p).getPythonConfigurationKey(), ((PythonConfiguration)p).getPythonConfiguration());
            else res.put(toSnakeCase(p.getName()), p.toJSONEntry());
        }
        res.put("test_data_augmentation_parameters", testDataAug.getPythonConfiguration());
        return res;
    }
    @Override public String getPythonConfigurationKey() {
        return "training_configuration";
    }

    public TrainingConfigurationParameter add3DValidation(Supplier<Boolean> is3D) {
        globalDatasetParameters.inputShape.addValidationFunction(a -> is3D.get() == null || (is3D.get() ? a.getArrayInt().length == 3 : a.getArrayInt().length == 2));
        testInputShape.addValidationFunction(a -> is3D.get() == null || (is3D.get() ? a.getArrayInt().length == 3 : a.getArrayInt().length == 2));
        return this;
    }

    public Supplier<Boolean> is3D() {
        return () -> globalDatasetParameters.inputShape.getArrayInt().length == 3;
    }

    public TrainingParameter getTrainingParameters() {
        return trainingParameters;
    }

    public GlobalDatasetParameters getGlobalDatasetParameters() {
        return globalDatasetParameters;
    }

    /**
     * A parameter of a training configuration (at any level above the dataset list, e.g. a section of the trainer) that can make the dataset list optional, e.g. human-in-the-loop training where the training set is made of annotations
     */
    public interface DatasetListOptional {
        boolean datasetListOptional();
    }

    /**
     * @return whether a parameter of the configuration containing {@param p} makes the dataset list optional (see {@link DatasetListOptional})
     */
    public static boolean isDatasetListOptional(Parameter p) {
        Parameter cur = p;
        while (cur != null) {
            if (cur instanceof ContainerParameter) {
                for (Object c : ((ContainerParameter<?, ?>)cur).getChildren()) {
                    if (c instanceof DatasetListOptional && ((DatasetListOptional)c).datasetListOptional()) return true;
                }
            }
            cur = (Parameter)cur.getParent();
        }
        return false;
    }

    public SimpleListParameter<? extends DatasetParameter> getDatasetList() {
        return datasetList;
    }

    public Parameter[] getOtherParameters() {
        return otherParameters;
    }

    public int getChannelNumber() {
        if (datasetList.isEmpty()) return -1;
        return datasetList.getChildAt(0).getChannelNumber();
    }

    public int getLabelNumber() {
        if (datasetList.isEmpty()) return -1;
        return datasetList.getChildAt(0).getLabelNumber();
    }

    public static class GlobalDatasetParameters extends GroupParameterAbstract<GlobalDatasetParameters> implements PythonConfiguration {
        BoundedNumberParameter batchSize = new BoundedNumberParameter("Batch Size", 0, 32, 1, null ).setHint("Size of mini-batch");
        BoundedNumberParameter concatBatchSize = new BoundedNumberParameter("Concat Batch Size", 0, 1, 1, null ).setHint("In case several datasets are set, allows to draw mini-batches from different datasets: each final mini-batch size will be <em>Concat Batch Size</em> x <em>Batch Size</em> ");
        ArrayNumberParameter inputShape = InputShapesParameter.getInputShapeParameter(false, true, new int[]{512, 512}, null)
                .setMaxChildCount(3)
                .setName("Input Shape").setHint("Shape (Y, X) or (Z, Y, X) of the input image of the neural network");
        BoundedNumberParameter zRadius = new BoundedNumberParameter("Z Radius", 5, 1, 0.01, null).setHint("Anisotropy ratio for Z-axis. Usually correspond to the ratio between spacing between slices and pixel size along XY axis");
        boolean allow3D;
        protected GlobalDatasetParameters(String name, boolean allow3D, Parameter[] additionnalParameter) {
            super(name);
            this.children = new ArrayList<>();
            children.add(inputShape);
            if (allow3D) children.add(zRadius);
            else inputShape.setMaxChildCount(2);
            this.allow3D = allow3D;
            children.add(batchSize);
            children.add(concatBatchSize);
            children.addAll(Arrays.asList(additionnalParameter));
            initChildList();
        }

        public int[] getInputShape() {
            return inputShape.getArrayInt();
        }

        @Override
        public GlobalDatasetParameters duplicate() {
            GlobalDatasetParameters res = new GlobalDatasetParameters(name, allow3D, children.stream().skip( allow3D ? 4  : 3).toArray(Parameter[]::new) );
            ParameterUtils.setContent(res.children, children);
            transferStateArguments(this, res);
            return res;
        }
        @Override
        public JSONObject getPythonConfiguration() {
            JSONObject res = new JSONObject();
            for (Parameter p : this.children) {
                if (p instanceof PythonConfiguration) res.put(((PythonConfiguration)p).getPythonConfigurationKey(), ((PythonConfiguration)p).getPythonConfiguration());
                else res.put(toSnakeCase(p.getName()), p.toJSONEntry());
            }
            return res;
        }
        @Override
        public String getPythonConfigurationKey() {return "dataset_parameters";}
    }
    public static BoundedNumberParameter getStartEpochParameter() {
        return new BoundedNumberParameter("Start Epoch", 0, 0, 0, null).setHint("Indicate how many epoch have already been performed when retraining a network");
    }

    public static BoundedNumberParameter getPatienceParameter(int defaultValue) {
        return new BoundedNumberParameter("Patience", 0, defaultValue, 1, null);
    }

    public static BoundedNumberParameter getMinLearningRateParameter(double defaultValue) {
        return new BoundedNumberParameter("Min Learning Rate", 8, defaultValue, Math.min(10e-8, defaultValue), null);
    }

    public static IntervalParameter getEpsilonRangeParameter(double defaultMaxValue, double defaultMinValue) {
        return new IntervalParameter("Epsilon Range", 8, Math.min(10e-8, defaultMinValue), null, defaultMinValue, defaultMaxValue).setHint("Epsilon parameter used by optimiser (such as Adam). Default is usually a low value such as 1e-7 but values close to 1 can improve training efficiency in some cases. If a range is given, epsilon will start at the maximal value and end at the lower value.");
    }

    public static BoundedNumberParameter getLossMaxWeightParameter(double defaultMaxValue) {
        return new BoundedNumberParameter("Max Loss Weight", 5, 10, 0, null)
                .setLegacyParameter((i, p) -> p.setValue(((IntervalParameter)i[0]).getValuesAsDouble()[1]), new IntervalParameter("Loss Weight Range", 8, 1/defaultMaxValue, null, 1/defaultMaxValue, defaultMaxValue))
                .setHint("Category imbalance is corrected by loss weights that correspond to inverse class frequency. This parameter limits weigh values.");
    }

    public static BooleanParameter getUseSharedMemParameter(boolean defaultValue) {
        return new BooleanParameter("Use Shared Memory", defaultValue).setHint("If true, and multiprocessing is enabled, mini-batch will be passed through shared memory to speed up training. Increase the size of shared memory so that the mini-batch queue can fit (queue max size = workers*1.5)");
    }

    public static BoundedNumberParameter getValidationStepParameter(int defaultValue) {
        return new BoundedNumberParameter("Validation Step Number", 0, defaultValue, 1, null).setHint("Total number of steps (batches of samples) to draw before stopping when performing validation at the end of every epoch. <br/>Validation is only performed if datasets of type TEST are provided");
    }
    public static BoundedNumberParameter getValidationFreqParameter(int defaultValue) {
        return new BoundedNumberParameter("Validation Frequency", 0, defaultValue, 1, null).setHint("Specifies how many training epochs to run before a new validation run is performed, e.g. validation_freq=2 runs validation every 2 epochs.<br/>Validation is only performed if datasets of type TEST are provided");
    }

    public static BooleanParameter getMixedPrecisionParameter(boolean defaultValue) {
        return new BooleanParameter("Mixed Precision", defaultValue).setHint("If true, training is performed in mixed precision mode which reduces memory footprint (up to a factor 2) as well as computation time, at the cost of a small decrease in accuracy. <br/>Most operations are performed in float16 but gradients are still computed in float32. <br/>Not supported on all GPUs not CPUs. ");
    }
    public enum EXPORT_PRECISION {AUTO, FP16, FP32}
    public static EnumChoiceParameter<EXPORT_PRECISION> getExportPrecisionParameter() {
        return new EnumChoiceParameter<>("Export Precision", EXPORT_PRECISION.values(), EXPORT_PRECISION.FP32).setHint("If FP16, model is exported with weights converted to FP16 (with some notable exception such as Batch norm weights), and most prediction computation will be performed in float16. On capable GPUs this reduces reduces memory footprint as well as computation time (up to a factor 2). This also reduced the model size by a factor 2. Not supported on most CPUs. AUTO: will export in FP16 only is mixed precision is enabled");
    }

    public enum RESIZE_MODE {NONE, RESAMPLE, PAD, EXTEND, CROP}
    public static EnumChoiceParameter<RESIZE_MODE> getResizeModeParameter(RESIZE_MODE defaultValue, IntSupplier parentObjectClass, Supplier<int[]> resizeDim, RESIZE_MODE... options) {
        if (options.length == 0) options = RESIZE_MODE.values();
        return new EnumChoiceParameter<>("Resize Mode", options, defaultValue).addValidationFunction(rm -> {
            switch (rm.getSelectedEnum()) {
                case EXTEND:
                    if (resizeDim != null) {
                        if (IntStream.of(resizeDim.get()).anyMatch(i -> i==0)) return false; // dimension cannot be null
                    } else return false;
                    if (parentObjectClass!=null) return parentObjectClass.getAsInt() >=0;
                    return true;
                case RESAMPLE:
                case PAD:
                    if (resizeDim != null) {
                        if (IntStream.of(resizeDim.get()).anyMatch(i -> i==0)) return false; // dimension cannot be null
                    } else return false;
                    return true;
                case CROP:
                    if (resizeDim != null) {
                        if (IntStream.of(resizeDim.get()).allMatch(i -> i==0)) return false; // at least one dimension must not be null
                    } else return false;
                default:
                    return true;
            }
        }).setHint("Method to resize method: <br /><ul>" +
                "<li>EXTEND: extracted images are extended to target dimensions even outside the parent bounds, dimensions cannot be null, and parent object class (selection object class) cannot be viewfield objects (root).</li>" +
                "<li>RESAMPLE: Resizes all images to a fixed size that must be compatible with the network input requirements.</li>" +
                "<li>PAD: Expands image on sides with border value. Differs from EXTEND because padded values are values at border.</li>" +
                "<li>CROP: Crop image so that cropped image contains most segmented objects. If one axis is 0, the image is not cropped. If the image is smalled than the desired size, it is padded with border value.</li>" +
                "</ul>");
    }

    public static class TrainingParameter extends GroupParameterAbstract<TrainingParameter> implements PythonConfiguration {
        // version of the environment (docker image / python environment), for all types of container. Former name: "Docker Image" (configurations of former versions are read, see initFromJSONEntry)
        DockerImageParameter dockerImage = new DockerImageParameter("Version")
                .setHint("Version of the software used for training (e.g. tf-2.14.0: TensorFlow 2.14.0), whatever the container (Docker or Python Environment). By default the most recent version is selected.<br>With Docker, a version that is not installed is built when training starts (several minutes, internet connection required); with a Python Environment, it is installed.<br>Technical: docker image built from the dockerfile shipped with BACMMAN; python environments install the same packages");
        DockerImageParameter dockerImageExport = new DockerImageParameter("Version (export)").setAllowNoSelection(true)
                .setHint("Version used only to export the trained model (e.g. an older TensorFlow version, to use the model with older software). Leave empty to use <em>Version</em>. The version used for export is recorded with the model in the library");
        static final Map<String, String> FORMER_NAMES = new HashMap<String, String>() {{
            put("Docker Image", "Version");
            put("Docker Image (export)", "Version (export)");
        }};
        final Parameter[] additionalParameters;

        /**
         * @param export image used to export the model
         * @return parameter of the version of the environment
         */
        public DockerImageParameter getDockerImageParameter(boolean export) {
            return export ? dockerImageExport : dockerImage;
        }

        @Override
        public void initFromJSONEntry(Object jsonEntry) {
            if (jsonEntry instanceof JSONArray) { // former names of the versions
                JSONArray children = new JSONArray();
                for (Object o : (JSONArray) jsonEntry) {
                    if (o instanceof JSONObject && ((JSONObject) o).size() == 1) {
                        Object key = ((JSONObject) o).keySet().iterator().next();
                        if (FORMER_NAMES.containsKey(key)) {
                            JSONObject renamed = new JSONObject();
                            renamed.put(FORMER_NAMES.get(key), ((JSONObject) o).get(key));
                            o = renamed;
                        }
                    }
                    children.add(o);
                }
                super.initFromJSONEntry(children);
            } else super.initFromJSONEntry(jsonEntry);
        }

        /**
         * @param gatewaySupplier gateway whose images are listed (e.g. docker daemon of the remote host that runs training), null: local docker gateway
         */
        public void setDockerGatewaySupplier(java.util.function.Supplier<DockerGateway> gatewaySupplier) {
            dockerImage.setGatewaySupplier(gatewaySupplier);
            dockerImageExport.setGatewaySupplier(gatewaySupplier);
        }
        BoundedNumberParameter epochNumber = new BoundedNumberParameter("Epoch Number", 0, 32, 0, null);
        BoundedNumberParameter stepNumber = new BoundedNumberParameter("Step Number", 0, 100, 1, null);;
        BoundedNumberParameter learningRate = new BoundedNumberParameter("Learning Rate", 8, 2e-4, 10e-8, null);
        TextParameter modelName = new TextParameter("Model Name", "", false, false).setHint("Name given to log / weight and saved model");
        BoundedNumberParameter workers = new BoundedNumberParameter("Multiprocessing Workers", 0, 8, 1, null).setHint("Number of CPU threads at training. Can increase training speed when mini-batch generation is time-consuming");
        Supplier<Path> refPathFun;
        MLModelFileParameter loadModelFile = new MLModelFileParameter("Load Model")
                .setFileChooserOption(FileChooser.FileChooserOption.FILE_OR_DIRECTORY)
                .setSelectedFilePath(null)
                .setGetRefPathFunction(p -> refPathFun != null ? refPathFun.get() : null)
                .allowNoSelection(true)
                .setHint("Saved model weights that will be loaded before training (optional)")
                .setFileChooserHint("Saved model weight");
        protected TrainingParameter(String name, Parameter[] additionnalParameter) {
            super(name);
            this.children = new ArrayList<>();
            this.additionalParameters = additionnalParameter;
            children.add(dockerImage);
            children.add(dockerImageExport);
            children.add(epochNumber);
            children.add(stepNumber);
            children.add(learningRate);
            children.add(workers);
            children.addAll(Arrays.asList(additionnalParameter));
            children.add(modelName);
            children.add(loadModelFile);
            initChildList();
        }

        /**
         * @return image (version) selected for export, or for training if none is selected for export, even if it is not listed (e.g. image lists not refreshed): it is recorded in the metadata of the model
         */
        public DockerGateway.DockerImage getSelectedDockerImage(boolean export) {
            DockerGateway.DockerImage im = export ? this.dockerImageExport.getSelectedImage() : null;
            return im != null ? im : this.dockerImage.getSelectedImage();
        }

        public DockerGateway.DockerImage getDockerImage(boolean export) {
            DockerGateway.DockerImage im = null;
            if (export) im = this.dockerImageExport.getValue();
            if (!export || im == null) im = this.dockerImage.getValue();
            return im;
        }

        public MLModelFileParameter getLoadModelFile() {
            return loadModelFile;
        }

        public TrainingParameter setRefPathFun(Supplier<Path> refPathFun) {
            this.refPathFun = refPathFun;
            return this;
        }

        public int getStepNumber() {
            return stepNumber.getIntValue();
        }

        @Override
        public TrainingParameter duplicate() {
            TrainingParameter res = new TrainingParameter(name, ParameterUtils.duplicateArray(additionalParameters));
            ParameterUtils.setContent(res.children, children);
            res.dockerImage.setImageRequirementsFrom(dockerImage);
            res.dockerImageExport.setImageRequirementsFrom(dockerImageExport);
            ParameterUtils.setContent(res.children, children); // versions: after their requirements
            transferStateArguments(this, res);
            return res;
        }
        @Override
        public JSONObject getPythonConfiguration() {
            JSONObject res = new JSONObject();
            for (Parameter p : this.children) {
                if (p == dockerImage || p == dockerImageExport) continue; // used by BACMMAN only
                if (p == loadModelFile) {
                    String lm = loadModelFile.getSelectedPath();
                    if (lm !=null ) res.put("load_model_file", lm);
                } else if (p instanceof PythonConfiguration) res.put(((PythonConfiguration)p).getPythonConfigurationKey(), ((PythonConfiguration)p).getPythonConfiguration());
                else if (p instanceof NumberParameter && p.getName().equals("Epoch Number")) res.put("n_epochs", p.toJSONEntry());
                else res.put(toSnakeCase(p.getName()), p.toJSONEntry());
            }
            return res;
        }

        public <T extends Parameter> T getParameter(Class<T> clazz, String name) {
            List<T> res = children.stream().filter(p -> clazz.isAssignableFrom(p.getClass())).filter(name==null ? p -> true : p -> p.getName().equals(name)).map(p -> (T)p).collect(Collectors.toList());
            if (res.size() == 1) return res.get(0);
            else return null;
        }

        public String getModelWeightFileName() {
            boolean legacy = true;
            String file = modelName.getValue();
            if (!file.contains(".")) return file + (legacy ? ".h5" : ".weights.h5");
            else return file;
        }

        public String getModelName() {
            return modelName.getValue();
        }


        @Override
        public String getPythonConfigurationKey() {return "training_parameters";}
    }

    public enum TILE_NUMBER_MODE {CONSTANT, AUTOMATIC}
    enum DATASET_TYPE {TRAIN, TEST, EVAL}
    public class DatasetParameter extends GroupParameterAbstract<DatasetParameter> implements PythonConfiguration, Deactivable {
        FileChooser path = new FileChooser("File Path", FileChooser.FileChooserOption.FILE_OR_DIRECTORY,false)
                .setRelativePath(true);
        TextParameter keyword = new TextParameter("Keyword", "", false, true).setHint("Keyword to filter paths within dataset. Only paths that include the keyword will be considered");
        TextParameter channel = new TextParameter("Channel Name", "", false, false)
                .setHint("Name of images / movies to consider within the dataset");
        EnumChoiceParameter<DATASET_TYPE> type = new EnumChoiceParameter<>("Dataset Type", DATASET_TYPE.values(), DATASET_TYPE.TRAIN).setHint("Puropose of dataset: training, test (loss computation during training), evaluation (metric computation)");
        SimpleListParameter<TextParameter> channels = new SimpleListParameter<>("Channel Names", channel)
                .setMinChildCount(1).unique(TextParameter::getValue).setChildrenNumber(1).setUnmutableIndex(0).setHint("Name of images / movies to consider within the dataset")
                .setNewInstanceConfigurationFunction((l,i,t)-> {if (i>0) t.setValue("");})
                .setLegacyInitializationValue(Collections.singletonList(channel)); // in case switch from mono to multichannnel -> keep the parametrization
        TextParameter label = new TextParameter("Label Name", "", false, false).setHint("Name of images / movies corresponding to labeled objects to consider within the dataset");
        SimpleListParameter<TextParameter> labels = new SimpleListParameter<>("Label Names", label)
                .unique(TextParameter::getValue).setHint("Name of images / movies corresponding to labels to consider within the dataset, usually used as input labels (depending on the application)");
        DLScalingParameter scaler = new DLScalingParameter("Intensity Scaling");
        SimpleListParameter<DLScalingParameter> scalers = new SimpleListParameter<>("Intensity Scaling", scaler)
            .setHint("Input channel scaling parameter (one per channel or one for all channels)")
            .addValidationFunction(TrainingConfigurationParameter.channelNumberValidation(false))
            .setNewInstanceNameFunction((l, idx) -> {
                SimpleListParameter<TextParameter> channelNames = l.getParent()==null?null:ParameterUtils.getParameterFromSiblings(SimpleListParameter.class, l, cn -> cn.getName().equals("Channel Names"));
                if ( channelNames != null && channelNames.getChildCount() > idx ) return channelNames.getChildAt(idx).getValue();
                else return "Channel "+idx;
            });
        BoundedNumberParameter concatProp = new BoundedNumberParameter("Concatenate Proportion", 5, 1, 0, null ).setHint("In case list contains several datasets, this allows to modulate the probability that a dataset is picked in a mini batch. <br /> e.g.: 0.5 means a batch has twice less chances to be picked from this dataset compared to 1.");
        ChoiceParameter loadInSharedMemory = new ChoiceParameter("Load in shared memory", new String[]{"true", "auto", "false"}, "auto", false).setHint("If true, the whole dataset will be loaded in shared memory, to improve access and memory management when using multiprocessing. <br/>Disable this option for large datasets that do not fit in shared memory. <br/>Amount of shared memory is set in the docker options. <br/> In auto mode, dataset is loaded only if Gb of shared memory for files smaller than 16Gb. When several datasets are concatenated, this test is performed independently for each dataset, so shared memory can be filled");

        final boolean multipleChannel, scaling, inputLabel;
        final GroupParameter dataAug;
        final Parameter[] otherParameters;
        protected DatasetParameter(String name, boolean multipleChannel, boolean inputLabel, boolean scaling, Parameter[] dataAugParameters, Parameter[] otherParameters){
            super(name);
            path.setGetRefPathFunction(p -> refPathFun == null ? null : refPathFun.get());
            this.multipleChannel=multipleChannel;
            this.otherParameters= otherParameters!=null ? otherParameters : new Parameter[0];
            this.children = new ArrayList<>();
            children.add(path);
            if (multipleChannel) children.add(channels);
            else children.add(channel);
            this.inputLabel = inputLabel;
            if (inputLabel) children.add(labels);
            children.add(keyword);
            children.add(type);
            children.add(concatProp);
            children.add(loadInSharedMemory);
            this.scaling = scaling;
            if (scaling) {
                if (multipleChannel) children.add(scalers);
                else children.add(scaler);
            }
            children.addAll(Arrays.asList(this.otherParameters));
            if (dataAugParameters != null) {
                dataAug = new GroupParameter("Data Augmentation", ParameterUtils.duplicateArray(dataAugParameters));
                children.add(dataAug);
            } else dataAug = null;
            initChildList();
            scalers.setChildrenNumber(1);
        }

        public int getChannelNumber() {
            if (multipleChannel) return channels.getChildCount();
            else return 1;
        }

        public int getLabelNumber() {
            if (inputLabel) return labels.getChildCount();
            else return 0;
        }

        public DLScalingParameter getScalingParameter(int channel) {
            if (multipleChannel) return scalers.getChildAt(channel);
            else return scaler;
        }

        public void setRefPathFun(Supplier<Path> refPathFun) {
            this.path.setRefPathFunction(refPathFun);
        }

        public DatasetParameter setFilePath(String path) {
            this.path.setSelectedFilePath(path);
            return this;
        }

        public String getFilePath() {
            return this.path.getFirstSelectedFilePath();
        }

        public List<Parameter> getDataAugmentationParameters() {
            return dataAug != null ? Collections.unmodifiableList(dataAug.children) : Collections.emptyList();
        }

        @Override
        public DatasetParameter duplicate() {
            DatasetParameter res = new DatasetParameter(name, multipleChannel, inputLabel, scaling, dataAug!=null ? ParameterUtils.duplicateArray(dataAug.children.toArray(new Parameter[0])) : null, ParameterUtils.duplicateArray(otherParameters));
            ParameterUtils.setContent(res.children, children);
            transferStateArguments(this, res);
            return res;
        }
        @Override
        public JSONObject getPythonConfiguration() {
            JSONObject res = new JSONObject();
            if (path.selectedFiles.length>0) res.put("path", FileIO.toPortablePath(path.selectedFiles[0])); // relative path if possible, '/' separator
            if (multipleChannel) {
                if (channels.getChildCount()>1) res.put("channel_name", channels.toJSONEntry());
                else res.put("channel_name", channels.getChildAt(0).toJSONEntry()); // retro compatibility
            } else res.put("channel_name", channel.toJSONEntry());
            if (inputLabel) res.put("label_name", labels.toJSONEntry());
            res.put("keyword", keyword.toJSONEntry());
            res.put("type", type.toJSONEntry());
            res.put("concat_proportion", concatProp.toJSONEntry());
            res.put("shared_memory", loadInSharedMemory.toJSONEntry());
            PythonConfiguration.putParameters(this.otherParameters, res);
            JSONObject dataAug = new JSONObject();
            res.put("data_augmentation", dataAug);
            if (scaling) {
                String sp_key = scaler.getPythonConfigurationKey(); // same for 1 or several channels
                if (multipleChannel) {
                    if (scalers.getChildCount()>1) dataAug.put(sp_key, scalers.getPythonConfiguration());
                    else dataAug.put(sp_key, scalers.getChildAt(0).getPythonConfiguration()); // retro compatibility
                } else {
                    dataAug.put(sp_key, scaler.getPythonConfiguration());
                }
            }
            if (this.dataAug!=null) PythonConfiguration.putParameters(this.dataAug.children, dataAug);
            return res;
        }
        @Override
        public String getPythonConfigurationKey() {return null;}
        @Override
        public String toString() {
            return getName()
                + (path.getFirstSelectedFilePath()==null ? "" : ": " + new File(path.getFirstSelectedFilePath()).getName()) +
                (keyword.getValue().isEmpty()? "" : " @"+keyword.getValue());
        }

        @Override
        public boolean isActivated() {
            return activated;
        }
        boolean activated=true;
        @Override
        public void setActivated(boolean activated) {
            this.activated = activated;
        }
        @Override
        public JSONArray toJSONEntry() {
            JSONArray res = super.toJSONEntry();
            if (!activated) Deactivable.appendActivated(res, false);
            return res;
        }
        @Override
        public void initFromJSONEntry(Object entry) {
            this.activated = Deactivable.getActivated(entry);
            entry = Deactivable.copyAndRemoveActivatedPropertyIfNecessary(entry);
            super.initFromJSONEntry(entry);
        }
    }

    public static class RandomTilingParameter extends GroupParameterAbstract<RandomTilingParameter> implements PythonConfiguration {
        EnumChoiceParameter<TILE_NUMBER_MODE> tileNumberMode = new EnumChoiceParameter<>("Tile Number Mode", TILE_NUMBER_MODE.values(), TILE_NUMBER_MODE.AUTOMATIC).setHint("Tile number determination: constant or depending on image size");
        BoundedNumberParameter nTiles = new BoundedNumberParameter("Tile Number", 0, 0, 1, null ).setHint("Number of tiles.");
        BoundedNumberParameter tileOverlapFraction = new BoundedNumberParameter("Tile Overlap Fraction", 5, 0.3, 0, 1);
        BooleanParameter anchorPoint = new BooleanParameter("Anchor Point", false).setHint("If true, an anchor point that will be included in all tiles will be defined as the average coordinated of the selected mask along all axis.");
        IntegerParameter anchorPointMaskIdx = new IntegerParameter("Mask Idx", -1).setLowerBound(0).setHint("Index of mask that defines the anchor point.");
        ConditionalParameter<Boolean> anchorPointCond = new ConditionalParameter<>(anchorPoint).setActionParameters(true, anchorPointMaskIdx);
        ConditionalParameter<TILE_NUMBER_MODE> tileNumberModeCond = new ConditionalParameter<>(tileNumberMode).setActionParameters(TILE_NUMBER_MODE.CONSTANT, nTiles, anchorPointCond).setActionParameters(TILE_NUMBER_MODE.AUTOMATIC, tileOverlapFraction);
        IntervalParameter zoomRange = new IntervalParameter("Zoom Range", 5, 1/4, 4, 1/1.1, 1.1).setHint("Interval for random zoom range; a value &lt; 1 zoom out. <br/>Zoom is randomized for each axis and aspect ratio can be limited by the aspect ratio parameter");
        IntervalParameter aspectRatioRange = new IntervalParameter("Aspect Ratio Range", 5, 1/2, 2, 1/1.1, 1.1).setHint("Interval that limits aspect ratio when zooming in/out");
        BoundedNumberParameter zoomProba = new BoundedNumberParameter("Zoom Probability", 5, 0.25, 0, 1).setHint("Probability to perform random zoom. 0 : tiles are never zoom, 1: tiles are always zoomed");
        ArrayNumberParameter jitter = InputShapesParameter.getInputShapeParameter(false, true, new int[]{10, 10}, null)
            .setMaxChildCount(3)
            .setName("Jitter Shape").setHint("Random jitter between different time points for timelapse dataset, in pixels. Allows for instance to improve robustness to lack of microscope stage stability");
        BooleanParameter randomStride = new BooleanParameter("Random Stride", true).setHint("Random spacing between tiles");
        BooleanParameter performAug = new BooleanParameter("Perform Augmentation", true).setHint("Tiles are randomly flipped and 90° rotated");
        BooleanParameter augRotate = new BooleanParameter("Augmentation Rotate", true).setHint("If false, tiles are only flipped during random rotate");
        ConditionalParameter<Boolean> performAugCond = new ConditionalParameter<>(performAug).setActionParameters(true, augRotate);
        BoundedNumberParameter interpolationOrder = new BoundedNumberParameter("Interpolation Order", 0, 1, 0, 5).setHint("The order of the spline interpolation for zoom in / zoom out");
        boolean constant, allowJitter;
        public RandomTilingParameter(String name) {
            super(name);
            this.children = new ArrayList<>();
            setConstant(false, true);
            jitter.addValidationFunction( a -> {
                GlobalDatasetParameters gdp = ParameterUtils.getFirstParameterFromParents(GlobalDatasetParameters.class, a, true);
                if (gdp != null) return a.getArrayInt().length == gdp.inputShape.getArrayInt().length;
                else return true;
            });
        }

        public RandomTilingParameter setConstant(boolean constant, boolean allowJitter) {
            children.clear();
            this.constant = constant;
            this.allowJitter = allowJitter;
            if (constant) {
                children.add(tileNumberModeCond);
                children.add(performAugCond);
                if (allowJitter) children.add(jitter);
                zoomRange.setValues(1, 1);
                aspectRatioRange.setValues(1, 1);
                jitter.setValue(0, 0);
                randomStride.setValue(false);
                performAug.setValue(false);
                tileNumberMode.setSelectedEnum(TILE_NUMBER_MODE.CONSTANT);
                nTiles.setValue(1);
            } else {
                children.add(tileNumberModeCond);
                children.add(zoomRange);
                children.add(aspectRatioRange);
                children.add(zoomProba);
                if (allowJitter) children.add(jitter);
                children.add(performAugCond);
                children.add(randomStride);
                children.add(interpolationOrder);
            }
            initChildList();
            return this;
        }

        public RandomTilingParameter setTileNumberMode(TILE_NUMBER_MODE mode, int defaultTileNumber, double defaultTileOverlapFraction) {
            tileNumberMode.setSelectedEnum(mode);
            nTiles.setValue(defaultTileNumber);
            this.tileOverlapFraction.setValue(defaultTileOverlapFraction);
            return this;
        }

        @Override
        public RandomTilingParameter duplicate() {
            RandomTilingParameter res = new RandomTilingParameter(name).setConstant(constant, allowJitter);
            ParameterUtils.setContent(res.children, children);
            transferStateArguments(this, res);
            res.anchorPointMaskIdx.setHint(anchorPointMaskIdx.getHintText());
            return res;
        }
        @Override
        public void setContentFrom(Parameter other) {
            super.setContentFrom(other);
            anchorPointMaskIdx.setHint((((RandomTilingParameter)other).anchorPointMaskIdx).getHintText());
        }

        public RandomTilingParameter appendAnchorMaskIdxHint(String hint) {
            anchorPointMaskIdx.setHint(anchorPointMaskIdx.getHintText() + "<br/>" + hint);
            return this;
        }

        @Override
        public String getPythonConfigurationKey() {return "tiling_parameters";}
        @Override
        public Object getPythonConfiguration() {
            JSONObject json = new JSONObject();
            switch (tileNumberMode.getValue()) {
                case AUTOMATIC:
                default:
                    json.put("tile_overlap_fraction", tileOverlapFraction.getDoubleValue());
                    break;
                case CONSTANT:
                    json.put("n_tiles", nTiles.getIntValue());
                    if (anchorPoint.getSelected()) json.put("anchor_point_mask_idx", anchorPointMaskIdx.getIntValue());
            }
            if (allowJitter) json.put("random_channel_jitter_shape", jitter.toJSONEntry());
            json.put(toSnakeCase(performAug.getName()), performAug.toJSONEntry());
            json.put(toSnakeCase(augRotate.getName()), augRotate.toJSONEntry());
            if (!constant) {
                for (Parameter p : new Parameter[]{zoomRange, aspectRatioRange, zoomProba, randomStride, interpolationOrder}) {
                    json.put(toSnakeCase(p.getName()), p.toJSONEntry());
                }
            }
            return json;
        }
    }
    public enum RESIZE_OPTION {RANDOM_TILING, CONSTANT_SIZE, CONSTANT_TILING} // PAD, RESAMPLE
    public static class InputSizerParameter extends ConditionalParameterAbstract<RESIZE_OPTION, InputSizerParameter> implements PythonConfiguration {
        RandomTilingParameter randomTiling = new RandomTilingParameter("Tiling");
        RandomTilingParameter constantTiling = new RandomTilingParameter("Tiling").setConstant(true, false);
        public InputSizerParameter(String name) {
            this(name, RESIZE_OPTION.CONSTANT_SIZE);
        }
        public InputSizerParameter(String name, RESIZE_OPTION defaultOption) {
            this(name, defaultOption, RESIZE_OPTION.values());
        }
        public InputSizerParameter(String name, RESIZE_OPTION defaultOption, RESIZE_OPTION... supportedOptions) {
            super(new EnumChoiceParameter<>(name, supportedOptions, defaultOption));
            setActionParameters(RESIZE_OPTION.RANDOM_TILING, randomTiling.getChildren());
            setActionParameters(RESIZE_OPTION.CONSTANT_TILING, constantTiling.getChildren());
        }

        public InputSizerParameter appendAnchorMaskIdxHint(String hint) {
            randomTiling.appendAnchorMaskIdxHint(hint);
            constantTiling.appendAnchorMaskIdxHint(hint);
            return this;
        }

        @Override
        public String getPythonConfigurationKey() {
            switch (getActionValue()) {
                case RANDOM_TILING:
                    return randomTiling.getPythonConfigurationKey();
                case CONSTANT_TILING:
                    return constantTiling.getPythonConfigurationKey();
                case CONSTANT_SIZE:
                default:
                    return "constant_size";
            }
        }
        @Override
        public Object getPythonConfiguration() {
            switch (getActionValue()) {
                case RANDOM_TILING:
                    return randomTiling.getPythonConfiguration();
                case CONSTANT_TILING:
                    return constantTiling.getPythonConfiguration();
                case CONSTANT_SIZE:
                default:
                    return "true";
            }
        }
        @Override
        public void setContentFrom(Parameter other) {
            super.setContentFrom(other);
            if (other instanceof InputSizerParameter) {
                EnumChoiceParameter<RESIZE_OPTION> otherChoice = (EnumChoiceParameter<RESIZE_OPTION>)((InputSizerParameter)other).action;
                EnumChoiceParameter<RESIZE_OPTION> thisChoice = (EnumChoiceParameter<RESIZE_OPTION>)action;
                thisChoice.setEnumChoiceList(otherChoice.enumChoiceList);
            }
        }
    }

    public static class CategoryLossParameter extends GroupParameterAbstract<CategoryLossParameter> implements PythonConfiguration {
        FloatParameter weightPowerLaw = new FloatParameter("Weight Power Law", 1).setLowerBound(0).setUpperBound(1).setHint("Class imbalance correction is corrected by applying inverse class frequency weights. This power law is applied to those weights to limit them. Value=1 means weights are inverse frequency. Value below 1: Power law applied to inverse class frequency weight, in order to limits them");
        FloatParameter maxWeight = new FloatParameter("Max Weight", 0).setLowerBound(0).setHint("Limits the weights that correct class imbalance. 0 = no limit");
        FloatParameter focalWeight = new FloatParameter("Focal Weight", 0).setLowerBound(0).setUpperBound(5).setHint("<strong>focal_weight (γ):</strong> Focusing parameter (γ ≥ 0). Controls hard example emphasis.<br>" +
                "<ul>" +
                "    <li><strong>γ=0.0</strong> → standard cross entropy (no focal effect)</li>" +
                "    <li><strong>γ=1.0</strong> → mild focus on hard examples</li>" +
                "    <li><strong>γ=2.0</strong> → standard focal</li>" +
                "    <li><strong>γ=5.0</strong> → extreme focus (for very imbalanced data)</li>" +
                "</ul>");
        FloatParameter temperature = new FloatParameter("Temperature", 0).setLowerBound(0).setUpperBound(0.999).setHint(
                "<strong>Temperature (t):</strong> Tempering parameter (t &ge; 1). Replaces log(p) with " +
                "a tempered logarithm whose gradient is p<sup>t-1</sup> instead of 1/p, bounding the " +
                "loss and gradient on confident-wrong / hard pixels (loss &rarr; 1/t as p&rarr;0). " +
                "Reduces gradient spikes from ambiguous or mislabeled examples and adds robustness to " +
                "label noise.<br>" +
                "<ul>" +
                "    <li><strong>t=0.0</strong> &rarr; standard cross entropy (log, unbounded gradient)</li>" +
                "    <li><strong>t=0.1</strong> &rarr; moderate bounding (loss capped at -10)</li>" +
                "    <li><strong>t=0.5+</strong> &rarr; strong bounding (loss capped at -2, very stable, may slow learning)</li>" +
                "</ul>");
        FloatParameter pseudoHuber = new FloatParameter("Pseudo Huber", 0).setLowerBound(0).setUpperBound(1);
        FloatParameter labelSmoothing = new FloatParameter("Label Smoothing", 0).setLowerBound(0).setUpperBound(0.5).setHint(
                "Effect: y<sub>smooth</sub> = y * (1-&epsilon;) + &epsilon;/K <br>where K = num_classes<br><br>" +
                        "<strong>Benefits:</strong><br>" +
                        "<ul>" +
                        "    <li>Prevents overconfidence (probabilities ≠ 0 or 1)</li>" +
                        "    <li>Improves calibration (predicted probs match true frequencies)</li>" +
                        "    <li>Acts as regularization (reduces overfitting)</li>" +
                        "    <li>Better generalization on test data</li>" +
                        "</ul>" +
                        "<strong>When useful:</strong><br>" +
                        "<ul>" +
                        "    <li>Models prone to overconfidence</li>" +
                        "    <li>Limited training data</li>" +
                        "    <li>Noisy labels</li>" +
                        "    <li>When calibration matters (e.g., medical, finance)</li>" +
                        "</ul>" +
                        "<strong>Trade-offs:</strong><br>" +
                        "<ul>" +
                        "    <li>May slightly hurt training accuracy</li>" +
                        "    <li>Improves test accuracy & calibration</li>" +
                        "    <li>Can conflict with focal loss (both modify targets)</li>" +
                        "</ul>"
        );
        BooleanParameter classBalancedLossMasking = new BooleanParameter("Class Balanced Loss Masking", false);
        final String configName;
        final boolean useTemperature, usePseudoHuber, useLabelSmoothing, useClassBalancedLossMasking;
        public CategoryLossParameter(String name, boolean temperature, boolean pseudoHuber, boolean labelSmoothing, boolean classBalancedLossMasking) {
            this(name, PythonConfiguration.toSnakeCase(name), temperature, pseudoHuber, labelSmoothing, classBalancedLossMasking);
        }

        public CategoryLossParameter(String name, String configName, boolean temperature, boolean pseudoHuber, boolean labelSmoothing, boolean classBalancedLossMasking) {
            super(name);
            this.useLabelSmoothing = labelSmoothing;
            this.useTemperature = temperature;
            this.usePseudoHuber = pseudoHuber;
            this.useClassBalancedLossMasking = classBalancedLossMasking;
            List<Parameter> params = new ArrayList<>();
            params.add(weightPowerLaw); params.add(maxWeight); params.add(focalWeight);
            if (labelSmoothing) params.add( this.labelSmoothing);
            if (temperature) params.add( this.temperature);
            if (pseudoHuber) params.add( this.pseudoHuber);
            if (classBalancedLossMasking) params.add( this.classBalancedLossMasking);
            this.setChildren(params);
            this.configName = configName;
        }

        @Override
        public CategoryLossParameter duplicate() {
            CategoryLossParameter res = new CategoryLossParameter(name, configName, this.useTemperature, this.usePseudoHuber, this.useLabelSmoothing, this.useClassBalancedLossMasking);
            ParameterUtils.setContent(res.children, children);
            transferStateArguments(this, res);
            return res;
        }

        @Override
        public String getPythonConfigurationKey() {return configName;}

    }

    public static <T extends ListParameter> Predicate<T> channelNumberValidation(boolean allowOneForAll) {
        return p -> {
            if (allowOneForAll && p.getChildCount() == 1) return true;
            if (p.getParent() instanceof DatasetParameter) {
                return p.getChildCount() == ((DatasetParameter)p.getParent()).getChannelNumber();
            } else return true;
        };
    }
    public static ActivationParameter getActivationParameter() {
        return new ActivationParameter();
    }

    enum ACTIVATION_FUNCTION {ReLU, Leaky_ReLU, CReLU, SCReLU, DSCReLU, ELU, GELU, SiLU}
    public static class ActivationParameter extends ConditionalParameterAbstract<ACTIVATION_FUNCTION, ActivationParameter> implements PythonConfiguration{
        IntegerParameter cap = new IntegerParameter("Cap", 32).setLowerBound(1).setHint("<b>Cap</b> — upper bound of the activation output. The output is limited to the\n" +
                "  range [0, Cap]. Bounding the activations keeps their magnitude under control and\n" +
                "  prevents numerical overflow in mixed / half precision (fp16), especially in deep\n" +
                "  networks.<br><br>\n" +
                "\n" +
                "  The Cap is a bound, <i>not</i> a capacity knob: increasing it does not necessarily\n" +
                "  make the network more expressive. Empirically there is a sweet spot &mdash; too\n" +
                "  small a Cap throttles the usable range and hurts accuracy, while too large a Cap\n" +
                "  weakens the overflow protection without any gain (and can be slightly worse). It\n" +
                "  is worth tuning. Typical values: 16&ndash;48.");
        FloatParameter beta = new FloatParameter("Beta", 0.03).setLowerBound(0).setUpperBound(1).setHint("<b>Beta</b> — controls how much the cap is smoothed (and, for the doubly-smooth\n" +
                "  variant, also how much the corner at 0 is smoothed). The smooth transition is a\n" +
                "  SmeLU shoulder (Smooth ReLU; Shamir&nbsp;et&nbsp;al., 2020,\n" +
                "  arXiv:2010.09931).<br><br>\n" +
                "\n" +
                "  Here <b>beta</b> is the smoothing half-width expressed as a <i>fraction of the\n" +
                "  Cap</i>: each corner is rounded over a region of width &plusmn;(beta &times; Cap).\n" +
                "  <b>Note:</b> this is <i>not</i> the usual &beta; of the original SmeLU, which is\n" +
                "  the <i>absolute</i> half-width. Normalizing by the Cap here makes the activation's\n" +
                "  shape independent of the Cap value (the curve simply scales with the Cap), so\n" +
                "  beta and Cap can be tuned independently.<br><br>\n" +
                "\n" +
                "  Smaller beta &rarr; sharper, closer to a hard cap. Larger beta &rarr; gentler,\n" +
                "  wider smoothing (better gradient flow near the corner, but less plateau where the\n" +
                "  slope is exactly 1). Only used by the smooth capped variants; ignored by the hard\n" +
                "  capped variant. Typical values: 0.02&ndash;0.05.");

        public ActivationParameter() {
            super(new EnumChoiceParameter<>("Activation Function", ACTIVATION_FUNCTION.values(), ACTIVATION_FUNCTION.ReLU));
            this.setActionParameters(ACTIVATION_FUNCTION.CReLU, cap);
            this.setActionParameters(ACTIVATION_FUNCTION.SCReLU, cap, beta);
            this.setActionParameters(ACTIVATION_FUNCTION.DSCReLU, cap, beta);
            this.setHint("<b>Activation function</b> — non-linearity applied after each convolution.\n" +
                    "  \"Capped\" variants bound their output, which prevents numerical overflow in\n" +
                    "  mixed / half precision (fp16).\n" +
                    "  <ul>\n" +
                    "    <li><b>ReLU</b>: max(0, x). Fast and standard, but unbounded (fp16 overflow\n" +
                    "        risk) and units can \"die\" (zero gradient for negative inputs).</li>\n" +
                    "    <li><b>Leaky_ReLU</b>: like ReLU but with a small slope for negative inputs, so\n" +
                    "        units never fully die. Still unbounded.</li>\n" +
                    "    <li><b>CReLU</b>: Capped ReLU &mdash; ReLU clamped to [0, Cap]. Bounds the output\n" +
                    "        (fp16-safe), but with a hard corner at the cap.</li>\n" +
                    "    <li><b>SCReLU</b>: Smooth Capped ReLU &mdash; the upper cap is rounded with a\n" +
                    "        SmeLU shoulder (Smooth ReLU; Shamir&nbsp;et&nbsp;al., 2020,\n" +
                    "        arXiv:2010.09931) instead of a hard corner, giving smoother gradient flow\n" +
                    "        near the cap.</li>\n" +
                    "    <li><b>DSCReLU</b>: Doubly Smooth Capped ReLU &mdash; smoothed with SmeLU\n" +
                    "        shoulders (Shamir&nbsp;et&nbsp;al., 2020) at <i>both</i> ends (at 0 and at\n" +
                    "        the cap). Bounded, no dead units, stable gradients. <b>Recommended\n" +
                    "        default.</b></li>\n" +
                    "    <li><b>ELU</b>: smooth, allows small negative outputs (closer to zero-mean);\n" +
                    "        unbounded on the positive side.</li>\n" +
                    "    <li><b>GELU</b>: smooth, self-gating; popular in transformers. Unbounded.</li>\n" +
                    "    <li><b>SiLU</b>: x &middot; sigmoid(x) (a.k.a. swish); smooth and self-gating.\n" +
                    "        Unbounded.</li>\n" +
                    "  </ul>\n" +
                    "  The capped variants (CReLU, SCReLU, DSCReLU) expose <b>Cap</b> &mdash; and the\n" +
                    "  smooth ones also <b>Beta</b> &mdash; as sub-parameters.");
        }

        @Override
        public String getPythonConfigurationKey() {
            return "activation";
        }

        @Override
        public Object getPythonConfiguration() {

            switch (getActionValue()) {
                case CReLU:
                    return "crelu" + cap.getIntValue();
                case SCReLU:
                case DSCReLU:
                    String betaS = String.valueOf(beta.getValue().floatValue());
                    betaS = beta.getValue().floatValue() < 1 && beta.getValue().floatValue() > 0 ? "b0"+ betaS.substring(2) : "b"+betaS;
                    return getActionValue().toString().toLowerCase() + cap.getIntValue()+betaS;
                default:
                    return getActionValue().toString().toLowerCase();
            }
        }

        @Override
        public void setContentFrom(Parameter other) {
            if (other instanceof ChoiceParameter) {
                String choice = ((ChoiceParameter)other).getValue();
                ACTIVATION_FUNCTION act = ACTIVATION_FUNCTION.valueOf(choice);
                if (act != null) this.setActionValue(act);
                else throw new IllegalArgumentException("Invalid activation parameter type");
            } else super.setContentFrom(other);
        }

    }

    public static IntegerParameter getGradientAccumulationSteps() {
        return new IntegerParameter("Gradient Accumulation Steps", 1).setLowerBound(1)
                .setHint("Accumulate gradients over N forward/backward passes before performing a single weight update. " +
                        "<br>This effectively simulates a larger batch size (<em>batch_size × N</em>) while keeping memory usage constant, but increases training time per update. " +
                        "<br>Useful for training with large batch sizes on memory-constrained GPUs.");
    }
}
