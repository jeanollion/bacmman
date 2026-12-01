package bacmman.ui.gui.configurationIO;

import bacmman.github.gist.GistConfiguration;
import bacmman.github.gist.GistDLModel;
import bacmman.github.gist.GistRepository;
import bacmman.github.gist.LinkCheck;
import bacmman.ui.logger.ProgressDisplay;
import org.json.simple.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.*;
import java.awt.*;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Before a configuration is stored in a repository: links that the users of this repository cannot read (configurations and DL model files of a local repository, for a configuration stored on GitHub or GitLab) can be replaced by a copy in the repository, by an existing item of the repository, or removed (configuration blocks only)
 */
public class LinkCheckDialog {
    static final Logger logger = LoggerFactory.getLogger(LinkCheckDialog.class);

    public enum ACTION {COPY, EXISTING, UNLINK, KEEP}

    static String label(ACTION a, LinkCheck.KIND kind) {
        return label(a, kind, false);
    }

    static String label(ACTION a, LinkCheck.KIND kind, boolean relative) {
        return label(a, kind, relative ? "dataset" : null);
    }

    static String label(ACTION a, LinkCheck.KIND kind, String relativeTo) {
        boolean relative = relativeTo != null;
        boolean model = LinkCheck.KIND.DL_MODEL.equals(kind);
        switch (a) {
            case COPY: return model ? "Copy the model (uploads the weights)" : "Copy to the repository";
            case EXISTING: return model ? "Use an existing model" : "Use an existing configuration";
            case UNLINK: return "Unlink (keep the content)";
            case KEEP:
            default: return relative ? "Keep the link (relative to the " + relativeTo + ")" : "Keep the link";
        }
    }

    public static class Result {
        public final boolean cancelled;
        public final int copied; // number of configurations or models copied to the repository
        Result(boolean cancelled, int copied) {
            this.cancelled = cancelled;
            this.copied = copied;
        }
    }

    static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /**
     * An item of the target repository the blocks can be linked to
     */
    static class Candidate {
        final String label, link, folder, name, itemId;
        List<String> copiedFrom = Collections.emptyList(); // DL models: links to the model files the model was copied from
        Candidate(String folder, String name, String link, String itemId) {
            this.folder = folder;
            this.name = name;
            this.label = folder + "/" + name;
            this.link = link;
            this.itemId = itemId;
        }
        @Override public String toString() {return label;}
    }

    static class Option {
        final ACTION action;
        final String label;
        Option(ACTION action, LinkCheck.KIND kind) {
            this(action, kind, false);
        }
        Option(ACTION action, LinkCheck.KIND kind, boolean relative) {
            this(action, kind, relative ? "dataset" : null);
        }
        Option(ACTION action, LinkCheck.KIND kind, String relativeTo) {
            this(action, label(action, kind, relativeTo));
        }
        Option(ACTION action, String label) {
            this.action = action;
            this.label = label;
        }
        @Override public String toString() {return label;}
    }

