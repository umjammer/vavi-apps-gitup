/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package vavi.apps.gitup.ui;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.DropMode;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.JToolBar;
import javax.swing.JTree;
import javax.swing.KeyStroke;
import javax.swing.ToolTipManager;
import javax.swing.TransferHandler;
import javax.swing.WindowConstants;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeCellRenderer;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreePath;

import vavi.apps.gitup.model.Bookmarks;
import vavi.apps.gitup.model.Bookmarks.Entry;
import vavi.apps.gitup.model.Bookmarks.Group;
import vavi.apps.gitup.model.Bookmarks.Repo;
import vavi.apps.gitup.model.SourceTreeImport;
import vavi.apps.gitup.ui.icons.IconProvider;


/**
 * SourceTree-like repository browser: bookmarked repositories in groups.
 * <p>
 * double click (or return) opens a repository in a tab, drag entries onto a group
 * to move them, drop folders from the Finder to add them, F2 edits the display name of a
 * group or a repository in place (a blank name resets a repository to its folder name).
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-09-25 nsano initial version <br>
 */
public class RepositoryBrowser extends JFrame {

    private final Bookmarks bookmarks;
    private final Path file;
    private final Consumer<Path> opener;

    private final DefaultMutableTreeNode rootNode = new DefaultMutableTreeNode();
    private final DefaultTreeModel model = new DefaultTreeModel(rootNode) {
        /** the in place editor committed a display name */
        @Override public void valueForPathChanged(TreePath path, Object value) {
            renamed(path, String.valueOf(value));
        }
    };
    private final JTree tree = new JTree(model);
    private final JTextField search = new JTextField();
    /** filters after a pause in typing, not on every keystroke */
    private final javax.swing.Timer searchTimer = new javax.swing.Timer(150, e -> rebuild());
    /**
     * the last query with results. stays while it is deleted letter by letter, those shorter
     * ones are not what was looked for.
     */
    private String searched = "";
    /** more results than this, like those of the first letter typed, are not opened when the search ends */
    private static final int MAX_REVEALED = 5;

