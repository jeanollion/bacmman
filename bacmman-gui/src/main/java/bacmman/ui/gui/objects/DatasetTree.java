/* 
 * Copyright (C) 2018 Jean Ollion
 *
 * This File is part of BACMMAN
 *
 * BACMMAN is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * BACMMAN is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with BACMMAN.  If not, see <http://www.gnu.org/licenses/>.
 */
package bacmman.ui.gui.objects;

import bacmman.core.ProgressCallback;
import bacmman.core.localcopy.LocalCopies;
import bacmman.plugins.Hint;
import bacmman.ui.PropertyUtils;
import bacmman.ui.gui.configuration.TransparentTreeCellRenderer;
import bacmman.utils.*;
import org.json.simple.JSONObject;
import org.json.simple.parser.ParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.*;
import javax.swing.event.TreeExpansionEvent;
import javax.swing.event.TreeWillExpandListener;
import javax.swing.tree.*;
import java.awt.event.MouseEvent;
import java.awt.event.MouseMotionListener;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static bacmman.ui.logger.ExperimentSearchUtils.getExistingConfigFile;
import static bacmman.ui.logger.ExperimentSearchUtils.processDir;
import static javax.swing.tree.TreeSelectionModel.DISCONTIGUOUS_TREE_SELECTION;

/**
 *
 * @author Jean Ollion
 */
public class DatasetTree {
    DefaultTreeModel treeModel;
    final JTree tree;
    boolean expanding=false;
    public static final Logger logger = LoggerFactory.getLogger(DatasetTree.class);
    public DatasetTree(JTree tree) {
        this.tree=tree;
        this.treeModel=new DefaultTreeModel(null);
        tree.setModel(treeModel);
        tree.setRootVisible(false);
        tree.getSelectionModel().setSelectionMode(DISCONTIGUOUS_TREE_SELECTION);
        tree.setOpaque(false);
        tree.setBackground(new java.awt.Color(247, 246, 246));
        tree.setBorder(null);
        tree.setCellRenderer(new TransparentTreeCellRenderer(()->false, p->false) {
            @Override
            public java.awt.Component getTreeCellRendererComponent(JTree tree, Object value, boolean sel, boolean expanded, boolean leaf, int row, boolean hasFocus) {
                java.awt.Component c = super.getTreeCellRendererComponent(tree, value, sel, expanded, leaf, row, hasFocus);
                Icon icon = value instanceof DatasetTreeNode ? getLocalCopyIcon((DatasetTreeNode) value) : null;
                setIcon(icon);
                setDisabledIcon(icon); // the tree is disabled while a task runs: a disabled label paints its disabled icon, which is not derived from this icon

                return c;
            }
        });
        tree.setScrollsOnExpand(true);
        tree.addTreeWillExpandListener(new TreeWillExpandListener() {
            @Override
            public void treeWillExpand(TreeExpansionEvent treeExpansionEvent) throws ExpandVetoException {
                if (expanding) return;
                Object o = treeExpansionEvent.getPath().getLastPathComponent();
                if (o instanceof DatasetTreeNode) ((DatasetTreeNode)o).getChildCount();
                removeEmptyFolders(false);
            }

            @Override
            public void treeWillCollapse(TreeExpansionEvent treeExpansionEvent) throws ExpandVetoException {

            }
        });

        /*tree.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
            TreePath path = tree.getPathForLocation(e.getX(), e.getY());
            if (path==null) return;
            DatasetTreeNode node = (DatasetTreeNode)path.getLastPathComponent();
            if (node.isFolder) return;
            if (SwingUtilities.isLeftMouseButton(e) && e.getClickCount()==2) {
                doubleClickCallBack.accept(node.name, node.file);
            }
            }
        })*/
        // tool tips for experiments: note is displayed
        tree.addMouseMotionListener(new MouseMotionListener() {

            @Override
            public void mouseDragged(MouseEvent e) {
                // no-op
            }

            @Override
            public void mouseMoved(MouseEvent e) {
                TreePath path = tree.getPathForLocation(e.getX(), e.getY());
                if (path!=null) {
                    DatasetTreeNode n = (DatasetTreeNode)path.getLastPathComponent();
                    // read conf file and get note if existing
                    Path f = n.dir;
                    String status = n.isFolder ? null : getLocalCopyDescription(n);
                    if (n.isFolder) tree.setToolTipText(n.isLocalCopyGroup() ? Hint.formatHint("Local copies of this computer whose original is not available (e.g. network drive not connected) or not located in the working directory. They can be opened and processed; changes can be sent once the original is available", true) : null);
                    else if (n.getLocalCopyWithoutOriginal() != null) tree.setToolTipText(Hint.formatHint(status, true));
                    else {
                        Path configFile = getExistingConfigFile(f);
                        if (configFile==null) tree.setToolTipText(status==null ? null : Hint.formatHint(status, true));
                        else {
                            try {
                                RandomAccessFile raf = new RandomAccessFile(configFile.toFile(), "r");
                                String xpString = raf.readLine();
                                raf.close();
                                JSONObject json = xpString==null || xpString.isEmpty() ? null : JSONUtils.parse(xpString);
                                String note = json==null ? "" : (json.get("note")==null? "" : (String) json.get("note"));
                                if (status != null) note = note.isEmpty() ? status : status + "<br/><br/>" + note;
                                if (note.isEmpty()) tree.setToolTipText(null);
                                else tree.setToolTipText(Hint.formatHint(note, true));
                            } catch (ParseException ex) {
                                tree.setToolTipText(null);
                                // do nothing
                            } catch (Exception ex) {
                                tree.setToolTipText(null);
                                logger.debug("error reading dataset note for file: " + configFile, ex);
                            }
                        }
                    }
                }
            }
        });
    }
    public void setRecentSelection() {
        String old = PropertyUtils.get(PropertyUtils.LAST_SELECTED_EXPERIMENT);
        if (old!=null) setSelectedDatasetByRelativePath(old);
    }