    static class Row {
        final LinkCheck.Link link;
        final JComboBox<Option> action;
        final JComboBox<Candidate> existing;
        final String relativeLink; // link relative to the dataset folder, if the link is kept, or null
        final Candidate same; // model of the repository whose model file is the linked model file (checked without request), or null
        Row(LinkCheck.Link link, List<Candidate> candidates, GistRepository target, java.nio.file.Path relativeBase, String baseName) {
            boolean localTarget = GistRepository.TYPE.LOCAL.equals(target.getType());
            this.link = link;
            String rel = relativeBase == null ? null : ("local library".equals(baseName) ? bacmman.github.gist.LocalLinks.relativizeToLibrary(link.url, relativeBase) : bacmman.github.gist.LocalLinks.relativize(link.url, relativeBase));
            this.relativeLink = rel != null && bacmman.github.gist.LocalLinks.isRelative(rel) ? rel : null;
            existing = new JComboBox<>(candidates.toArray(new Candidate[0]));
            String previousId = link.getPreviousCopyId();
            Candidate previous = previousId == null ? null : candidates.stream().filter(c -> previousId.equals(c.itemId)).findFirst().orElse(null);
            String folder = null, name = null;
            if (link.getLinkedConfiguration() != null) {
                folder = link.getLinkedConfiguration().folder();
                name = link.getLinkedConfiguration().name();
            } else if (link.getModel() != null) {
                folder = link.getModel().folder;
                name = link.getModel().name;
            }
            String f = folder, n = name;
            Candidate sameName = f == null ? null : candidates.stream().filter(c -> f.equals(c.folder) && n.equals(c.name)).findFirst().orElse(null);
            if (sameName == null && link.getLocalFile() != null) { // model file of the dataset: model of the repository with the same name
                String fileName = modelName(link.getLocalFile());
                sameName = candidates.stream().filter(c -> fileName.equalsIgnoreCase(c.name)).findFirst().orElse(null);
            }
            if (previous != null) existing.setSelectedItem(previous);
            else if (sameName != null) existing.setSelectedItem(sameName);
            boolean model = LinkCheck.KIND.DL_MODEL.equals(link.kind);
            same = model ? candidates.stream().filter(c -> c.copiedFrom.stream().anyMatch(u -> GistConfiguration.sameLink(u, link.url)) || LinkCheck.sameModelFile(link, target, c.link)).findFirst().orElse(null) : null;
            if (same != null) existing.setSelectedItem(same);
            List<Option> options = new ArrayList<>();
            if (link.canCopy()) options.add(localTarget && model ? new Option(ACTION.COPY, link.isRemote() ? "Copy the model (downloads the weights)" : "Copy the model (copies the weights)") : new Option(ACTION.COPY, link.kind));
            if (!candidates.isEmpty()) options.add(new Option(ACTION.EXISTING, link.kind));
            if (!model) options.add(new Option(ACTION.UNLINK, link.kind)); // a DL model parameter cannot be unlinked: the model could not be downloaded
            Option keep = new Option(ACTION.KEEP, link.kind, relativeLink != null ? baseName : null);
            if (link.getLocalFile() != null) keep = new Option(ACTION.KEEP, "Do not store the model (no link)");
            options.add(keep);
            action = new JComboBox<>(options.toArray(new Option[0]));
            // default: links relative to the dataset are kept (users with the same folder layout can use them). Otherwise: the copy made previously or an item with the same name; configurations are copied, models are not (the weights are large): the link is kept
            if (same != null) setAction(ACTION.EXISTING); // the model is already in the repository
            else if (localTarget && model && link.isRemote()) setAction(ACTION.KEEP); // models of remote repositories: the link can be kept (users of the library can download them)
            else if (localTarget && model && link.canCopy()) setAction(previous != null || sameName != null ? ACTION.EXISTING : ACTION.COPY); // a library contains the models it uses
            else if (relativeLink != null) setAction(ACTION.KEEP);
            else if (previous != null || (model && sameName != null)) setAction(ACTION.EXISTING);
            else if (!model && link.canCopy()) setAction(ACTION.COPY);
            else setAction(model ? ACTION.KEEP : ACTION.UNLINK);
            action.addActionListener(e -> updateEnabled());
            updateEnabled();
        }
        ACTION getAction() {
            Option o = (Option) action.getSelectedItem();
            return o == null ? null : o.action;
        }
        void updateEnabled() {
            existing.setEnabled(ACTION.EXISTING.equals(getAction()));
        }
        void setAction(ACTION a) {
            for (int i = 0; i < action.getItemCount(); ++i) if (action.getItemAt(i).action.equals(a)) {
                action.setSelectedIndex(i);
                return;
            }
        }
    }

    /**
     * Checks the links of a configuration before it is stored in {@param target}, and lets the user choose how to replace the links that the users of {@param target} cannot read. {@param content} is modified accordingly
     * @param type type of the configuration
     * @return the result: cancelled if the configuration must not be stored
     */
    public static Result check(JSONObject content, GistConfiguration.TYPE type, GistRepository target, Component parent, ProgressDisplay pcb) {
        return check(content, type, target, parent, pcb, null);
    }