    /** @param opener opens a repository in a tab */
    public RepositoryBrowser(Bookmarks bookmarks, Path file, Consumer<Path> opener) {
        super("Repository Browser");
        this.bookmarks = bookmarks;
        this.file = file;
        this.opener = opener;
        setDefaultCloseOperation(WindowConstants.HIDE_ON_CLOSE);

        tree.setRootVisible(false);
        tree.setShowsRootHandles(true);
        tree.setRowHeight(0); // variable, repositories show two lines
        Renderer renderer = new Renderer(status, heads);
        tree.setCellRenderer(renderer);
        tree.setEditable(true);
        tree.setInvokesStopCellEditing(true); // focus lost commits as macOS does
        tree.setCellEditor(new Editor(tree, renderer));
        ToolTipManager.sharedInstance().registerComponent(tree);
        tree.addTreeExpansionListener(new javax.swing.event.TreeExpansionListener() {
            @Override public void treeExpanded(javax.swing.event.TreeExpansionEvent e) { expansionChanged(e.getPath(), true); }
            @Override public void treeCollapsed(javax.swing.event.TreeExpansionEvent e) { expansionChanged(e.getPath(), false); }
        });
        tree.setDragEnabled(true);
        tree.setDropMode(DropMode.ON_OR_INSERT);
        tree.setTransferHandler(new Handler());
        tree.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) {
                if (e.isPopupTrigger()) { popup(e); return; }
                if (e.getClickCount() == 2 && selectedEntry() instanceof Repo r) opener.accept(r.path());
            }
            @Override public void mouseReleased(MouseEvent e) { if (e.isPopupTrigger()) popup(e); }
        });
        tree.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "open");
        tree.getActionMap().put("open", new AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent e) {
                if (selectedEntry() instanceof Repo r) opener.accept(r.path());
            }
        });
        tree.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_F2, 0), "rename");
        tree.getActionMap().put("rename", new AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent e) {
                rename();
            }
        });
        tree.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, Keys.menu()), "remove");
        tree.getActionMap().put("remove", new AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent e) { removeSelected(); }
        });

        search.putClientProperty("JTextField.placeholderText", "Search");
        search.putClientProperty("JTextField.showClearButton", true);
        searchTimer.setRepeats(false);
        search.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { searchTimer.restart(); }
            @Override public void removeUpdate(DocumentEvent e) { searchTimer.restart(); }
            @Override public void changedUpdate(DocumentEvent e) { searchTimer.restart(); }
        });

        JToolBar bar = new JToolBar();
        bar.setFloatable(false);
        JButton add = new JButton("Add…");
        add.setToolTipText("Add an existing local repository");
        add.addActionListener(e -> addExisting());
        JButton group = new JButton("New Group");
        group.addActionListener(e -> newGroup());
        JButton remove = new JButton("Remove");
        remove.setToolTipText("Remove the bookmark (files are kept)");
        remove.addActionListener(e -> removeSelected());
        bar.add(add);
        bar.add(group);
        bar.add(remove);

        JPanel top = new JPanel(new BorderLayout());
        top.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
        top.add(search, BorderLayout.CENTER);

        setJMenuBar(buildMenuBar());
        getContentPane().add(top, BorderLayout.NORTH);
        getContentPane().add(new JScrollPane(tree), BorderLayout.CENTER);
        getContentPane().add(bar, BorderLayout.SOUTH);
        WindowState.remember(this, "browser", new Dimension(380, 560));
        migrateCollapsed();
        rebuild();
        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowActivated(java.awt.event.WindowEvent e) {
                if (System.currentTimeMillis() - statusTime > STATUS_INTERVAL) refreshStatus();
                else refreshHeads(); // a branch may have been checked out in a tab meanwhile
            }
        });
    }

    // ahead / behind, uncommitted

    /**
     * @param ab          against the upstream, null when none
     * @param uncommitted files with changes in the index or the working directory (untracked ones too)
     */
    record RepoStatus(vavi.apps.gitup.model.GitRepo.AheadBehind ab, int uncommitted) {
        static final RepoStatus NONE = new RepoStatus(null, 0);
    }

    /** repository → ahead / behind against the upstream and the uncommitted files, missing until computed */
    private final java.util.Map<Path, RepoStatus> status = new java.util.concurrent.ConcurrentHashMap<>();
    /** recomputed when the window is activated after this (ms) */
    private static final long STATUS_INTERVAL = 30_000;
    private volatile long statusTime;
    private final java.util.concurrent.ExecutorService statusExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "browser status");
        t.setDaemon(true);
        return t;
    });

    /**
     * repository → its working directory state, read on the status thread so that painting
     * (every row, on every rebuild) does no file i/o. missing until read.
     */
    private final java.util.Map<Path, Head> heads = new java.util.concurrent.ConcurrentHashMap<>();

    /** @param branch null when unknown, exists false when the directory is missing */
    record Head(boolean exists, String branch) {
        static Head of(Path repo) {
            boolean exists = Files.isDirectory(repo);
            return new Head(exists, exists ? branchOf(repo) : null);
        }
    }

    /** rereads the current branch of every bookmarked repository, in the background */
    private void refreshHeads() {
        List<Path> repos = new ArrayList<>();
        collectRepos(bookmarks.root(), repos);
        statusExecutor.execute(() -> {
            for (Path p : repos) updateHead(p);
        });
    }

    /** on the status thread */
    private void updateHead(Path p) {
        Head h = Head.of(p);
        if (!h.equals(heads.put(p, h))) javax.swing.SwingUtilities.invokeLater(() -> repoChanged(p));
    }

    /** recomputes ahead / behind of every bookmarked repository (as of their last fetch), in the background */
    public void refreshStatus() {
        statusTime = System.currentTimeMillis();
        refreshStatus(false);
    }

    /** @param missingOnly only the repositories not computed yet (added) */
    private void refreshStatus(boolean missingOnly) {
        List<Path> repos = new ArrayList<>();
        collectRepos(bookmarks.root(), repos);
        if (missingOnly) repos.removeIf(p -> status.containsKey(p) && heads.containsKey(p));
        if (repos.isEmpty()) return;
        statusExecutor.execute(() -> {
            for (Path p : repos) updateHead(p); // cheap, shown before the slower ahead / behind
            for (Path p : repos) {
                RepoStatus st = statusOf(p);
                if (!st.equals(status.put(p, st))) javax.swing.SwingUtilities.invokeLater(() -> repoChanged(p));
            }
        });
    }

    private static RepoStatus statusOf(Path p) {
        if (!Files.isDirectory(p.resolve(".git"))) return RepoStatus.NONE;
        try (vavi.apps.gitup.model.GitRepo repo = new vavi.apps.gitup.model.GitRepo(p)) {
            vavi.apps.gitup.model.GitRepo.Status st = repo.status();
            java.util.Set<String> paths = new java.util.HashSet<>();
            st.staged().forEach(f -> paths.add(f.path()));
            st.unstaged().forEach(f -> paths.add(f.path()));
            // untracked ones libgit2 failed to ignore
            paths.removeAll(repo.ignoredByGit(st.unstaged().stream()
                    .filter(f -> f.kind() == vavi.apps.gitup.model.FileChange.Kind.UNTRACKED).map(vavi.apps.gitup.model.FileChange::path).toList()));
            vavi.apps.gitup.model.GitRepo.AheadBehind ab = null;
            try {
                ab = repo.aheadBehind();
            } catch (RuntimeException e) {
                // no upstream to compare with, the uncommitted count is still shown
            }
            return new RepoStatus(ab, paths.size());
        } catch (RuntimeException e) {
            return RepoStatus.NONE;
        }
    }

    private static void collectRepos(Group g, List<Path> repos) {
        for (Entry e : g.children()) {
            if (e instanceof Repo r) repos.add(r.path());
            else if (e instanceof Group c) collectRepos(c, repos);
        }
    }

    /** the row of the repository changes its width */
    private void repoChanged(Path p) {
        java.util.Enumeration<javax.swing.tree.TreeNode> e = rootNode.depthFirstEnumeration();
        while (e.hasMoreElements()) {
            DefaultMutableTreeNode n = (DefaultMutableTreeNode) e.nextElement();
            if (n.getUserObject() instanceof Repo r && r.path().equals(p)) model.nodeChanged(n);
        }
    }

    // move a folder between repositories

    /** repository → the command history of its tab, null when not open */
    private java.util.function.Function<Path, vavi.apps.gitup.model.CommandLog> commandLogs = p -> null;

    /** @param commandLogs repository → the command history of its tab, null when not open */
    public void setCommandLogs(java.util.function.Function<Path, vavi.apps.gitup.model.CommandLog> commandLogs) {
        this.commandLogs = commandLogs;
    }

    /** the selected repositories, in the order of the tree */
    private List<Repo> selectedRepos() {
        List<Repo> repos = new ArrayList<>();
        TreePath[] paths = tree.getSelectionPaths();
        if (paths == null) return repos;
        java.util.Arrays.sort(paths, java.util.Comparator.comparingInt(tree::getRowForPath));
        for (TreePath p : paths) {
            if (((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject() instanceof Repo r) repos.add(r);
        }
        return repos;
    }

    /** moves a folder with its history from one of the two selected repositories to the other */
    void moveFolder() {
        List<Repo> repos = selectedRepos();
        if (repos.size() != 2) {
            JOptionPane.showMessageDialog(this, "Select two repositories (⌘ click) to move a folder between them.", "Move Folder Between Repositories",
                    JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        for (Repo r : repos) {
            if (!Files.exists(r.path().resolve(".git"))) {
                JOptionPane.showMessageDialog(this, "Not a git working directory:\n" + r.path(), "Move Folder Between Repositories", JOptionPane.WARNING_MESSAGE);
                return;
            }
        }
        new SubtreeMoveDialog(this, repos.get(0).path(), repos.get(1).path(), commandLogs).setVisible(true);
    }

    /** reflects the bookmarks (after an outside change, e.g. a repository opened from the menu) */
    public void reload() {
        rebuild();
    }

    private void save() {
        try {
            bookmarks.save(file);
        } catch (RuntimeException e) {
            JOptionPane.showMessageDialog(this, e.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    // tree

    private void rebuild() {
        String q = search.getText().strip().toLowerCase();
        List<Entry> revealed = q.isEmpty() ? endSearch() : List.of();
        rebuilding = true;
        try {
            rootNode.removeAllChildren();
            boolean found = add(rootNode, bookmarks.root(), q);
            if (found && !searched.contains(q)) searched = q;
            model.reload();
            restoreExpansion(q.isEmpty());
            select(revealed);
        } finally {
            rebuilding = false;
        }
        refreshStatus(true);
    }

    /**
     * the search field was emptied, opens the way to what was searched, as the user would by hand
     * (saved, otherwise the next rebuild collapses it again): the entries selected in the results,
     * else the results themselves unless they are too many to have been the goal.
     * @return the entries to select
     */
    private List<Entry> endSearch() {
        if (searched.isEmpty()) return List.of();
        List<Entry> entries = new ArrayList<>();
        TreePath[] paths = tree.getSelectionPaths();
        if (paths != null) {
            for (TreePath p : paths) entries.add((Entry) ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject());
        }
        if (entries.isEmpty()) {
            entries = bookmarks.search(searched);
            if (entries.size() > MAX_REVEALED) entries = List.of();
        }
        searched = "";
        if (bookmarks.reveal(entries)) save();
        return entries;
    }

    /**
     * rebuilds after the current event. a drop must not rebuild the model synchronously:
     * Swing clears the drop location afterwards and FlatTreeUI then asks the bounds of a
     * path that no longer exists (NPE in BasicTreeUI.getDropLineRect).
     */
    private void rebuildLater() {
        javax.swing.SwingUtilities.invokeLater(this::rebuild);
    }

    /**
     * the collapsed groups were kept in the preferences as "/"-joined group names (lost or mixed up
     * when a group was moved, or had a sibling with the same name), now they are in the bookmarks
     */
    private static final String COLLAPSED = "browser.collapsed";
    private boolean rebuilding;

    private void migrateCollapsed() {
        String old = WindowState.getString(COLLAPSED, null);
        if (old == null) return;
        java.util.Set<String> keys = new java.util.HashSet<>(java.util.Arrays.asList(old.split("\n")));
        migrateCollapsed(bookmarks.root(), "", keys);
        save();
        WindowState.remove(COLLAPSED);
    }

    private static void migrateCollapsed(Group g, String key, java.util.Set<String> keys) {
        for (Entry e : g.children()) {
            if (e instanceof Group c) {
                String k = key + "/" + c.name();
                if (keys.contains(k)) c.setCollapsed(true);
                migrateCollapsed(c, k, keys);
            }
        }
    }

    /**
     * expands every group, then collapses the saved collapsed ones deepest first, so that a group
     * below a collapsed one has its own state when that is expanded. (all expanded while searching)
     */
    private void restoreExpansion(boolean useSaved) {
        List<TreePath> groups = new ArrayList<>();
        java.util.Enumeration<javax.swing.tree.TreeNode> e = rootNode.depthFirstEnumeration(); // children before parents
        while (e.hasMoreElements()) {
            DefaultMutableTreeNode n = (DefaultMutableTreeNode) e.nextElement();
            if (n.getUserObject() instanceof Group) groups.add(new TreePath(n.getPath()));
        }
        for (TreePath p : groups) tree.expandPath(p);
        if (!useSaved) return;
        for (TreePath p : groups) {
            if (((Group) ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject()).isCollapsed()) tree.collapsePath(p);
        }
    }

    private void expansionChanged(TreePath p, boolean expanded) {
        if (rebuilding || !search.getText().isBlank()) return;
        if (!(((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject() instanceof Group g)) return;
        if (g.isCollapsed() == !expanded) return;
        g.setCollapsed(!expanded);
        save();
    }

    /** @return true when something below matched */
    private boolean add(DefaultMutableTreeNode parent, Group g, String q) {
        boolean any = false;
        for (Entry e : g.children()) {
            switch (e) {
                case Group c -> {
                    DefaultMutableTreeNode n = new DefaultMutableTreeNode(c);
                    boolean groupMatches = Bookmarks.matches(c, q);
                    boolean below = add(n, c, groupMatches ? "" : q);
                    if (groupMatches || below) {
                        parent.add(n);
                        any = true;
                    }
                }
                case Repo r -> {
                    if (Bookmarks.matches(r, q)) {
                        parent.add(new DefaultMutableTreeNode(r, false));
                        any = true;
                    }
                }
            }
        }
        return any;
    }

    private Entry selectedEntry() {
        TreePath p = tree.getSelectionPath();
        return p == null ? null : (Entry) ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject();
    }

    /** the group new entries go to: the selected group, the selected repository's group, or the top */
    private Group targetGroup() {
        TreePath p = tree.getSelectionPath();
        if (p == null) return bookmarks.root();
        DefaultMutableTreeNode n = (DefaultMutableTreeNode) p.getLastPathComponent();
        if (n.getUserObject() instanceof Group g) return g;
        DefaultMutableTreeNode parent = (DefaultMutableTreeNode) n.getParent();
        return parent != null && parent.getUserObject() instanceof Group g ? g : bookmarks.root();
    }

    private javax.swing.JMenuBar buildMenuBar() {
        javax.swing.JMenuBar bar = new javax.swing.JMenuBar();
        javax.swing.JMenu menu = new javax.swing.JMenu("Repository Browser");
        JMenuItem add = new JMenuItem("Add Existing Local Repository…");
        add.addActionListener(e -> addExisting());
        JMenuItem group = new JMenuItem("New Group…");
        group.addActionListener(e -> newGroup());
        JMenuItem importSt = new JMenuItem("Import SourceTree Bookmarks…");
        importSt.addActionListener(e -> importSourceTree());
        menu.add(add);
        menu.add(group);
        menu.addSeparator();
        menu.add(importSt);
        menu.addSeparator();
        JMenuItem refresh = new JMenuItem("Refresh Status");
        refresh.setToolTipText("ahead / behind of each repository against its upstream (as of the last fetch), uncommitted files");
        refresh.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_R, Keys.menu()));
        refresh.addActionListener(e -> refreshStatus());
        menu.add(refresh);
        menu.addSeparator();
        JMenuItem moveFolder = new JMenuItem("Move Folder Between Repositories…");
        moveFolder.setToolTipText("select two repositories, then move a folder with its history from one to the other");
        moveFolder.addActionListener(e -> moveFolder());
        menu.add(moveFolder);
        menu.addSeparator();
        JMenuItem settings = new JMenuItem("Settings…");
        settings.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_COMMA, Keys.menu()));
        settings.addActionListener(e -> SettingsWindow.open());
        menu.add(settings);
        bar.add(menu);
        return bar;
    }

    /** imports SourceTree's repository browser (groups and git repositories) */
    void importSourceTree() {
        Path plist = SourceTreeImport.defaultFile();
        if (!Files.exists(plist)) {
            JFileChooser chooser = new JFileChooser(System.getProperty("user.home"));
            chooser.setDialogTitle("SourceTree browser.plist");
            chooser.setFileHidingEnabled(false);
            if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
            plist = chooser.getSelectedFile().toPath();
        }
        try {
            Group source = SourceTreeImport.read(plist);
            if (JOptionPane.showConfirmDialog(this, "Import the bookmarks of SourceTree?\n" + plist
                    + "\nGroups with the same name are merged, repositories already here are skipped.",
                    "Import SourceTree Bookmarks", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
            SourceTreeImport.Result r = SourceTreeImport.importInto(bookmarks, source);
            save();
            rebuild();
            JOptionPane.showMessageDialog(this, "Imported " + r.added() + " repositories" + (r.skipped() > 0 ? ", " + r.skipped() + " already bookmarked" : "") + ".",
                    "Import SourceTree Bookmarks", JOptionPane.INFORMATION_MESSAGE);
        } catch (IOException | RuntimeException e) {
            JOptionPane.showMessageDialog(this, "Cannot import " + plist + ":\n" + e.getMessage(), "Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    // actions

    private void addExisting() {
        JFileChooser chooser = new JFileChooser(System.getProperty("user.home"));
        chooser.setDialogTitle("Add Existing Local Repository");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setMultiSelectionEnabled(true);
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        List<Path> paths = new ArrayList<>();
        for (File f : chooser.getSelectedFiles()) paths.add(f.toPath());
        addRepositories(paths, targetGroup(), -1);
    }

    /** adds git working directories, @return the number added */
    int addRepositories(List<Path> paths, Group group, int index) {
        List<String> notRepos = new ArrayList<>();
        int added = 0;
        for (Path p : paths) {
            Path n = p.toAbsolutePath().normalize();
            if (!Files.exists(n.resolve(".git"))) {
                notRepos.add(n.toString());
                continue;
            }
            if (bookmarks.find(n) != null) continue;
            Repo r = new Repo(n.getFileName().toString(), n);
            if (index < 0 || index > group.children().size()) group.children().add(r);
            else group.children().add(index + added, r);
            added++;
        }
        save();
        rebuildLater(); // may be called from a drop
        if (!notRepos.isEmpty()) {
            javax.swing.SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this,
                    "Not a git working directory:\n" + String.join("\n", notRepos), "Add", JOptionPane.WARNING_MESSAGE));
        }
        return added;
    }

    private void newGroup() {
        String name = JOptionPane.showInputDialog(this, "Group name:", "New Group", JOptionPane.PLAIN_MESSAGE);
        if (name == null || name.isBlank()) return;
        targetGroup().children().add(new Group(name.strip()));
        save();
        rebuild();
    }

    /** starts editing the display name of the selected entry in place */
    private void rename() {
        TreePath p = tree.getSelectionPath();
        if (p == null || tree.getSelectionCount() != 1) return;
        tree.scrollPathToVisible(p);
        tree.startEditingAtPath(p);
    }

    /** the display name was edited in place */
    private void renamed(TreePath path, String name) {
        Entry e = (Entry) ((DefaultMutableTreeNode) path.getLastPathComponent()).getUserObject();
        if (name.strip().equals(e.name())) return;
        Entry renamed = bookmarks.rename(e, name);
        if (renamed == null) return;
        save();
        rebuildLater(); // called while the editor is being removed
        javax.swing.SwingUtilities.invokeLater(() -> select(List.of(renamed)));
    }

    private void select(List<Entry> entries) {
        List<TreePath> paths = new ArrayList<>();
        java.util.Enumeration<javax.swing.tree.TreeNode> e = rootNode.depthFirstEnumeration();
        while (e.hasMoreElements()) {
            DefaultMutableTreeNode n = (DefaultMutableTreeNode) e.nextElement();
            if (n.getUserObject() instanceof Entry entry && entries.contains(entry)) paths.add(new TreePath(n.getPath()));
        }
        tree.setSelectionPaths(paths.toArray(TreePath[]::new));
        if (!paths.isEmpty()) tree.scrollPathToVisible(paths.getFirst());
    }

    private void removeSelected() {
        Entry e = selectedEntry();
        if (e == null) return;
        String what = e instanceof Group g ? "the group \"" + g.name() + "\" and its bookmarks" : "the bookmark \"" + e.name() + "\"";
        if (JOptionPane.showConfirmDialog(this, "Remove " + what + "?\nFiles on disk are not touched.", "Remove",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
        bookmarks.remove(e);
        save();
        rebuild();
    }

    private void popup(MouseEvent e) {
        TreePath p = tree.getPathForLocation(e.getX(), e.getY());
        if (p != null && !tree.isPathSelected(p)) tree.setSelectionPath(p); // keeps a multiple selection
        JPopupMenu menu = new JPopupMenu();
        if (selectedRepos().size() == 2) {
            item(menu, "Move Folder Between Repositories…", this::moveFolder);
            menu.show(tree, e.getX(), e.getY());
            return;
        }
        if (p != null) tree.setSelectionPath(p);
        Entry entry = selectedEntry();
        if (entry instanceof Repo r) {
            item(menu, "Open", () -> opener.accept(r.path()));
            item(menu, "Show in Finder", () -> {
                try {
                    new ProcessBuilder("open", r.path().toString()).start();
                } catch (IOException ex) {
                    java.awt.Toolkit.getDefaultToolkit().beep();
                }
            });
            vavi.apps.gitup.model.Ide ide = vavi.apps.gitup.model.Ide.detect(r.path(), vavi.apps.gitup.model.Settings.get().ide());
            item(menu, "Open in " + ide.name(), () -> {
                try {
                    ide.open(r.path());
                } catch (IOException ex) {
                    java.awt.Toolkit.getDefaultToolkit().beep();
                }
            });
            item(menu, "Copy Path", () -> LogPanel.copy(r.path().toString()));
            menu.addSeparator();
        }
        if (entry != null) {
            item(menu, "Rename…", this::rename);
        }
        item(menu, "New Group…", this::newGroup);
        item(menu, "Add Existing Local Repository…", this::addExisting);
        item(menu, "Import SourceTree Bookmarks…", this::importSourceTree);
        if (entry != null) {
            menu.addSeparator();
            item(menu, "Remove…", this::removeSelected);
        }
        menu.show(tree, e.getX(), e.getY());
    }

    private static void item(JPopupMenu menu, String label, Runnable r) {
        JMenuItem i = new JMenuItem(label);
        i.addActionListener(ev -> r.run());
        menu.add(i);
    }

    // rendering

    /** reads the branch from .git/HEAD without libgit2 */
    static String branchOf(Path repo) {
        try {
            Path head = repo.resolve(".git/HEAD");
            if (!Files.isRegularFile(head)) return null;
            String s = Files.readString(head).strip();
            return s.startsWith("ref: refs/heads/") ? s.substring("ref: refs/heads/".length()) : s.length() >= 7 ? s.substring(0, 7) : s;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * groups are plain labels, repositories a painted two line cell. no html: parsing and laying
     * out an html view per row made every rebuild (each keystroke in the search field) slow.
     */
    private static class Renderer extends DefaultTreeCellRenderer {
        private final java.util.Map<Path, RepoStatus> status;
        private final java.util.Map<Path, Head> heads;
        private final RepoCell repoCell = new RepoCell();

        Renderer(java.util.Map<Path, RepoStatus> status, java.util.Map<Path, Head> heads) {
            this.status = status;
            this.heads = heads;
        }

        @Override
        public Component getTreeCellRendererComponent(JTree t, Object v, boolean sel, boolean exp, boolean leaf, int row, boolean focus) {
            Object o = ((DefaultMutableTreeNode) v).getUserObject();
            if (o instanceof Repo r) {
                Head head = heads.getOrDefault(r.path(), new Head(true, null)); // not read yet
                RepoStatus st = status.getOrDefault(r.path(), RepoStatus.NONE);
                vavi.apps.gitup.model.GitRepo.AheadBehind ab = st.ab();
                if (ab != null && !ab.branch().equals(head.branch())) ab = null; // checked out another branch since
                repoCell.set(t, r, head, ab, st.uncommitted(), sel ? getTextSelectionColor() : getTextNonSelectionColor());
                return repoCell;
            }
            super.getTreeCellRendererComponent(t, v, sel, exp, leaf, row, focus);
            setBorder(javax.swing.BorderFactory.createEmptyBorder(4, 2, 4, 2)); // roomier lines (rows have variable height)
            setIcon(o instanceof Group ? IconProvider.tinted(IconProvider.get().icon(IconProvider.Key.FOLDER, 16), IconProvider.LIGHT_BLUE) : null);
            setFont(t.getFont().deriveFont(java.awt.Font.BOLD));
            setToolTipText(null);
            return this;
        }
    }

    /**
     * edits the display name in place. started only by F2 or the menu, not by clicks
     * (a click on the selected row would race with double click to open and with dragging).
     */
    private static class Editor extends javax.swing.tree.DefaultTreeCellEditor {
        Editor(JTree tree, Renderer renderer) {
            super(tree, renderer);
        }

        @Override public boolean isCellEditable(java.util.EventObject e) {
            return e == null; // null: JTree.startEditingAtPath
        }

        @Override public Component getTreeCellEditorComponent(JTree t, Object v, boolean sel, boolean exp, boolean leaf, int row) {
            Component c = super.getTreeCellEditorComponent(t, v, sel, exp, leaf, row);
            if (editingComponent instanceof JTextField f) f.selectAll();
            return c;
        }

        /** the icons of the renderer, not the look and feel's default ones */
        @Override protected void determineOffset(JTree t, Object v, boolean sel, boolean exp, boolean leaf, int row) {
            Object o = ((DefaultMutableTreeNode) v).getUserObject();
            editingIcon = IconProvider.tinted(IconProvider.get().icon(o instanceof Group ? IconProvider.Key.FOLDER : IconProvider.Key.REPOSITORY, 16),
                    IconProvider.LIGHT_BLUE);
            offset = renderer.getIconTextGap() + editingIcon.getIconWidth();
        }
    }

    /** a repository row: icon, bold name, branch, ahead / behind, uncommitted, and the path below in small gray */
    private static class RepoCell extends JComponent {
        private static final java.awt.Color BRANCH = new java.awt.Color(0x0969da);
        private static final java.awt.Color AHEAD = new java.awt.Color(0x1a7f37);
        private static final java.awt.Color BEHIND = new java.awt.Color(0xbc4c00);
        private static final java.awt.Color UNCOMMITTED = new java.awt.Color(0x8250df);
        private static final int PAD = 4, GAP = 4, SPACE = 8;

        private final javax.swing.Icon icon = IconProvider.tinted(IconProvider.get().icon(IconProvider.Key.REPOSITORY, 16), IconProvider.LIGHT_BLUE);
        private java.awt.Font plain, bold, small;
        private String name, branch, ahead, behind, uncommitted, path;
        private java.awt.Color foreground;
        private String toolTip;

        void set(JTree t, Repo r, Head head, vavi.apps.gitup.model.GitRepo.AheadBehind ab, int changes, java.awt.Color fg) {
            if (plain != t.getFont()) {
                plain = t.getFont();
                bold = plain.deriveFont(java.awt.Font.BOLD);
                small = plain.deriveFont(plain.getSize2D() - 2);
            }
            name = r.name();
            branch = head.branch();
            ahead = ab != null && ab.ahead() > 0 ? "↑ " + ab.ahead() : null;
            behind = ab != null && ab.behind() > 0 ? "↓ " + ab.behind() : null;
            uncommitted = changes > 0 ? "✎ " + changes : null;
            path = r.path() + (head.exists() ? "" : " (missing)");
            foreground = fg;
            StringBuilder tip = new StringBuilder(esc(r.path().toString()));
            if (ab != null) tip.append("<br>").append(esc(ab.branch())).append(": ").append(ab.ahead()).append(" ahead, ")
                    .append(ab.behind()).append(" behind ").append(esc(ab.upstream())).append(" (as of the last fetch)");
            if (changes > 0) tip.append("<br>").append(changes).append(" uncommitted file").append(changes == 1 ? "" : "s");
            toolTip = ab == null && changes == 0 ? r.path().toString() : "<html>" + tip + "</html>";
        }

        /** asked by JTree.getToolTipText(), without registering every cell to the ToolTipManager */
        @Override public String getToolTipText() {
            return toolTip;
        }

        private static String esc(String s) {
            return s.replace("&", "&amp;").replace("<", "&lt;");
        }

        @Override public java.awt.Dimension getPreferredSize() {
            java.awt.FontMetrics fb = getFontMetrics(bold), fp = getFontMetrics(plain), fs = getFontMetrics(small);
            int w = fb.stringWidth(name);
            if (branch != null) w += SPACE + fp.stringWidth(branch);
            if (ahead != null) w += SPACE + fp.stringWidth(ahead);
            if (behind != null) w += SPACE + fp.stringWidth(behind);
            if (uncommitted != null) w += SPACE + fp.stringWidth(uncommitted);
            w = Math.max(w, fs.stringWidth(path));
            int h = Math.max(fb.getHeight(), fp.getHeight()) + fs.getHeight();
            return new java.awt.Dimension(2 + icon.getIconWidth() + GAP + w + 2, Math.max(h, icon.getIconHeight()) + PAD * 2);
        }

        @Override protected void paintComponent(java.awt.Graphics g) {
            java.awt.Graphics2D g2 = (java.awt.Graphics2D) g.create();
            try {
                java.awt.FontMetrics fb = getFontMetrics(bold), fp = getFontMetrics(plain), fs = getFontMetrics(small);
                int line1 = Math.max(fb.getHeight(), fp.getHeight());
                icon.paintIcon(this, g2, 2, PAD + (line1 - icon.getIconHeight()) / 2);
                int x = 2 + icon.getIconWidth() + GAP;
                int y = PAD + Math.max(fb.getAscent(), fp.getAscent());
                g2.setFont(bold);
                g2.setColor(foreground);
                javax.swing.plaf.basic.BasicGraphicsUtils.drawString(this, g2, name, x, y);
                x += fb.stringWidth(name);
                g2.setFont(plain);
                x = draw(g2, fp, branch, BRANCH, x, y);
                x = draw(g2, fp, ahead, AHEAD, x, y);
                x = draw(g2, fp, behind, BEHIND, x, y);
                draw(g2, fp, uncommitted, UNCOMMITTED, x, y);
                g2.setFont(small);
                g2.setColor(java.awt.Color.gray);
                javax.swing.plaf.basic.BasicGraphicsUtils.drawString(this, g2, path, 2 + icon.getIconWidth() + GAP, PAD + line1 + fs.getAscent());
            } finally {
                g2.dispose();
            }
        }

        private int draw(java.awt.Graphics2D g, java.awt.FontMetrics fm, String s, java.awt.Color c, int x, int y) {
            if (s == null) return x;
            g.setColor(c);
            javax.swing.plaf.basic.BasicGraphicsUtils.drawString(this, g, s, x + SPACE, y);
            return x + SPACE + fm.stringWidth(s);
        }

        // a renderer: skip the repaint / revalidate bookkeeping (as DefaultTreeCellRenderer does)
        @Override public void revalidate() {}
        @Override public void repaint(long tm, int x, int y, int w, int h) {}
        @Override public void repaint(java.awt.Rectangle r) {}
        @Override public void repaint() {}
        @Override protected void firePropertyChange(String p, Object o, Object n) {}
    }

    // drag and drop

    private static final DataFlavor ENTRY = localFlavor();

    private static DataFlavor localFlavor() {
        try {
            return new DataFlavor(DataFlavor.javaJVMLocalObjectMimeType + ";class=" + Entry.class.getName(), "bookmark", Entry.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    private class Handler extends TransferHandler {
        @Override public int getSourceActions(JComponent c) { return MOVE; }

        @Override protected Transferable createTransferable(JComponent c) {
            Entry e = selectedEntry();
            if (e == null) return null;
            return new Transferable() {
                @Override public DataFlavor[] getTransferDataFlavors() { return new DataFlavor[] {ENTRY}; }
                @Override public boolean isDataFlavorSupported(DataFlavor f) { return ENTRY.equals(f); }
                @Override public Object getTransferData(DataFlavor f) throws UnsupportedFlavorException {
                    if (!ENTRY.equals(f)) throw new UnsupportedFlavorException(f);
                    return e;
                }
            };
        }

        @Override public boolean canImport(TransferSupport s) {
            if (s.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) return true;
            if (!s.isDataFlavorSupported(ENTRY) || !s.isDrop()) return false;
            Group target = dropGroup(s);
            try {
                Entry moving = (Entry) s.getTransferable().getTransferData(ENTRY);
                return !(moving instanceof Group g && (g == target || contains(g, target)));
            } catch (Exception ex) {
                return false;
            }
        }

        @Override public boolean importData(TransferSupport s) {
            if (!canImport(s)) return false;
            Group target = dropGroup(s);
            int index = dropIndex(s);
            try {
                if (s.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    @SuppressWarnings("unchecked")
                    List<File> files = (List<File>) s.getTransferable().getTransferData(DataFlavor.javaFileListFlavor);
                    addRepositories(files.stream().map(File::toPath).toList(), target, index);
                    return true;
                }
                Entry moving = (Entry) s.getTransferable().getTransferData(ENTRY);
                move(moving, target, index);
                return true;
            } catch (Exception ex) {
                return false;
            }
        }

        private Group dropGroup(TransferSupport s) {
            if (!s.isDrop()) return bookmarks.root();
            TreePath p = ((JTree.DropLocation) s.getDropLocation()).getPath();
            if (p == null) return bookmarks.root();
            Object o = ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject();
            if (o instanceof Group g) return g;
            if (o instanceof Repo) {
                DefaultMutableTreeNode parent = (DefaultMutableTreeNode) ((DefaultMutableTreeNode) p.getLastPathComponent()).getParent();
                return parent != null && parent.getUserObject() instanceof Group g ? g : bookmarks.root();
            }
            return bookmarks.root();
        }

        /** insert position among the (unfiltered) children, -1 for the end */
        private int dropIndex(TransferSupport s) {
            if (!s.isDrop()) return -1;
            JTree.DropLocation l = (JTree.DropLocation) s.getDropLocation();
            if (l.getChildIndex() < 0 || l.getPath() == null) return -1;
            DefaultMutableTreeNode parent = (DefaultMutableTreeNode) l.getPath().getLastPathComponent();
            if (l.getChildIndex() >= parent.getChildCount()) return -1;
            Object before = ((DefaultMutableTreeNode) parent.getChildAt(l.getChildIndex())).getUserObject();
            return dropGroup(s).children().indexOf(before);
        }
    }

    private static boolean contains(Group g, Group target) {
        for (Entry e : g.children()) {
            if (e == target || e instanceof Group c && contains(c, target)) return true;
        }
        return false;
    }

    /** moves an entry into a group at the index (-1: at the end) */
    void move(Entry entry, Group target, int index) {
        int old = target.children().indexOf(entry);
        bookmarks.remove(entry);
        if (old >= 0 && index > old) index--;
        if (index < 0 || index > target.children().size()) target.children().add(entry);
        else target.children().add(index, entry);
        save();
        rebuildLater();
    }
}