    public List<String> getDatasetNames() {
        return getNodeStream().map(DatasetTreeNode::getName).collect(Collectors.toList());
    }

    public Path getFirstSelectedFolder(boolean relativePath) {
        TreePath[] sel = tree.getSelectionPaths();
        if (sel==null || sel.length==0) return null;
        TreePath p = sel[0];
        DatasetTreeNode n = (DatasetTreeNode)p.getLastPathComponent();
        if (!n.isFolder) n = (DatasetTreeNode)n.getParent();
        if (relativePath) return n.getRelativePath();
        else return n.dir;
    }

    public Path getDatasetPath(String dataset) {
        DatasetTreeNode n = getDatasetNode(dataset); // try as relative path
        if (n==null) n = getNodeStream().filter(nn->nn.getName().equals(dataset)).findFirst().orElse(null);
        if (n!=null) return n.dir;
        else return null;
    }
    public boolean datasetNameExists(String datasetName) {
        return getNodeStream().anyMatch(n->n.getName().equals(datasetName));
    }

    public void setWorkingDirectory(Path dir, ProgressCallback pcb) {
        logger.debug("Setting wd: {}", dir);
        if (dir==null) {
            treeModel.setRoot(null);
            tree.updateUI();
            return;
        }
        if (getRoot()==null || !getRoot().dir.equals(dir)) {
            addDir(null, dir, pcb);
            removeEmptyFolders(true);
            tree.expandPath(getRootPath());
        } else updateDatasets(pcb);
    }
    public void updateDatasets(ProgressCallback pcb) {
        if (getRoot()==null) return;
        bacmman.ui.gui.Utils.SaveExpandState<DatasetTreeNode> exp = new bacmman.ui.gui.Utils.SaveExpandState<>(tree, getRoot())
                .setEquals();
        TreePath[] sel = tree.getSelectionPaths();
        addDir(null, getRoot().dir, pcb);
        exp.restoreExpandedPaths();
        removeEmptyFolders(false);
        Utils.addToSelectionPaths(tree, sel);
        tree.updateUI();
    }