    /**
     * @param relativeBase dataset folder the configuration comes from, or null. Links that are kept are stored relative to it (when a relative path exists): users who keep the same folder layout around their datasets can use them
     */
    public static Result check(JSONObject content, GistConfiguration.TYPE type, GistRepository target, Component parent, ProgressDisplay pcb, java.nio.file.Path relativeBase) {
        return check(content, type, target, parent, pcb, relativeBase, "dataset");
    }

    /**
     * @param baseName what {@param relativeBase} is, displayed to the user: "dataset" or "local library"
     */
    public static Result check(JSONObject content, GistConfiguration.TYPE type, GistRepository target, Component parent, ProgressDisplay pcb, java.nio.file.Path relativeBase, String baseName) {
        return check(content, type, target, parent, pcb, relativeBase, baseName, null);
    }

    /**
     * @param datasetDir folder of the dataset the configuration comes from, or null: model files of DL model parameters without link can be stored in the repository
     * When {@param target} is a local repository (library), the DL models of other local repositories and the model files of the dataset are copied to the library (by default), so that the library contains the models it uses. Links to models of remote repositories are kept
     */
    public static Result check(JSONObject content, GistConfiguration.TYPE type, GistRepository target, Component parent, ProgressDisplay pcb, java.nio.file.Path relativeBase, String baseName, java.nio.file.Path datasetDir) {
        return check(content, type, target, parent, pcb, relativeBase, baseName, datasetDir, null);
    }