    private void addDir(DatasetTreeNode parent, Path dir, ProgressCallback pcb) {
        if (parent==null) { // simply create root
            tree.removeAll();
            this.treeModel=new DefaultTreeModel(new DatasetTreeNode(dir, true, pcb));
            tree.setModel(this.treeModel);
            return;
        }
        processDir(dir,
            confDir -> parent.add(new DatasetTreeNode(confDir, false, pcb)),
            subDir -> parent.add(new DatasetTreeNode(subDir, true, pcb))
        );
        if (parent.isRoot()) addLocalCopyGroup(parent);
    }

    public static final String LOCAL_COPY_GROUP = "Local copies (original not available)";

    /**
     * Local copies of this computer whose original is not listed (not available, or outside of the working directory) are listed in a group at the top of the tree
     */
    private void addLocalCopyGroup(DatasetTreeNode root) {
        List<LocalCopies.LocalCopy> copies;
        try {
            copies = LocalCopies.list().stream().filter(c -> !c.isOriginalAvailable() || !c.original.startsWith(root.dir.toAbsolutePath().normalize())).collect(Collectors.toList());
        } catch (RuntimeException e) {
            logger.error("Error listing local copies", e);
            return;
        }
        if (copies.isEmpty()) return;
        DatasetTreeNode group = new DatasetTreeNode(LocalCopies.getLocalWorkingDirectory(), true, null);
        group.localCopyGroup = true;
        group.setChildrenCreated();
        for (LocalCopies.LocalCopy c : copies) {
            DatasetTreeNode n = new DatasetTreeNode(c.original, false, null);
            n.localCopyWithoutOriginal = c;
            group.add(n);
        }
        root.insert(group, 0);
    }

    /**
     * @return state of the local copy of the dataset (cached: see {@link #updateDatasets(ProgressCallback)})
     */
    public static LocalCopies.Status getLocalCopyStatus(DatasetTreeNode n) {
        if (n == null || n.isFolder) return null;
        if (n.status == null) {
            try {
                n.status = LocalCopies.getStatus(n.dir);
            } catch (RuntimeException e) {
                logger.debug("Error reading local copy status of {}", n.dir, e);
                return null;
            }
        }
        return n.status;
    }

    static String getLocalCopyDescription(DatasetTreeNode n) {
        if (n.getLocalCopyWithoutOriginal() != null) {
            LocalCopies.LocalCopy c = n.getLocalCopyWithoutOriginal();
            return "<b>" + (c.isShared() ? "Shared" : "Exclusive") + " local copy</b>: " + c.local + "<br/>Original: " + c.original + (c.isOriginalAvailable() ? " (not in the working directory)" : " (<b>not available</b>)")
                    + "<br/>Last synchronization: " + LocalCopies.formatDate(c.getLastSynchronization());
        }
        LocalCopies.Status s = getLocalCopyStatus(n);
        if (s == null) return null;
        switch (s.state) {
            case HERE:
                return "<b>" + (s.copy.isShared() ? "Shared" : "Exclusive") + " local copy on this computer</b>: " + s.copy.local
                        + (s.copy.isShared() ? (s.mark == null ? "<br/>The original can be modified elsewhere: changes are reconciled at synchronization" : "<br/>The original is held by an exclusive local copy: " + s.mark.describe()) : "<br/>The original is read-only elsewhere")
                        + "<br/>Opening the dataset opens the local copy. Last sent to original: " + LocalCopies.formatDate(s.copy.lastSent)
                        + "<br/>Last update from original: " + LocalCopies.formatDate(s.copy.lastUpdated);
            case ELSEWHERE:
                return "<b>In use</b>: " + s.mark.describe() + "<br/>The dataset is opened in read-only mode";
            default:
                return null;
        }
    }

    static Icon getLocalCopyIcon(DatasetTreeNode n) {
        if (n.isFolder) return null;
        if (n.getLocalCopyWithoutOriginal() != null) return n.getLocalCopyWithoutOriginal().isShared() ? SHARED_COPY_ICON : LOCAL_COPY_ICON;
        LocalCopies.Status s = getLocalCopyStatus(n);
        if (s == null) return null;
        switch (s.state) {
            case HERE: return s.copy.isShared() ? SHARED_COPY_ICON : LOCAL_COPY_ICON;
            case ELSEWHERE: return PADLOCK_ICON;
            default: return null;
        }
    }

    // local copies: "copy" symbol (two sheets). shared: blue. exclusive: purple. in use elsewhere: grey padlock
    static final Icon SHARED_COPY_ICON = new StatusIcon(new java.awt.Color(30, 120, 230), StatusIcon.Kind.COPY);
    static final Icon LOCAL_COPY_ICON = new StatusIcon(new java.awt.Color(140, 50, 170), StatusIcon.Kind.COPY),
            PADLOCK_ICON = new StatusIcon(new java.awt.Color(110, 110, 110), StatusIcon.Kind.PADLOCK);

    /**
     * Copy symbol (local copy) or padlock (in use elsewhere)
     */
    static class StatusIcon implements Icon {
        enum Kind {COPY, PADLOCK}
        final java.awt.Color color;
        final Kind kind;
        StatusIcon(java.awt.Color color, Kind kind) {
            this.color = color;
            this.kind = kind;
        }
        @Override
        public void paintIcon(java.awt.Component c, java.awt.Graphics g, int x, int y) {
            java.awt.Graphics2D g2 = (java.awt.Graphics2D) g.create();
            g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(color);
            g2.setStroke(new java.awt.BasicStroke(1.5f));
            switch (kind) {
                case PADLOCK:
                    g2.drawArc(x + 4, y + 1, 7, 8, 0, 180);
                    g2.drawLine(x + 4, y + 5, x + 4, y + 7);
                    g2.drawLine(x + 11, y + 5, x + 11, y + 7);
                    g2.fillRoundRect(x + 2, y + 7, 11, 8, 2, 2);
                    break;
                default: // back sheet then front sheet, shifted down-right
                    g2.drawRoundRect(x + 1, y + 1, 8, 10, 2, 2);
                    java.awt.Color bg = c != null && c.getBackground() != null ? c.getBackground() : java.awt.Color.WHITE;
                    g2.setColor(bg); // hides the back sheet behind the front one
                    g2.fillRoundRect(x + 6, y + 5, 9, 11, 2, 2);
                    g2.setColor(color);
                    g2.drawRoundRect(x + 6, y + 5, 8, 10, 2, 2);
                    g2.drawLine(x + 8, y + 9, x + 12, y + 9); // lines of text
                    g2.drawLine(x + 8, y + 12, x + 12, y + 12);
            }
            g2.dispose();
        }
        @Override
        public int getIconWidth() {
            return 16;
        }
        @Override
        public int getIconHeight() {
            return 16;
        }
    }
    public DatasetTreeNode getRoot() {
        if (treeModel.getRoot()==null) return null;
        return (DatasetTreeNode)treeModel.getRoot();
    }
    private TreePath getRootPath() {
        if (getRoot()==null) return null;
        return new TreePath(getRoot().getPath());
    }
    public boolean hasSelectedDatasets() {
        TreePath[] sel = tree.getSelectionPaths();
        if (sel==null || sel.length==0) return false;
        return Arrays.stream(sel).map(n->(DatasetTreeNode)n.getLastPathComponent()).filter(n->!n.isFolder).count()!=0;
    }
    public String getSelectedDatasetRelPathIfOnlyOneSelected() {
        TreePath[] sel = tree.getSelectionPaths();
        if (sel==null || sel.length!=1) return null;
        DatasetTreeNode n = (DatasetTreeNode)sel[0].getLastPathComponent();
        if (n.isFolder) return null;
        else return n.getRelativePath().toString();
    }