    /**
     * @param decided links already presented to the user (e.g. when the configuration was copied to the library): not presented again. Receives the links presented by this check
     */
    public static Result check(JSONObject content, GistConfiguration.TYPE type, GistRepository target, Component parent, ProgressDisplay pcb, java.nio.file.Path relativeBase, String baseName, java.nio.file.Path datasetDir, java.util.Set<String> decided) {
        if (baseName == null) baseName = "dataset";
        final String bn = baseName;
        if (content == null || target == null) return new Result(false, 0);
        boolean localTarget = GistRepository.TYPE.LOCAL.equals(target.getType());
        List<LinkCheck.Link> links = LinkCheck.unreachableLinks(content, type, target, datasetDir);
        if (decided != null) {
            links.removeIf(l -> decided.contains(l.url));
            for (LinkCheck.Link l : links) decided.add(l.url);
        }
        if (links.isEmpty()) return new Result(false, 0);
        DLModelsLibrary openLibrary = bacmman.ui.GUI.hasInstance() ? bacmman.ui.GUI.getInstance().getDLModelLibraryIfOpen() : null;
        if (openLibrary != null) for (LinkCheck.Link l : links) { // DL model of the library window that uses the model file (already listed: no request): its folder, name and metadata are proposed
            if (LinkCheck.KIND.DL_MODEL.equals(l.kind) && l.getModel() == null && l.getLocalFile() == null) l.setModel(openLibrary.findModelUsingFile(l.url));
        }
        // items of the target repository
        List<GistConfiguration> configurations = links.stream().anyMatch(l -> LinkCheck.KIND.CONFIGURATION.equals(l.kind)) ? GistConfiguration.getConfigurations(target, pcb) : Collections.emptyList();
        List<GistDLModel> models = Collections.emptyList();
        if (links.stream().anyMatch(l -> LinkCheck.KIND.DL_MODEL.equals(l.kind))) {
            try {
                models = GistDLModel.list(target);
            } catch (IOException e) {
                logger.debug("Could not list DL models of {}", target, e);
            }
        }
        List<Candidate> modelCandidates = models.stream().filter(m -> m.getModelURL() != null)
                .map(m -> {
                    Candidate c = new Candidate(m.folder, m.name, m.getModelLink(), modelFileId(m, target));
                    c.copiedFrom = m.getCopiedFrom();
                    return c;
                }).collect(Collectors.toList());
        List<Row> rows = new ArrayList<>();
        for (LinkCheck.Link l : links) {
            List<Candidate> candidates = LinkCheck.KIND.DL_MODEL.equals(l.kind) ? modelCandidates : configurations.stream()
                    .filter(g -> l.getType() == null || Objects.equals(g.getType(), l.getType()))
                    .map(g -> new Candidate(g.folder(), g.name(), GistConfiguration.storedLink(target.toURL(g.getID()), target, false), g.getID())).collect(Collectors.toList());
            rows.add(new Row(l, candidates, target, relativeBase, bn));
        }
        if (rows.stream().allMatch(r -> r.same != null)) { // all the models are already in the repository: linked to them without dialog
            for (Row r : rows) r.link.relink(r.same.link);
            finish(content, target, relativeBase, bn);
            if (pcb != null) pcb.setMessage(rows.size() + " DL model(s) already in " + target + ": the configuration is linked to them");
            return new Result(false, 0);
        }

        JPanel panel = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(2, 4, 2, 4);
        c.anchor = GridBagConstraints.WEST;
        c.fill = GridBagConstraints.HORIZONTAL;
        c.gridx = 0; c.gridy = 0; c.gridwidth = 4;
        String folders = links.stream().map(LinkCheck.Link::getLocation).distinct().map(LinkCheckDialog::escape).collect(Collectors.joining("<br/>"));
        boolean hasModels = links.stream().anyMatch(l -> LinkCheck.KIND.DL_MODEL.equals(l.kind));
        String intro = localTarget ? "This configuration uses DL models that are not stored in the library " + escape(String.valueOf(target)) + " (models of another library or of a remote repository, or model files of the dataset):<br/>" + folders + "<br/>"
                + "Store them in the library so that it contains the models it uses: choose the folder and the name of each model in the window that opens.<br/>"
                + (links.stream().anyMatch(LinkCheck.Link::isRemote) ? "Models of remote repositories (GitHub, GitLab) can be kept linked: they are copied only if selected (the weights are downloaded).<br/>" : "")
                + "Choose what to do with each model:"
                : "This configuration links " + (hasModels ? "configurations or DL models" : "configurations") + " stored in a folder of this computer (local repository):<br/>" + folders + "<br/>"
                + "Users of " + escape(String.valueOf(target)) + " cannot read them: " + (hasModels ? "DL models could not be downloaded, " : "") + "linked blocks would not be updated, and <em>Update from configuration library</em> would fail.<br/>"
                + (rows.stream().anyMatch(r -> r.relativeLink != null) ? "Links that are kept are stored relative to the folder of the " + bn + ": they work where the folders have the same relative location.<br/>" : "")
                + "Choose how to replace each link:";
        panel.add(new JLabel("<html>" + intro + "</html>"), c);
        c.gridwidth = 1;
        c.gridy++;
        for (String h : new String[]{"Block", "Linked item", "Action", "Item of the repository"}) {
            panel.add(new JLabel("<html><b>" + h + "</b></html>"), c);
            c.gridx++;
        }
        for (Row r : rows) {
            c.gridy++;
            c.gridx = 0;
            panel.add(new JLabel(String.join(", ", r.link.getBlockDescriptions())), c);
            c.gridx++;
            JLabel linked = new JLabel(r.link.getName());
            linked.setToolTipText(r.link.getLocalFile() != null ? r.link.getLocalFile().getAbsolutePath() : r.link.canCopy() ? r.link.getLocation() + (r.relativeLink != null ? " (kept as " + r.relativeLink + ")" : "") : "The linked configuration could not be read: it cannot be copied (" + r.link.url + ")");
            panel.add(linked, c);
            c.gridx++;
            panel.add(r.action, c);
            c.gridx++;
            panel.add(r.existing, c);
        }
        if (rows.size() > 1) { // same action for all links (when available)
            c.gridy++;
            c.gridx = 1;
            c.anchor = GridBagConstraints.EAST;
            c.fill = GridBagConstraints.NONE;
            panel.add(new JLabel("All links:"), c);
            c.gridx++;
            c.anchor = GridBagConstraints.WEST;
            c.fill = GridBagConstraints.HORIZONTAL;
            JComboBox<Option> all = new JComboBox<>(new Option[]{new Option(ACTION.COPY, LinkCheck.KIND.CONFIGURATION), new Option(ACTION.EXISTING, LinkCheck.KIND.CONFIGURATION), new Option(ACTION.UNLINK, LinkCheck.KIND.CONFIGURATION), new Option(ACTION.KEEP, LinkCheck.KIND.CONFIGURATION)});
            all.setSelectedItem(null);
            all.addActionListener(e -> {
                if (all.getSelectedItem() != null) for (Row r : rows) r.setAction(((Option) all.getSelectedItem()).action);
            });
            panel.add(all, c);
        }
        String[] options = new String[]{"OK", "Cancel"}; // links can be kept with the action of each row
        int choice = JOptionPane.showOptionDialog(parent, panel, localTarget ? "DL models used by the configuration" : "Links to items of this computer", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, options, options[0]);
        if (choice != 0) return new Result(true, 0);
        int copied = 0;
        Cursor cursor = parent == null ? null : parent.getCursor();
        if (parent != null) parent.setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        try {
            for (Row r : rows) {
                ACTION a = r.getAction();
                if (ACTION.COPY.equals(a) && LinkCheck.KIND.DL_MODEL.equals(r.link.kind)) { // the user stores the model with the DL model library: folder, name, account of the model file
                    String newLink = storeModelWithLibrary(r.link, target, parent, pcb);
                    if (newLink != null) {
                        r.link.relink(newLink);
                        ++copied;
                    } else if (pcb != null) pcb.setMessage("Model " + r.link.getName() + " was not stored" + (r.link.getLocalFile() == null ? ": the link is kept" : ""));
                } else if (ACTION.COPY.equals(a)) {
                    try {
                        if (pcb != null) pcb.setMessage("Copying " + r.link.describe() + " to " + target);
                        LinkCheck.copy(r.link, target, pcb);
                        ++copied;
                    } catch (IOException | RuntimeException e) {
                        logger.error("Error copying linked item", e);
                        boolean model = LinkCheck.KIND.DL_MODEL.equals(r.link.kind);
                        if (!bacmman.utils.Utils.promptBoolean("Could not copy " + r.link.describe() + ": " + e.getMessage() + "\n" + (model ? "Keep the link" : "Unlink the block(s)") + " and store the configuration ?", parent)) return new Result(true, copied);
                        if (!model) r.link.unlink();
                    }
                } else if (ACTION.EXISTING.equals(a) && r.existing.getSelectedItem() != null) {
                    r.link.relink(((Candidate) r.existing.getSelectedItem()).link);
                } else if (ACTION.UNLINK.equals(a)) {
                    r.link.unlink();
                }
            }
        } finally {
            if (parent != null) parent.setCursor(cursor);
        }
        finish(content, target, relativeBase, bn);
        if (pcb != null && copied > 0) pcb.setMessage(copied + " linked item(s) copied to " + target);
        return new Result(false, copied);
    }