    public DatasetTreeNode getSelectedDatasetIfOnlyOneSelected() {
        TreePath[] sel = tree.getSelectionPaths();
        if (sel==null || sel.length!=1) return null;
        DatasetTreeNode n = (DatasetTreeNode)sel[0].getLastPathComponent();
        if (n.isFolder) return null;
        else return n;
    }

    public List<DatasetTreeNode> getSelectedDatasetNames() {
        TreePath[] sel = tree.getSelectionPaths();
        if (sel==null || sel.length==0) return Collections.emptyList();
        return Arrays.stream(sel).map(s -> (DatasetTreeNode)s.getLastPathComponent()).filter(n->!n.isFolder).collect(Collectors.toList());
    }

    public void setSelectedDataset(String relPath) {
        DatasetTreeNode n = getDatasetNode(relPath); // first try as relative path:
        if (n==null) n = getNodeStream().filter(d->d.getName().equals(relPath)).findFirst().orElse(null);
        if (n==null) tree.setSelectionPaths(new TreePath[0]);
        else {
            expanding = true;
            tree.setSelectionPaths(new TreePath[]{new TreePath(n.getPath())});
            expanding = false;
            removeEmptyFolders(true);
        }
    }
    public static Stream<String> splitRelativePath(String relativePath) {
        relativePath = relativePath.replace("\\\\", "/");
        relativePath = relativePath.replace("\\", "/");
        String[] split = relativePath.split("/");
        return Stream.of(split).filter(s->s.length()>0);
    }
    public DatasetTreeNode getDatasetNode(String relativePath) {
        if (relativePath == null) return null;
        DatasetTreeNode cur = getRoot();
        if (relativePath.length()==0 || relativePath.equals("/")) return cur;
        for (String s : splitRelativePath(relativePath).collect(Collectors.toList())) {
            if (s.length()==0) continue;
            cur = cur.childrenStream().filter(o -> o.getName().equals(s)).findFirst().orElse(null);
            if (cur == null) return null;
        }
        return cur;
    }
    public void setSelectedDatasetByRelativePath(String relativePath) {
        DatasetTreeNode n = getDatasetNode(relativePath);
        if (n == null) tree.setSelectionPaths(new TreePath[0]);
        else {
            expanding = true;
            tree.setSelectionPaths(new TreePath[]{new TreePath(n.getPath())});
            expanding = false;
            removeEmptyFolders(true);
        }
    }

    public void deleteSelected() {
        TreePath[] sel = tree.getSelectionPaths();
        if (sel==null || sel.length==0) return;
        Arrays.stream(sel).map(n->(DatasetTreeNode)n.getLastPathComponent()).filter(n->!n.isFolder).forEach(treeModel::removeNodeFromParent);
        removeEmptyFolders(true);
    }

    public void delete(Collection<DatasetTreeNode> nodes) {
        nodes.stream().filter(n->!n.isFolder).forEach(treeModel::removeNodeFromParent);
        removeEmptyFolders(true);
    }


    public void removeEmptyFolders(boolean updateUI) {
        getExistingNodes().stream().filter(n->n.isFolder && n.childrenCreated() && n.getChildCount()==0 && !n.equals(getRoot())).forEach(treeModel::removeNodeFromParent);
        if (updateUI) tree.updateUI();
    }

    private Stream<DatasetTreeNode> getNodeStream() {
        if (treeModel.getRoot()==null) return Stream.empty();
        return Collections.list(getRoot().depthFirstEnumeration()).stream().map(o -> (DatasetTreeNode) o);
    }

    // only nodes whose children are already created, in order not to trigger lazy loading
    private List<DatasetTreeNode> getExistingNodes() {
        if (treeModel.getRoot()==null) return Collections.emptyList();
        List<DatasetTreeNode> list = EnumerationUtils.toStream(getRoot().children()).map(c -> (DatasetTreeNode)c).filter(DatasetTreeNode::childrenCreated).collect(Collectors.toList());
        List<DatasetTreeNode> res = new ArrayList<>(list);
        do {
            list = list.stream().flatMap(c -> EnumerationUtils.toStream(c.children())).map(c -> (DatasetTreeNode)c).filter(DatasetTreeNode::childrenCreated).collect(Collectors.toList());
            res.addAll(list);
        } while (!list.isEmpty());
        Collections.reverse(res);
        return res;
    }

    public Path getAbsolutePath(String relativePath) {
        Path root = getRoot().dir;
        try {
            return root.resolve(Paths.get(relativePath)).normalize();
        } catch (Exception e) {
            return null;
        }
    }

    public String getRelativePath(String datasetName) {
        DatasetTreeNode n = getDatasetNode(datasetName);
        if (n==null) return null;
        return n.getRelativePath().toString();
    }

    public class DatasetTreeNode extends DefaultMutableTreeNode {
        final Path dir;
        final boolean isFolder;
        final ProgressCallback pcb;
        LocalCopies.Status status; // cached
        boolean localCopyGroup;
        LocalCopies.LocalCopy localCopyWithoutOriginal; // local copy listed in the group of local copies
        DatasetTreeNode(Path dir, boolean isFolder, ProgressCallback pcb) {
            this.dir = dir;
            this.isFolder = isFolder;
            this.pcb = pcb;
        }

        public Path getRelativePath() {
            if (localCopyGroup) return Paths.get(LOCAL_COPY_GROUP);
            if (localCopyWithoutOriginal != null) return Paths.get(LOCAL_COPY_GROUP, getName());
            return ((DatasetTreeNode)getRoot()).dir.relativize(dir);
        }

        void setChildrenCreated() { // children are not read from the folder
            if (children == null) children = new Vector<>();
        }

        public boolean isLocalCopyGroup() {
            return localCopyGroup;
        }

        /**
         * @return the local copy if this node is listed in the group of local copies whose original is not available, null otherwise
         */
        public LocalCopies.LocalCopy getLocalCopyWithoutOriginal() {
            return localCopyWithoutOriginal;
        }

        public LocalCopies.Status getLocalCopyStatus() {
            return DatasetTree.getLocalCopyStatus(this);
        }

        public Path getDir() {
            return dir;
        }

        public String getName() {
            if (localCopyGroup) return LOCAL_COPY_GROUP;
            Path name = dir.getFileName();
            return name == null ? dir.toString() : name.toString(); // null for a file system root (e.g. "/" or "C:\\")
        }

        public boolean isFolder() {
            return isFolder;
        }

        @Override
        public String toString() {
            return getName();
        }

        // lazy loading
        public boolean childrenCreated() {
            return !isFolder || children != null;
        }
        public void createChildrenIfNecessary() {
            if (!isFolder) return;
            if (children==null) {
                synchronized (this) {
                    if (children==null) {
                        children = new Vector<>();
                        addDir(this, dir, pcb);
                    }
                }
            }
        }

        @Override
        public boolean isLeaf() {
            return !isFolder;
        }
        @Override
        public int getChildCount() {
            createChildrenIfNecessary();
            return super.getChildCount();
        }
        @Override
        public int getIndex(TreeNode aChild) {
            createChildrenIfNecessary();
            return super.getIndex(aChild);
        }
        @Override
        public Enumeration<TreeNode> children() {
            createChildrenIfNecessary();
            return super.children();
        }

        public Stream<DatasetTreeNode> childrenStream() {
            return EnumerationUtils.toStream(children()).map(o -> (DatasetTreeNode)o);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;
            DatasetTreeNode that = (DatasetTreeNode) o;
            return Objects.equals(dir, that.dir) && localCopyGroup == that.localCopyGroup && (localCopyWithoutOriginal == null) == (that.localCopyWithoutOriginal == null);
        }

        @Override
        public int hashCode() {
            return Objects.hash(dir);
        }
    }
}