    /**
     * @return name proposed for the model of a model file: file name without extension, special characters replaced
     */
    static String modelName(java.io.File modelFile) {
        return modelFile.getName().replaceAll("\\.[A-Za-z0-9]+$", "").replaceAll("[^A-Za-z0-9_]", "_");
    }

    static void finish(JSONObject content, GistRepository target, java.nio.file.Path relativeBase, String baseName) {
        if (GistRepository.TYPE.LOCAL.equals(target.getType())) GistConfiguration.toStoredForm(content, target); // links to the copies: bare ids
        else GistConfiguration.relativizeLocalLinks(content, relativeBase, "local library".equals(baseName)); // links that are kept
    }

    /**
     * Opens the DL model library in a popup, on the repository {@param target}, ready to store the model of {@param link}: the user chooses the folder, the name and the account of the model file (weights), and stores the model
     * @return link to the model file of the stored model, or null if the model was not stored
     */
    static String storeModelWithLibrary(LinkCheck.Link link, GistRepository target, Component parent, ProgressDisplay pcb) {
        java.io.File tmp = null;
        try {
            tmp = java.nio.file.Files.createTempDirectory("bacmman_model").toFile();
            if (pcb != null) pcb.setMessage("Reading model " + link.getName() + " from " + link.getLocation());
            bacmman.core.RepositoryGateway gateway = bacmman.core.Core.getCore().getGithubGateway();
            GistRepository source = link.repository;
            if (link.isRemote() && gateway != null) { // credentials of the connected account, if any (private items)
                GistRepository r = gateway.getRepository(link.url);
                if (r != null) source = r;
            }
            if (pcb != null) pcb.setMessage("Reading model " + link.getName() + " used in " + String.join(", ", link.getBlockDescriptions()));
            java.io.File weights = link.getLocalFile() != null ? link.getLocalFile() : new bacmman.github.gist.LargeFileGist(source, link.itemId).retrieveFile(tmp, false, true, null, null, pcb);
            DLModelsLibrary library = new DLModelsLibrary(gateway, tmp.getAbsolutePath(), () -> {}, pcb);
            library.setRepository(target);
            JDialog dialog = new JDialog(SwingUtilities.getWindowAncestor(parent), "Store the model in " + target, Dialog.ModalityType.APPLICATION_MODAL);
            String[] result = new String[1];
            library.setModelStoredCallback(m -> {
                try { // the copy is recognized next time, without reading the model files
                    m.addCopiedFrom(link.url).uploadIfNecessary(null);
                } catch (RuntimeException e) {
                    logger.debug("could not record origin of model {}", m, e);
                }
                result[0] = m.getModelLink();
                dialog.dispose();
            });
            GistDLModel model = link.getModel();
            bacmman.github.gist.DLModelMetadata metadata = model != null ? model.getMetadata() : null;
            String name = model != null ? model.name : (link.getLocalFile() != null ? modelName(link.getLocalFile()) : null);
            library.requestModelUpload(metadata, weights, model == null ? null : model.folder, name, "Store Model");
            JPanel content = new JPanel(new BorderLayout());
            String origin = link.getLocalFile() != null ? link.getLocalFile().getAbsolutePath() : (model != null ? model.folder + "/" + model.name + " (" + link.getLocation() + ")" : link.getName() + (link.isRemote() ? "" : " (" + link.getLocation() + ")"));
            content.add(new JLabel("<html>Model used in: <b>" + escape(String.join(", ", link.getBlockDescriptions())) + "</b><br/>Model: " + escape(origin)
                    + (model == null ? "<br/>No DL model entry of a library uses this model file: the folder, the name and the metadata are not known." : "")
                    + "<br/>Check the repository (and the model file account to store the weights in another account), then click <b>Store Model</b>: choose the folder and the name of the model.<br/>Close this window to " + (link.getLocalFile() != null ? "store the configuration without the model" : "keep the link to the model") + ".</html>"), BorderLayout.NORTH);
            content.add(library.getMainPanel(), BorderLayout.CENTER);
            dialog.setContentPane(content);
            dialog.setSize(1000, 650);
            dialog.setLocationRelativeTo(parent);
            dialog.setVisible(true); // blocks until the model is stored or the window is closed
            if (result[0] != null && bacmman.ui.GUI.hasInstance() && bacmman.ui.GUI.getInstance().getDLModelLibraryIfOpen() != null) bacmman.ui.GUI.getInstance().getDLModelLibraryIfOpen().refreshIfShowing(target); // the new model is listed in the library of the main window
            return result[0];
        } catch (IOException | RuntimeException e) {
            logger.error("Error storing model", e);
            if (pcb != null) pcb.setMessage("Could not store model " + link.getName() + ": " + e.getMessage());
            return null;
        } finally {
            if (tmp != null) bacmman.utils.Utils.deleteDirectory(tmp);
        }
    }

    /**
     * @return id of the model file of {@param m} in {@param repository}, or null
     */
    static String modelFileId(GistDLModel m, GistRepository repository) {
        String u = m.getModelURL();
        if (u == null) return null;
        if (!u.contains("/")) return u;
        return repository.idFromURL(u);
    }
}
