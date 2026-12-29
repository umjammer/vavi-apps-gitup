/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package vavi.apps.gitup.model;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import com.sun.jna.NativeLong;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.NativeLongByReference;
import com.sun.jna.ptr.PointerByReference;

import vavi.apps.gitup.jna.LibGit2;
import vavi.apps.gitup.jna.Structs.GitDiffDelta;
import vavi.apps.gitup.jna.Structs.GitDiffHunk;
import vavi.apps.gitup.jna.Structs.GitDiffOptions;
import vavi.apps.gitup.jna.Structs.GitOid;
import vavi.apps.gitup.jna.Structs.GitStatusEntry;
import vavi.apps.gitup.jna.Structs.GitStatusOptions;
import vavi.apps.gitup.jna.Structs.GitStrarray;

import static vavi.apps.gitup.jna.LibGit2.*;
import static vavi.apps.gitup.model.GitException.check;


/**
 * a git repository backed by libgit2 inside GitUpKit.
 * <p>
 * not thread safe, confine every call to one thread (see {@code GitExecutor}).
 * {@link LazyPatch} returned from here may be read from other threads.
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-09-25 nsano initial version <br>
 */
public class GitRepo implements AutoCloseable {

    private static final LibGit2 git = LibGit2.INSTANCE;

    private Pointer repo;
    private final Path workdir;

    /** a reference */
    public record Ref(String name, String shorthand, Kind kind, String target) {
        public enum Kind { LOCAL, REMOTE, TAG, OTHER }
    }

    /** index and working directory changes */
    public record Status(List<FileChange> staged, List<FileChange> unstaged) {}

    public GitRepo(Path path) {
        PointerByReference pp = new PointerByReference();
        check(git.git_repository_open(pp, path.toAbsolutePath().toString()), "open " + path);
        repo = pp.getValue();
        String wd = git.git_repository_workdir(repo);
        if (wd == null) {
            git.git_repository_free(repo);
            throw new GitException("bare repositories are not supported: " + path);
        }
        workdir = Path.of(wd);
    }

    Pointer handle() {
        if (repo == null) throw new IllegalStateException("closed");
        return repo;
    }

    public Path workdir() {
        return workdir;
    }

    private CommandLog commandLog = new CommandLog();

    /** the equivalent git commands of what this repository object does */
    public CommandLog commandLog() {
        return commandLog;
    }

    public void setCommandLog(CommandLog commandLog) {
        this.commandLog = commandLog;
    }

    private void cmd(String command) {
        commandLog.add(command);
    }

    private void cmd(String command, String note) {
        commandLog.add(command, note);
    }

    private static String q(String s) {
        return CommandLog.quote(s);
    }

    private static List<String> pathsOf(Collection<FileChange> files) {
        List<String> list = new ArrayList<>();
        for (FileChange f : files) {
            list.add(f.path());
            if (f.oldPath() != null && !f.oldPath().equals(f.path())) list.add(f.oldPath());
        }
        return list;
    }

    /** the .git directory */
    public Path gitDir() {
        return Path.of(git.git_repository_path(handle()));
    }

    @Override
    public void close() {
        if (repo != null) {
            git.git_repository_free(repo);
            repo = null;
        }
    }

    // head / refs

    public boolean isHeadUnborn() {
        return git.git_repository_head_unborn(handle()) == 1;
    }

    public boolean isHeadDetached() {
        return git.git_repository_head_detached(handle()) == 1;
    }

    /** @return the branch short name, "HEAD" when detached, null when unborn */
    public String headBranch() {
        PointerByReference pp = new PointerByReference();
        int rc = git.git_repository_head(pp, handle());
        if (rc == GIT_EUNBORNBRANCH || rc == GIT_ENOTFOUND) return null;
        check(rc, "head");
        try {
            return git.git_reference_is_branch(pp.getValue()) == 1 ? git.git_reference_shorthand(pp.getValue()) : "HEAD";
        } finally {
            git.git_reference_free(pp.getValue());
        }
    }

    /** commits of the current branch not in its upstream (ahead) and of the upstream not in the branch (behind) */
    public record AheadBehind(String branch, String upstream, int ahead, int behind) {}

    /** @return against the upstream of the current branch (as of the last fetch), null when detached, unborn or without upstream */
    public AheadBehind aheadBehind() {
        String branch = headBranch();
        if (branch == null || "HEAD".equals(branch)) return null;
        String upstream = upstream(branch);
        if (upstream == null) return null;
        return aheadBehind(branch, upstream);
    }

    /**
     * @param remote the remote to compare with, null for the upstream
     * @return against the upstream when it is on the remote, else against "remote/branch" (as of the last fetch),
     *         null when detached, unborn, or there is nothing to compare with
     */
    public AheadBehind aheadBehind(String remote) {
        if (remote == null) return aheadBehind();
        String branch = headBranch();
        if (branch == null || "HEAD".equals(branch)) return null;
        String upstream = upstream(branch);
        return aheadBehind(branch, upstream != null && upstream.startsWith(remote + "/") ? upstream : remote + "/" + branch);
    }

    private AheadBehind aheadBehind(String branch, String upstream) {
        PointerByReference op = new PointerByReference();
        if (git.git_revparse_single(op, handle(), "refs/remotes/" + upstream) != 0) return null; // upstream gone
        GitOid remote = new GitOid(); // own memory, the object's id is freed with it
        try {
            remote.id = new GitOid(git.git_object_id(op.getValue())).id.clone();
        } finally {
            git.git_object_free(op.getValue());
        }
        GitOid local = new GitOid();
        git.git_oid_fromstr(local, revparse("HEAD"));
        com.sun.jna.ptr.NativeLongByReference a = new com.sun.jna.ptr.NativeLongByReference(), b = new com.sun.jna.ptr.NativeLongByReference();
        check(git.git_graph_ahead_behind(a, b, handle(), local, remote), "ahead behind");
        return new AheadBehind(branch, upstream, a.getValue().intValue(), b.getValue().intValue());
    }

    /** @return the commit id HEAD points to, null when unborn */
    public String headOid() {
        return isHeadUnborn() ? null : revparse("HEAD");
    }

    /** @return commit id hex of the spec */
    public String revparse(String spec) {
        PointerByReference pp = new PointerByReference();
        check(git.git_revparse_single(pp, handle(), spec), "revparse " + spec);
        try {
            return git.git_oid_tostr_s(git.git_object_id(pp.getValue()));
        } finally {
            git.git_object_free(pp.getValue());
        }
    }

    /** @return all refs (branches, remote branches, tags), targets are peeled to commits */
    public List<Ref> refs() {
        return refs(false);
    }

    /**
     * the default branches of the remotes ("origin/HEAD", symbolic), not in {@link #refs()}:
     * they are labels in the log only, not branches to check out, push or delete
     */
    public List<Ref> remoteHeads() {
        return refs(true);
    }

    /** @param remoteHeads true: only the remotes' HEADs, false: everything but them */
    private List<Ref> refs(boolean remoteHeads) {
        List<Ref> list = new ArrayList<>();
        PointerByReference ip = new PointerByReference();
        check(git.git_reference_iterator_new(ip, handle()), "refs");
        Pointer iter = ip.getValue();
        try {
            PointerByReference rp = new PointerByReference();
            while (git.git_reference_next(rp, iter) == 0) {
                Pointer ref = rp.getValue();
                try {
                    String name = git.git_reference_name(ref);
                    Ref.Kind kind = git.git_reference_is_branch(ref) == 1 ? Ref.Kind.LOCAL
                            : git.git_reference_is_remote(ref) == 1 ? Ref.Kind.REMOTE
                            : git.git_reference_is_tag(ref) == 1 ? Ref.Kind.TAG : Ref.Kind.OTHER;
                    if ((kind == Ref.Kind.REMOTE && name.endsWith("/HEAD")) != remoteHeads) continue;
                    String target = null;
                    PointerByReference op = new PointerByReference();
                    if (git.git_reference_peel(op, ref, GIT_OBJECT_COMMIT) == 0) {
                        target = git.git_oid_tostr_s(git.git_object_id(op.getValue()));
                        git.git_object_free(op.getValue());
                    }
                    list.add(new Ref(name, git.git_reference_shorthand(ref), kind, target));
                } finally {
                    git.git_reference_free(ref);
                }
            }
        } finally {
            git.git_reference_iterator_free(iter);
        }
        return list;
    }

    /** @return commit id to ref short names */
    /** the labels of the log: commit → refs pointing at it, the remotes' HEADs too */
    public Map<String, List<Ref>> refsByTarget() {
        Map<String, List<Ref>> map = new HashMap<>();
        List<Ref> labels = new ArrayList<>(refs());
        labels.addAll(remoteHeads());
        for (Ref r : labels) {
            if (r.target() != null) map.computeIfAbsent(r.target(), k -> new ArrayList<>()).add(r);
        }
        return map;
    }

    // status

    public Status status() {
        GitStatusOptions opts = new GitStatusOptions();
        git.git_status_options_init(opts, 1);
        opts.show = GIT_STATUS_SHOW_INDEX_AND_WORKDIR;
        opts.flags = GIT_STATUS_OPT_INCLUDE_UNTRACKED | GIT_STATUS_OPT_RECURSE_UNTRACKED_DIRS
                | GIT_STATUS_OPT_RENAMES_HEAD_TO_INDEX | GIT_STATUS_OPT_SORT_CASE_SENSITIVELY;
        PointerByReference lp = new PointerByReference();
        check(git.git_status_list_new(lp, handle(), opts), "status");
        Pointer list = lp.getValue();
        List<FileChange> staged = new ArrayList<>();
        List<FileChange> unstaged = new ArrayList<>();
        try {
            long n = git.git_status_list_entrycount(list).longValue();
            for (long i = 0; i < n; i++) {
                GitStatusEntry e = new GitStatusEntry(git.git_status_byindex(list, new NativeLong(i)));
                int s = e.status;
                if ((s & GIT_STATUS_CONFLICTED) != 0) {
                    GitDiffDelta d = new GitDiffDelta(e.index_to_workdir != null ? e.index_to_workdir : e.head_to_index);
                    unstaged.add(new FileChange(d.new_file.path, d.old_file.path, FileChange.Kind.CONFLICTED, false));
                    continue;
                }
                if (e.head_to_index != null) {
                    GitDiffDelta d = new GitDiffDelta(e.head_to_index);
                    staged.add(new FileChange(d.new_file.path, d.old_file.path, FileChange.Kind.ofDelta(d.status), true));
                }
                if (e.index_to_workdir != null) {
                    GitDiffDelta d = new GitDiffDelta(e.index_to_workdir);
                    unstaged.add(new FileChange(d.new_file.path, d.old_file.path, FileChange.Kind.ofDelta(d.status), false));
                }
            }
        } finally {
            git.git_status_list_free(list);
        }
        return new Status(staged, unstaged);
    }

    // diff

    private int contextLines = 3;

    /** lines of context around changes in the patches opened from now on */
    public void setContextLines(int contextLines) {
        this.contextLines = contextLines;
    }

    private boolean ignoreWhitespace;

    /** true: whitespace differences are ignored in the patches opened from now on */
    public void setIgnoreWhitespace(boolean ignoreWhitespace) {
        this.ignoreWhitespace = ignoreWhitespace;
    }

    private GitDiffOptions diffOptions(String path, boolean untracked) {
        return diffOptions(path, untracked, ignoreWhitespace);
    }

    private GitDiffOptions diffOptions(String path, boolean untracked, boolean ignoreWhitespace) {
        GitDiffOptions o = new GitDiffOptions();
        git.git_diff_options_init(o, 1);
        o.context_lines = contextLines;
        o.flags = GIT_DIFF_DISABLE_PATHSPEC_MATCH;
        if (ignoreWhitespace) o.flags |= GIT_DIFF_IGNORE_WHITESPACE;
        if (untracked) o.flags |= GIT_DIFF_INCLUDE_UNTRACKED | GIT_DIFF_RECURSE_UNTRACKED_DIRS | GIT_DIFF_SHOW_UNTRACKED_CONTENT;
        o.pathspec = new GitStrarray();
        if (path != null) o.pathspec.set(path);
        return o;
    }

    private Pointer index() {
        PointerByReference ip = new PointerByReference();
        check(git.git_repository_index(ip, handle()), "index");
        // GitUpKit may have written the index file (history rewrite conflicts), reload it when it changed
        check(git.git_index_read(ip.getValue(), 0), "read index");
        return ip.getValue();
    }

    /**
     * reloads the index cached by the handle: applying a stash does not look at the file by itself, a stale index
     * (GitUpKit wrote the file, e.g. an aborted history rewrite) is refused as "uncommitted changes exist in the index"
     */
    private void reloadIndex() {
        git.git_index_free(index());
    }

    /** @return HEAD tree, null when unborn */
    private Pointer headTree0() {
        if (isHeadUnborn()) return null;
        return commitTree(revparse("HEAD"));
    }

    private Pointer commitTree(String oid) {
        Pointer commit = lookupCommit(oid);
        try {
            PointerByReference tp = new PointerByReference();
            check(git.git_commit_tree(tp, commit), "tree");
            return tp.getValue();
        } finally {
            git.git_commit_free(commit);
        }
    }

    Pointer lookupCommit(String oid) {
        GitOid id = new GitOid();
        check(git.git_oid_fromstr(id, oid), "oid");
        PointerByReference cp = new PointerByReference();
        check(git.git_commit_lookup(cp, handle(), id), "commit " + oid);
        return cp.getValue();
    }

    /**
     * opens a patch of one working copy file. only that file is diffed.
     *
     * @return null when there is no difference any more
     */
    public LazyPatch openPatch(FileChange file) {
        String[] paths = file.oldPath() != null && !file.oldPath().equals(file.path())
                ? new String[] {file.oldPath(), file.path()} : new String[] {file.path()};
        return openPatch(file, !file.staged(), ws -> {
            GitDiffOptions o = diffOptions(null, !file.staged(), ws);
            o.pathspec.set(paths);
            PointerByReference dp = new PointerByReference();
            Pointer index = index();
            try {
                if (file.staged()) {
                    Pointer tree = headTree0();
                    try {
                        check(git.git_diff_tree_to_index(dp, handle(), tree, index, o), "diff");
                    } finally {
                        if (tree != null) git.git_tree_free(tree);
                    }
                } else {
                    check(git.git_diff_index_to_workdir(dp, handle(), index, o), "diff");
                }
            } finally {
                git.git_index_free(index);
            }
            return dp.getValue();
        });
    }

    /** opens a patch of one file in a commit (against its first parent) */
    public LazyPatch openPatch(String commitOid, FileChange file) {
        return openPatch(commitOid, commitOid, file);
    }

    /** opens a patch of one file changed from the first parent of oldest to newest */
    public LazyPatch openPatch(String oldestOid, String newestOid, FileChange file) {
        String[] paths = file.oldPath() != null && !file.oldPath().equals(file.path())
                ? new String[] {file.oldPath(), file.path()} : new String[] {file.path()};
        return openPatch(file, false, ws -> {
            Pointer[] trees = rangeTrees(oldestOid, newestOid);
            try {
                GitDiffOptions o = diffOptions(null, false, ws);
                o.pathspec.set(paths);
                PointerByReference dp = new PointerByReference();
                check(git.git_diff_tree_to_tree(dp, handle(), trees[0], trees[1], o), "diff");
                return dp.getValue();
            } finally {
                freeTrees(trees);
            }
        });
    }

    /**
     * @param workdir the new side of the diff is the working directory
     * @param differ makes the diff of the file, ignoring whitespace or not
     * @return null when there is no difference
     */
    private LazyPatch openPatch(FileChange file, boolean workdir, Function<Boolean, Pointer> differ) {
        Pointer diff = differ.apply(ignoreWhitespace);
        if (git.git_diff_num_deltas(diff).longValue() == 0) {
            git.git_diff_free(diff);
            return null;
        }
        boolean ignored = false;
        if (ignoreWhitespace) {
            // the actions stay usable when no whitespace change was left out: the patch applies as is
            Pointer full = differ.apply(false);
            try {
                ignored = !sameHunks(diff, full, workdir);
            } finally {
                git.git_diff_free(full);
            }
        }
        return new LazyPatch(diff, 0, file, ignored, workdir);
    }

    /**
     * @param workdir the new side of the diffs is the working directory
     * @return true when the first deltas of both diffs have the same hunks (ranges and line counts)
     */
    private boolean sameHunks(Pointer a, Pointer b, boolean workdir) {
        if (git.git_diff_num_deltas(b).longValue() == 0) return false;
        PointerByReference pa = new PointerByReference();
        PointerByReference pb = new PointerByReference();
        check(git.git_patch_from_diff(pa, a, new NativeLong(0)), "patch");
        try {
            check(git.git_patch_from_diff(pb, b, new NativeLong(0)), "patch");
            try {
                if (pa.getValue() == null || pb.getValue() == null) return pa.getValue() == pb.getValue();
                int n = git.git_patch_num_hunks(pa.getValue()).intValue();
                if (n != git.git_patch_num_hunks(pb.getValue()).intValue()) return false;
                PointerByReference hp = new PointerByReference();
                NativeLongByReference la = new NativeLongByReference();
                NativeLongByReference lb = new NativeLongByReference();
                for (int i = 0; i < n; i++) {
                    check(git.git_patch_get_hunk(hp, la, pa.getValue(), new NativeLong(i)), "hunk");
                    GitDiffHunk ha = new GitDiffHunk(hp.getValue());
                    check(git.git_patch_get_hunk(hp, lb, pb.getValue(), new NativeLong(i)), "hunk");
                    GitDiffHunk hb = new GitDiffHunk(hp.getValue());
                    if (ha.old_start != hb.old_start || ha.old_lines != hb.old_lines
                            || ha.new_start != hb.new_start || ha.new_lines != hb.new_lines
                            || la.getValue().longValue() != lb.getValue().longValue()) return false;
                }
                return true;
            } finally {
                LazyPatch.freePatch(pb.getValue(), b, 0, workdir);
            }
        } finally {
            LazyPatch.freePatch(pa.getValue(), a, 0, workdir);
        }
    }

    /** @return [first parent tree of oldest (nullable), tree of newest] */
    private Pointer[] rangeTrees(String oldestOid, String newestOid) {
        if (oldestOid.equals(newestOid)) return commitTrees(newestOid);
        Pointer[] base = commitTrees(oldestOid);
        if (base[1] != null) git.git_tree_free(base[1]);
        return new Pointer[] {base[0], commitTree(newestOid)};
    }

    /** @return [parent tree (nullable), commit tree] */
    Pointer[] commitTrees(String commitOid) {
        Pointer commit = lookupCommit(commitOid);
        try {
            PointerByReference tp = new PointerByReference();
            check(git.git_commit_tree(tp, commit), "tree");
            Pointer parentTree = null;
            if (git.git_commit_parentcount(commit) > 0) {
                parentTree = commitTree(git.git_oid_tostr_s(git.git_commit_parent_id(commit, 0)));
            }
            return new Pointer[] {parentTree, tp.getValue()};
        } finally {
            git.git_commit_free(commit);
        }
    }

    static void freeTrees(Pointer[] trees) {
        for (Pointer t : trees) if (t != null) git.git_tree_free(t);
    }

    /** @return files changed in the commit (against its first parent) */
    public List<FileChange> commitFiles(String commitOid) {
        return rangeFiles(commitOid, commitOid);
    }

    /** @return files changed from the first parent of oldest to newest (a range of commits, like SourceTree's multi selection) */
    public List<FileChange> rangeFiles(String oldestOid, String newestOid) {
        Pointer[] trees = rangeTrees(oldestOid, newestOid);
        PointerByReference dp = new PointerByReference();
        try {
            check(git.git_diff_tree_to_tree(dp, handle(), trees[0], trees[1], diffOptions(null, false)), "diff");
        } finally {
            freeTrees(trees);
        }
        Pointer diff = dp.getValue();
        try {
            List<FileChange> list = new ArrayList<>();
            long n = git.git_diff_num_deltas(diff).longValue();
            for (long i = 0; i < n; i++) {
                GitDiffDelta d = new GitDiffDelta(git.git_diff_get_delta(diff, new NativeLong(i)));
                list.add(new FileChange(d.new_file.path, d.old_file.path, FileChange.Kind.ofDelta(d.status), true));
            }
            return list;
        } finally {
            git.git_diff_free(diff);
        }
    }

    // staging

    /** stages whole files */
    public void stage(Collection<FileChange> files) {
        cmd("git add " + CommandLog.paths(pathsOf(files)));
        Pointer index = index();
        try {
            for (FileChange f : files) {
                if (f.kind() == FileChange.Kind.DELETED) {
                    check(git.git_index_remove_bypath(index, f.path()), "remove " + f.path());
                } else {
                    check(git.git_index_add_bypath(index, f.path()), "add " + f.path());
                    if (f.oldPath() != null && !f.oldPath().equals(f.path()) && Files.notExists(workdir.resolve(f.oldPath()))) {
                        check(git.git_index_remove_bypath(index, f.oldPath()), "remove " + f.oldPath());
                    }
                }
            }
            check(git.git_index_write(index), "write index");
        } finally {
            git.git_index_free(index);
        }
    }

    /** unstages whole files (resets the index entries to HEAD) */
    public void unstage(Collection<FileChange> files) {
        cmd(isHeadUnborn() ? "git rm --cached -q " + CommandLog.paths(pathsOf(files)) : "git reset -q HEAD " + CommandLog.paths(pathsOf(files)));
        List<String> paths = new ArrayList<>();
        for (FileChange f : files) {
            paths.add(f.path());
            if (f.oldPath() != null && !f.oldPath().equals(f.path())) paths.add(f.oldPath());
        }
        if (isHeadUnborn()) {
            Pointer index = index();
            try {
                for (String p : paths) check(git.git_index_remove_bypath(index, p), "remove " + p);
                check(git.git_index_write(index), "write index");
            } finally {
                git.git_index_free(index);
            }
            return;
        }
        PointerByReference op = new PointerByReference();
        check(git.git_revparse_single(op, handle(), "HEAD"), "HEAD");
        try {
            GitStrarray sa = new GitStrarray();
            sa.set(paths.toArray(String[]::new));
            check(git.git_reset_default(handle(), op.getValue(), sa), "reset");
        } finally {
            git.git_object_free(op.getValue());
        }
    }

    /** applies a unified diff to the index or the working directory */
    public void apply(String patchText, int location) {
        cmd("git apply" + (location == GIT_APPLY_LOCATION_INDEX ? " --cached" : location == GIT_APPLY_LOCATION_BOTH ? " --index" : "")
                + " <<'EOF'\n" + patchText + (patchText.endsWith("\n") ? "" : "\n") + "EOF");
        apply0(patchText, location);
    }

    private void apply0(String patchText, int location) {
        byte[] b = patchText.getBytes(StandardCharsets.UTF_8);
        PointerByReference dp = new PointerByReference();
        check(git.git_diff_from_buffer(dp, b, new NativeLong(b.length)), "parse patch");
        try {
            check(git.git_apply(handle(), dp.getValue(), location, null), "apply");
        } finally {
            git.git_diff_free(dp.getValue());
        }
    }

    /** stages the selected rows of an unstaged patch */
    public void stageLines(LazyPatch patch, BitSet rows) {
        String p = PartialPatchBuilder.build(patch, rows, false);
        if (p != null) apply(p, GIT_APPLY_LOCATION_INDEX);
    }

    /** unstages the selected rows of a staged patch */
    public void unstageLines(LazyPatch patch, BitSet rows) {
        String p = PartialPatchBuilder.build(patch, rows, true);
        if (p != null) apply(p, GIT_APPLY_LOCATION_INDEX);
    }

    /** discards the selected rows of an unstaged patch from the working directory */
    public void discardLines(LazyPatch patch, BitSet rows) {
        String p = PartialPatchBuilder.build(patch, rows, true);
        if (p != null) apply(p, GIT_APPLY_LOCATION_WORKDIR);
    }

    /**
     * applies the inverse of the selected rows of a commit's patch to the working directory
     * (SourceTree's "Reverse hunk"). fails when the file changed there since.
     */
    public void reverseLines(LazyPatch patch, BitSet rows) {
        String p = PartialPatchBuilder.build(patch, rows, true);
        if (p == null) return;
        try {
            apply(p, GIT_APPLY_LOCATION_WORKDIR);
        } catch (GitException e) {
            throw new GitException("cannot reverse in " + patch.file().path()
                    + ": the working copy does not match the commit there (" + e.getMessage() + ")", e.code());
        }
    }

    /** discards whole working directory changes, untracked files are deleted */
    public void discard(Collection<FileChange> files) {
        List<String> untracked = files.stream().filter(f -> f.kind() == FileChange.Kind.UNTRACKED).map(FileChange::path).toList();
        List<String> tracked = files.stream().filter(f -> f.kind() != FileChange.Kind.UNTRACKED).map(FileChange::path).toList();
        if (!tracked.isEmpty()) cmd("git checkout " + CommandLog.paths(tracked));
        if (!untracked.isEmpty()) cmd("rm " + CommandLog.paths(untracked));
        for (FileChange f : files) {
            if (f.kind() == FileChange.Kind.UNTRACKED) {
                try {
                    Files.deleteIfExists(workdir.resolve(f.path()));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                continue;
            }
            try (LazyPatch patch = openPatch(new FileChange(f.path(), f.oldPath(), f.kind(), false))) {
                if (patch == null) continue;
                if (patch.isBinary()) {
                    checkoutIndex(f.path());
                    continue;
                }
                String p = PartialPatchBuilder.build(patch, PartialPatchBuilder.all(patch), true);
                if (p != null) apply0(p, GIT_APPLY_LOCATION_WORKDIR);
            }
        }
    }

    /** overwrites the working directory files with the index (used for binary files, a patch cannot do) */
    private void checkoutIndex(String... paths) {
        GitStrarray sa = new GitStrarray();
        sa.set(paths);
        Pointer opts = LibGit2.forceCheckoutOptions();
        opts.setInt(4, GIT_CHECKOUT_FORCE | GIT_CHECKOUT_DISABLE_PATHSPEC_MATCH);
        opts.setPointer(LibGit2.CHECKOUT_OPTIONS_PATHS, sa.strings);
        opts.setNativeLong(LibGit2.CHECKOUT_OPTIONS_PATHS + com.sun.jna.Native.POINTER_SIZE, sa.count);
        check(git.git_checkout_index(handle(), null, opts), "checkout index");
        java.lang.ref.Reference.reachabilityFence(sa);
    }

    // commit

    /** repository state */
    public enum State { NONE, MERGE, REBASE, CHERRY_PICK, OTHER }

    public State state() {
        return switch (git.git_repository_state(handle())) {
            case GIT_REPOSITORY_STATE_NONE -> State.NONE;
            case GIT_REPOSITORY_STATE_MERGE -> State.MERGE;
            case GIT_REPOSITORY_STATE_CHERRYPICK -> State.CHERRY_PICK;
            case GIT_REPOSITORY_STATE_REBASE, GIT_REPOSITORY_STATE_REBASE_INTERACTIVE, GIT_REPOSITORY_STATE_REBASE_MERGE -> State.REBASE;
            default -> State.OTHER;
        };
    }

    /** @return .git/MERGE_MSG, null when none */
    public String mergeMessage() {
        Path p = Path.of(git.git_repository_path(handle())).resolve("MERGE_MSG");
        try {
            return Files.exists(p) ? Files.readString(p) : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** @return the message of HEAD, null when unborn */
    public String headMessage() {
        if (isHeadUnborn()) return null;
        Pointer c = lookupCommit(revparse("HEAD"));
        try {
            return git.git_commit_message(c);
        } finally {
            git.git_commit_free(c);
        }
    }

    private Pointer writeIndexTree() {
        Pointer index = index();
        GitOid treeId = new GitOid();
        try {
            if (git.git_index_has_conflicts(index) == 1) throw new GitException("unresolved conflicts, stage the resolved files first");
            check(git.git_index_write_tree(treeId, index), "write tree");
        } finally {
            git.git_index_free(index);
        }
        PointerByReference tp = new PointerByReference();
        check(git.git_tree_lookup(tp, handle(), treeId), "tree");
        return tp.getValue();
    }

    private Pointer signature() {
        PointerByReference sp = new PointerByReference();
        check(git.git_signature_default(sp, handle()), "signature (set user.name and user.email)");
        return sp.getValue();
    }

    /**
     * commits the index on HEAD. while merging, MERGE_HEAD becomes the second parent
     * and the merge state is cleaned up.
     *
     * @return new commit id
     */
    public String commit(String message) {
        State state = state();
        cmd("git commit -m " + CommandLog.message(message), state == State.MERGE ? "a merge commit (MERGE_HEAD is the second parent)" : null);
        return commit0(message);
    }

    private String commit0(String message) {
        State state = state();
        boolean merging = state == State.MERGE;
        Pointer tree = writeIndexTree();
        Pointer sig = null;
        List<Pointer> parents = new ArrayList<>();
        try {
            sig = signature();
            if (!isHeadUnborn()) parents.add(lookupCommit(revparse("HEAD")));
            if (merging) parents.add(lookupCommit(revparse("MERGE_HEAD")));
            GitOid id = new GitOid();
            check(git.git_commit_create(id, handle(), "HEAD", sig, sig, null, message, tree,
                    new NativeLong(parents.size()), parents.isEmpty() ? null : parents.toArray(Pointer[]::new)), "commit");
            if (merging || state == State.CHERRY_PICK) git.git_repository_state_cleanup(handle());
            return id.hex();
        } finally {
            parents.forEach(git::git_commit_free);
            if (sig != null) git.git_signature_free(sig);
            git.git_tree_free(tree);
        }
    }

    /** replaces HEAD with a commit of the index and the message (author is kept), @return new commit id */
    public String amend(String message) {
        cmd("git commit --amend -m " + CommandLog.message(message));
        if (isHeadUnborn()) throw new GitException("nothing to amend");
        Pointer tree = writeIndexTree();
        Pointer sig = null;
        Pointer head = lookupCommit(revparse("HEAD"));
        try {
            sig = signature();
            GitOid id = new GitOid();
            check(git.git_commit_amend(id, head, "HEAD", null, sig, null, message, tree), "amend");
            return id.hex();
        } finally {
            git.git_commit_free(head);
            if (sig != null) git.git_signature_free(sig);
            git.git_tree_free(tree);
        }
    }

    /** index and working directory to HEAD (git reset --hard HEAD), untracked files are kept */
    public void resetHardToHead() {
        cmd("git reset --hard HEAD");
        resetHardToHead0();
    }

    private void resetHardToHead0() {
        PointerByReference op = new PointerByReference();
        check(git.git_revparse_single(op, handle(), "HEAD"), "HEAD");
        try {
            check(git.git_reset(handle(), op.getValue(), GIT_RESET_HARD, null), "reset");
        } finally {
            git.git_object_free(op.getValue());
        }
    }

    /** @return the tree id of HEAD, null when unborn */
    public String headTree() {
        if (isHeadUnborn()) return null;
        Pointer t = headTree0();
        try {
            return git.git_oid_tostr_s(git.git_object_id(t));
        } finally {
            git.git_tree_free(t);
        }
    }

    /** aborts a merge in progress: hard reset to HEAD and cleans up the merge state */
    public void abortMerge() {
        cmd(state() == State.CHERRY_PICK ? "git cherry-pick --abort" : "git merge --abort");
        PointerByReference op = new PointerByReference();
        check(git.git_revparse_single(op, handle(), "HEAD"), "HEAD");
        try {
            check(git.git_reset(handle(), op.getValue(), GIT_RESET_HARD, null), "reset");
        } finally {
            git.git_object_free(op.getValue());
        }
        git.git_repository_state_cleanup(handle());
    }

    // branches

    /** checks out a local branch (safe checkout, fails on conflicting local changes) */
    public void checkout(String localBranch) {
        checkout(localBranch, false);
    }

    /** @param force discard local changes that conflict */
    public void checkout(String localBranch, boolean force) {
        cmd("git checkout " + (force ? "-f " : "") + q(localBranch));
        checkout0(localBranch, force);
    }

    private void checkout0(String localBranch, boolean force) {
        String refname = "refs/heads/" + localBranch;
        checkoutTree(refname, force);
        check(git.git_repository_set_head(handle(), refname), "set HEAD");
    }

    /** checks out a commit, HEAD becomes detached */
    public void checkoutDetached(String commitOid, boolean force) {
        cmd("git checkout " + (force ? "-f " : "") + "--detach " + q(commitOid));
        checkoutTree(commitOid, force);
        GitOid id = new GitOid();
        check(git.git_oid_fromstr(id, revparse(commitOid)), "oid");
        check(git.git_repository_set_head_detached(handle(), id), "detach HEAD");
    }

    private void checkoutTree(String spec, boolean force) {
        PointerByReference op = new PointerByReference();
        check(git.git_revparse_single(op, handle(), spec), spec);
        try {
            check(git.git_checkout_tree(handle(), op.getValue(), force ? LibGit2.forceCheckoutOptions() : LibGit2.safeCheckoutOptions()), "checkout");
        } finally {
            git.git_object_free(op.getValue());
        }
    }

    /** @return local branch names pointing at the commit */
    public List<String> branchesAt(String commitOid) {
        return refs().stream().filter(r -> r.kind() == Ref.Kind.LOCAL && commitOid.equals(r.target())).map(Ref::shorthand).toList();
    }

    // merge / cherry-pick

    public enum MergeResult { UP_TO_DATE, FAST_FORWARD, MERGED, NOT_COMMITTED, CONFLICTS }

    /**
     * merges a commit into the current branch (SourceTree's "Merge…").
     *
     * @param noFastForward create a merge commit even when a fast-forward is possible
     * @param commit        commit the merge immediately (otherwise it is left merging, like --no-commit)
     */
    public MergeResult merge(String commitOid, String message, boolean noFastForward, boolean commit) {
        cmd("git merge" + (noFastForward ? " --no-ff" : "") + (commit ? "" : " --no-commit") + " -m " + CommandLog.message(message) + " " + q(commitOid));
        String branch = headBranch();
        if (branch == null || "HEAD".equals(branch)) throw new GitException("not on a branch");
        if (state() != State.NONE) throw new GitException("finish or abort the merge in progress first");
        String target = revparse(commitOid);
        GitOid t = new GitOid();
        git.git_oid_fromstr(t, target);
        PointerByReference ap = new PointerByReference();
        check(git.git_annotated_commit_lookup(ap, handle(), t), "commit");
        Pointer[] heads = {ap.getValue()};
        try {
            IntByReference analysis = new IntByReference(), preference = new IntByReference();
            check(git.git_merge_analysis(analysis, preference, handle(), heads, new NativeLong(1)), "merge analysis");
            int a = analysis.getValue();
            if ((a & GIT_MERGE_ANALYSIS_UP_TO_DATE) != 0) return MergeResult.UP_TO_DATE;
            if ((a & GIT_MERGE_ANALYSIS_FASTFORWARD) != 0 && !noFastForward) {
                fastForward(branch, target, t);
                return MergeResult.FAST_FORWARD;
            }
            Pointer opts = LibGit2.safeCheckoutOptions();
            opts.setInt(4, GIT_CHECKOUT_SAFE | GIT_CHECKOUT_ALLOW_CONFLICTS);
            check(git.git_merge(handle(), heads, new NativeLong(1), null, opts), "merge");
        } finally {
            git.git_annotated_commit_free(ap.getValue());
        }
        if (!conflictedPaths().isEmpty()) return MergeResult.CONFLICTS;
        if (!commit) return MergeResult.NOT_COMMITTED;
        commit0(message);
        return MergeResult.MERGED;
    }

    public enum CherryPickResult { COMMITTED, NOT_COMMITTED, CONFLICTS }

    /**
     * applies the changes of a commit on HEAD (not a merge commit).
     *
     * @param commit commit immediately with the original message and author,
     *               otherwise the changes are left staged (commit them to finish)
     */
    public CherryPickResult cherryPick(String commitOid, boolean commit) {
        return cherryPick(commitOid, commit, 0);
    }

    /**
     * @param mainline for a merge commit, the parent (1-based) whose side is the base:
     *                 the changes the merge brought against that parent are applied (git cherry-pick -m)
     */
    public CherryPickResult cherryPick(String commitOid, boolean commit, int mainline) {
        cmd("git cherry-pick" + (mainline > 0 ? " -m " + mainline : "") + (commit ? "" : " --no-commit") + " " + q(commitOid));
        if (state() != State.NONE) throw new GitException("finish or abort the merge / cherry-pick in progress first");
        Pointer c = lookupCommit(revparse(commitOid));
        try {
            int parents = git.git_commit_parentcount(c);
            if (parents > 1 && (mainline < 1 || mainline > parents)) {
                throw new GitException("choose the parent (1.." + parents + ") to cherry-pick a merge commit against");
            }
            check(git.git_cherrypick(handle(), c, parents > 1 ? LibGit2.cherrypickOptions(mainline) : null), "cherry-pick");
            if (!conflictedPaths().isEmpty()) return CherryPickResult.CONFLICTS;
            if (!commit) return CherryPickResult.NOT_COMMITTED;
            // keep the original author, like git cherry-pick
            Pointer tree = writeIndexTree();
            Pointer sig = null;
            Pointer head = lookupCommit(revparse("HEAD"));
            try {
                sig = signature();
                GitOid id = new GitOid();
                check(git.git_commit_create(id, handle(), "HEAD", git.git_commit_author(c), sig, null, git.git_commit_message(c), tree,
                        new NativeLong(1), new Pointer[] {head}), "commit");
                git.git_repository_state_cleanup(handle());
                return CherryPickResult.COMMITTED;
            } finally {
                git.git_commit_free(head);
                if (sig != null) git.git_signature_free(sig);
                git.git_tree_free(tree);
            }
        } finally {
            git.git_commit_free(c);
        }
    }

    /** a remote */
    public record Remote(String name, String url, String pushUrl) {

        /** @return the web page of this remote, null when the url has no host (e.g. a local path) */
        public String webUrl() {
            return webUrl(url);
        }

        /**
         * converts a clone url into a browsable https url.
         * <ul>
         * <li>https://user@host/a/b.git → https://host/a/b</li>
         * <li>git@host:a/b.git → https://host/a/b</li>
         * <li>ssh://git@host:22/a/b.git, git://host/a/b → https://host/a/b</li>
         * </ul>
         * @return null when the url has no host (e.g. a local path)
         */
        public static String webUrl(String url) {
            if (url == null) return null;
            String u = url.strip();
            String scheme = "https";
            String rest;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.-]*)://(.*)$").matcher(u);
            if (m.matches()) {
                String s = m.group(1).toLowerCase();
                if (s.equals("file")) return null;
                if (s.equals("http")) scheme = "http";
                rest = m.group(2);
                int slash = rest.indexOf('/');
                String authority = slash < 0 ? rest : rest.substring(0, slash);
                String path = slash < 0 ? "" : rest.substring(slash);
                int at = authority.lastIndexOf('@');
                if (at >= 0) authority = authority.substring(at + 1);
                // ssh/git ports are not the web port
                if (!s.startsWith("http")) authority = authority.replaceFirst(":\\d*$", "");
                rest = authority + path;
            } else {
                // scp-like syntax: [user@]host:path, a colon before any slash
                int colon = u.indexOf(':');
                int slash = u.indexOf('/');
                if (colon <= 0 || (slash >= 0 && slash < colon)) return null;
                String host = u.substring(0, colon);
                int at = host.lastIndexOf('@');
                if (at >= 0) host = host.substring(at + 1);
                if (host.isEmpty() || (host.length() == 1 && Character.isLetter(host.charAt(0)))) return null; // C:\...
                String path = u.substring(colon + 1);
                rest = host + (path.startsWith("/") ? "" : "/") + path;
            }
            rest = rest.replaceFirst("/+$", "").replaceFirst("\\.git$", "");
            if (rest.isEmpty() || rest.startsWith("/")) return null;
            return scheme + "://" + rest;
        }
    }

    public List<Remote> remotes() {
        GitStrarray names = new GitStrarray();
        check(git.git_remote_list(names, handle()), "remotes");
        names.read();
        List<Remote> list = new ArrayList<>();
        try {
            int n = names.count.intValue();
            String[] a = n == 0 ? new String[0] : names.strings.getStringArray(0, n, "UTF-8");
            for (String name : a) {
                PointerByReference rp = new PointerByReference();
                if (git.git_remote_lookup(rp, handle(), name) != 0) continue;
                try {
                    list.add(new Remote(name, git.git_remote_url(rp.getValue()), git.git_remote_pushurl(rp.getValue())));
                } finally {
                    git.git_remote_free(rp.getValue());
                }
            }
        } finally {
            git.git_strarray_dispose(names);
        }
        return list;
    }

    public void createRemote(String name, String url) {
        cmd("git remote add " + q(name) + " " + q(url));
        IntByReference valid = new IntByReference();
        check(git.git_remote_name_is_valid(valid, name), "remote name");
        if (valid.getValue() == 0) throw new GitException("invalid remote name: " + name);
        PointerByReference rp = new PointerByReference();
        check(git.git_remote_create(rp, handle(), name, url), "create remote " + name);
        git.git_remote_free(rp.getValue());
    }

    /**
     * renames and / or changes the URLs of a remote. renaming moves its remote branches and
     * the upstream settings of local branches.
     *
     * @param pushUrl empty or null for none (the fetch URL is used)
     */
    public void editRemote(String name, String newName, String url, String pushUrl) {
        String current = name;
        if (!name.equals(newName)) cmd("git remote rename " + q(name) + " " + q(newName));
        cmd("git remote set-url " + q(newName) + " " + q(url));
        if (pushUrl != null && !pushUrl.isBlank()) cmd("git remote set-url --push " + q(newName) + " " + q(pushUrl));
        if (!name.equals(newName)) {
            IntByReference valid = new IntByReference();
            check(git.git_remote_name_is_valid(valid, newName), "remote name");
            if (valid.getValue() == 0) throw new GitException("invalid remote name: " + newName);
            GitStrarray problems = new GitStrarray();
            check(git.git_remote_rename(problems, handle(), name, newName), "rename remote " + name);
            git.git_strarray_dispose(problems);
            current = newName;
        }
        check(git.git_remote_set_url(handle(), current, url), "set url");
        boolean clear = pushUrl == null || pushUrl.isBlank();
        String now = current;
        boolean hasPushUrl = remotes().stream().anyMatch(r -> r.name().equals(now) && r.pushUrl() != null);
        if (!clear || hasPushUrl) { // clearing an unset push url is an error in libgit2
            check(git.git_remote_set_pushurl(handle(), current, clear ? null : pushUrl), "set push url");
        }
    }

    /** removes a remote with its remote branches (the repository on the server is not touched) */
    public void removeRemote(String name) {
        cmd("git remote remove " + q(name));
        check(git.git_remote_delete(handle(), name), "remove remote " + name);
    }

    /** renames a local branch, its upstream setting follows */
    public void renameBranch(String name, String newName) {
        cmd("git branch -m " + q(name) + " " + q(newName));
        IntByReference valid = new IntByReference();
        check(git.git_branch_name_is_valid(valid, newName), "branch name");
        if (valid.getValue() == 0) throw new GitException("invalid branch name: " + newName);
        PointerByReference bp = new PointerByReference();
        check(git.git_branch_lookup(bp, handle(), name, GIT_BRANCH_LOCAL), "branch " + name);
        try {
            PointerByReference np = new PointerByReference();
            check(git.git_branch_move(np, bp.getValue(), newName, 0), "rename " + name);
            git.git_reference_free(np.getValue());
        } finally {
            git.git_reference_free(bp.getValue());
        }
    }

    /** @return true when HEAD contains the tip of the local branch */
    public boolean isMergedIntoHead(String branch) {
        if (isHeadUnborn()) return false;
        String tip = revparse("refs/heads/" + branch);
        String head = headOid();
        if (tip.equals(head)) return true;
        GitOid h = new GitOid(), t = new GitOid();
        git.git_oid_fromstr(h, head);
        git.git_oid_fromstr(t, tip);
        return git.git_graph_descendant_of(handle(), h, t) == 1;
    }

    /**
     * deletes a local branch.
     *
     * @param force delete even when HEAD does not contain it (its commits may be lost)
     */
    public void deleteBranch(String name, boolean force) {
        cmd("git branch " + (force ? "-D " : "-d ") + q(name));
        PointerByReference bp = new PointerByReference();
        check(git.git_branch_lookup(bp, handle(), name, GIT_BRANCH_LOCAL), "branch " + name);
        try {
            if (git.git_branch_is_head(bp.getValue()) == 1) throw new GitException("cannot delete the checked out branch " + name);
            if (!force && !isMergedIntoHead(name)) {
                throw new GitException(name + " is not merged into HEAD, use force to delete it anyway");
            }
            check(git.git_branch_delete(bp.getValue()), "delete " + name);
        } finally {
            git.git_reference_free(bp.getValue());
        }
    }

    /**
     * moves the current branch (or detached HEAD) to the commit.
     *
     * @param type {@link LibGit2#GIT_RESET_SOFT} keeps index and working copy,
     *             {@link LibGit2#GIT_RESET_MIXED} resets the index, keeps the working copy,
     *             {@link LibGit2#GIT_RESET_HARD} resets both (local changes are lost)
     */
    public void reset(String commitOid, int type) {
        cmd("git reset " + (type == GIT_RESET_SOFT ? "--soft" : type == GIT_RESET_HARD ? "--hard" : "--mixed") + " " + q(commitOid));
        reset0(commitOid, type);
    }

    private void reset0(String commitOid, int type) {
        PointerByReference op = new PointerByReference();
        check(git.git_revparse_single(op, handle(), commitOid), "commit " + commitOid);
        try {
            check(git.git_reset(handle(), op.getValue(), type, null), "reset");
        } finally {
            git.git_object_free(op.getValue());
        }
    }

    /** creates a local branch at the commit, optionally checks it out */
    public void createBranch(String name, String commitOid, boolean checkout) {
        cmd("git branch " + q(name) + " " + q(commitOid));
        Pointer commit = lookupCommit(commitOid);
        try {
            PointerByReference rp = new PointerByReference();
            check(git.git_branch_create(rp, handle(), name, commit, 0), "create branch " + name);
            git.git_reference_free(rp.getValue());
        } finally {
            git.git_commit_free(commit);
        }
        if (checkout) checkout(name);
    }

    /** creates a local branch tracking the remote branch (e.g. "origin/foo") and checks it out */
    public String checkoutRemote(String remoteBranch) {
        String local = remoteBranch.substring(remoteBranch.indexOf('/') + 1);
        cmd("git checkout --track -b " + q(local) + " " + q(remoteBranch));
        PointerByReference rp = new PointerByReference();
        if (git.git_branch_lookup(rp, handle(), local, GIT_BRANCH_LOCAL) == 0) {
            git.git_reference_free(rp.getValue());
        } else {
            Pointer commit = lookupCommit(revparse("refs/remotes/" + remoteBranch));
            try {
                check(git.git_branch_create(rp, handle(), local, commit, 0), "create branch " + local);
                try {
                    check(git.git_branch_set_upstream(rp.getValue(), remoteBranch), "set upstream");
                } finally {
                    git.git_reference_free(rp.getValue());
                }
            } finally {
                git.git_commit_free(commit);
            }
        }
        checkout0(local, false);
        return local;
    }

    /** @param upstream "remote/branch", the remote branch reference must exist (e.g. after a push) */
    public void setUpstream(String localBranch, String upstream) {
        cmd("git branch --set-upstream-to=" + q(upstream) + " " + q(localBranch));
        PointerByReference bp = new PointerByReference();
        check(git.git_branch_lookup(bp, handle(), localBranch, GIT_BRANCH_LOCAL), "branch " + localBranch);
        try {
            check(git.git_branch_set_upstream(bp.getValue(), upstream), "set upstream " + upstream);
        } finally {
            git.git_reference_free(bp.getValue());
        }
    }

    /** @return "remote/branch" of the upstream, null when not set */
    public String upstream(String localBranch) {
        PointerByReference bp = new PointerByReference();
        if (git.git_branch_lookup(bp, handle(), localBranch, GIT_BRANCH_LOCAL) != 0) return null;
        try {
            PointerByReference up = new PointerByReference();
            if (git.git_branch_upstream(up, bp.getValue()) != 0) return null;
            try {
                return git.git_reference_shorthand(up.getValue());
            } finally {
                git.git_reference_free(up.getValue());
            }
        } finally {
            git.git_reference_free(bp.getValue());
        }
    }

    /** result of {@link #pullFromUpstream()} */
    public enum PullResult { UP_TO_DATE, FAST_FORWARD, MERGED, NOT_COMMITTED, CONFLICTS, REBASED, REBASE_CONFLICTS }

    /** @return true when branch.&lt;name&gt;.rebase or pull.rebase is set */
    public boolean isPullRebaseConfigured() {
        String branch = headBranch();
        PointerByReference cp = new PointerByReference();
        check(git.git_repository_config_snapshot(cp, handle()), "config");
        try {
            IntByReference v = new IntByReference();
            if (branch != null && git.git_config_get_bool(v, cp.getValue(), "branch." + branch + ".rebase") == 0) return v.getValue() != 0;
            return git.git_config_get_bool(v, cp.getValue(), "pull.rebase") == 0 && v.getValue() != 0;
        } finally {
            git.git_config_free(cp.getValue());
        }
    }

    /** {@link #pullFromUpstream(boolean)} with a merge */
    public PullResult pullFromUpstream() {
        return pullFromUpstream(false);
    }

    /**
     * integrates the fetched upstream into the current branch: fast-forward when possible,
     * otherwise a merge commit or a rebase. on conflicts the repository is left merging
     * ({@link #commit}, {@link #abortMerge}) or rebasing ({@link #continueRebase}, {@link #abortRebase}).
     */
    public PullResult pullFromUpstream(boolean rebase) {
        String branch = headBranch();
        if (branch == null || "HEAD".equals(branch)) throw new GitException("not on a branch");
        String upstream = upstream(branch);
        if (upstream == null) throw new GitException("no upstream for " + branch);
        return pull(upstream, rebase, false, true, null);
    }

    /** @return the default message of a merge of the remote branch into the current branch */
    public String pullMessage(String remoteBranch) {
        return "Merge remote-tracking branch '" + remoteBranch + "' into " + headBranch() + "\n";
    }

    /**
     * the summaries of the commits of the remote branch that the current branch does not have yet
     * (git merge --log), newest first.
     *
     * @param max at most this many
     */
    public List<String> incomingSummaries(String remoteBranch, int max) {
        List<String> list = new ArrayList<>();
        if (isHeadUnborn()) return list;
        GitOid theirs = new GitOid(), ours = new GitOid();
        git.git_oid_fromstr(theirs, revparse("refs/remotes/" + remoteBranch));
        git.git_oid_fromstr(ours, revparse("HEAD"));
        PointerByReference wp = new PointerByReference();
        check(git.git_revwalk_new(wp, handle()), "revwalk");
        Pointer walk = wp.getValue();
        try {
            git.git_revwalk_sorting(walk, GIT_SORT_TOPOLOGICAL | GIT_SORT_TIME);
            check(git.git_revwalk_push(walk, theirs), "revwalk push");
            check(git.git_revwalk_hide(walk, ours), "revwalk hide");
            GitOid id = new GitOid();
            while (list.size() < max && git.git_revwalk_next(id, walk) == 0) {
                Pointer c = lookupCommit(id.hex());
                try {
                    list.add(git.git_commit_summary(c));
                } finally {
                    git.git_commit_free(c);
                }
            }
        } finally {
            git.git_revwalk_free(walk);
        }
        return list;
    }

    /**
     * integrates a fetched remote branch into the current branch (SourceTree's "Pull" dialog).
     *
     * @param remoteBranch  "remote/branch"
     * @param rebase        rebase the current branch onto it instead of merging
     * @param noFastForward merge: create a merge commit even when a fast-forward is possible
     * @param commit        merge: commit immediately (otherwise it is left merging, like --no-commit)
     * @param message       merge: the commit message, null for the default
     */
    public PullResult pull(String remoteBranch, boolean rebase, boolean noFastForward, boolean commit, String message) {
        String branch = headBranch();
        if (branch == null || "HEAD".equals(branch)) throw new GitException("not on a branch");
        if (message == null) message = pullMessage(remoteBranch);
        cmd(rebase ? "git rebase " + q(remoteBranch)
                : "git merge" + (noFastForward ? " --no-ff" : "") + (commit ? "" : " --no-commit") + " -m " + CommandLog.message(message) + " " + q(remoteBranch),
                "pull after the fetch");
        if (state() != State.NONE) throw new GitException("finish or abort the merge in progress first");
        String target = revparse("refs/remotes/" + remoteBranch);
        GitOid t = new GitOid();
        git.git_oid_fromstr(t, target);
        PointerByReference ap = new PointerByReference();
        check(git.git_annotated_commit_lookup(ap, handle(), t), "upstream");
        Pointer[] heads = {ap.getValue()};
        try {
            IntByReference analysis = new IntByReference(), preference = new IntByReference();
            check(git.git_merge_analysis(analysis, preference, handle(), heads, new NativeLong(1)), "merge analysis");
            int a = analysis.getValue();
            if ((a & GIT_MERGE_ANALYSIS_UP_TO_DATE) != 0) return PullResult.UP_TO_DATE;
            if ((a & GIT_MERGE_ANALYSIS_FASTFORWARD) != 0 && (rebase || !noFastForward)) {
                fastForward(branch, target, t);
                return PullResult.FAST_FORWARD;
            }
            if (rebase) {
                return rebase(heads[0]) ? PullResult.REBASED : PullResult.REBASE_CONFLICTS;
            }
            Pointer opts = LibGit2.safeCheckoutOptions();
            opts.setInt(4, GIT_CHECKOUT_SAFE | GIT_CHECKOUT_ALLOW_CONFLICTS);
            check(git.git_merge(handle(), heads, new NativeLong(1), null, opts), "merge");
        } finally {
            git.git_annotated_commit_free(ap.getValue());
        }
        if (!conflictedPaths().isEmpty()) return PullResult.CONFLICTS;
        if (!commit) return PullResult.NOT_COMMITTED;
        commit0(message);
        return PullResult.MERGED;
    }

    /**
     * rebases HEAD onto the annotated upstream.
     *
     * @return false when stopped by conflicts (the repository is left rebasing, see {@link #continueRebase()})
     */
    private boolean rebase(Pointer upstream) {
        Status st = status();
        if (!st.staged().isEmpty() || st.unstaged().stream().anyMatch(f -> f.kind() != FileChange.Kind.UNTRACKED)) {
            throw new GitException("commit or stash the local changes before rebasing");
        }
        PointerByReference rp = new PointerByReference();
        check(git.git_rebase_init(rp, handle(), null, upstream, null, null), "rebase");
        return runRebase(rp.getValue(), false);
    }

    /**
     * applies the remaining operations of the rebase, frees it.
     *
     * @param commitCurrent true to commit the current (resolved) operation first
     * @return true when finished, false when stopped by conflicts
     */
    private boolean runRebase(Pointer rebase, boolean commitCurrent) {
        Pointer sig = null;
        try {
            sig = signature();
            if (commitCurrent) commitRebaseOperation(rebase, sig);
            PointerByReference op = new PointerByReference();
            int rc;
            while ((rc = git.git_rebase_next(op, rebase)) == 0) {
                if (!conflictedPaths().isEmpty()) return false; // left for the user
                commitRebaseOperation(rebase, sig);
            }
            if (rc != GIT_ITEROVER) check(rc, "rebase");
            check(git.git_rebase_finish(rebase, sig), "finish rebase");
            return true;
        } finally {
            if (sig != null) git.git_signature_free(sig);
            git.git_rebase_free(rebase);
        }
    }

    private void commitRebaseOperation(Pointer rebase, Pointer sig) {
        int c = git.git_rebase_commit(new GitOid(), rebase, null, sig, null, null);
        if (c != GIT_EAPPLIED) check(c, "rebase commit"); // EAPPLIED: already upstream, skipped
    }

    /** @return paths with unresolved conflicts */
    public List<String> conflictedPaths() {
        return status().unstaged().stream().filter(f -> f.kind() == FileChange.Kind.CONFLICTED).map(FileChange::path).toList();
    }

    /**
     * commits the resolved operation of a stopped rebase and goes on.
     *
     * @return true when the rebase finished, false when stopped by conflicts again
     */
    public boolean continueRebase() {
        cmd("git rebase --continue");
        if (state() != State.REBASE) throw new GitException("no rebase in progress");
        List<String> conflicts = conflictedPaths();
        if (!conflicts.isEmpty()) throw new GitException("resolve and stage first: " + String.join(", ", conflicts));
        PointerByReference rp = new PointerByReference();
        check(git.git_rebase_open(rp, handle(), null), "open rebase");
        return runRebase(rp.getValue(), true);
    }

    /** throws the rebase in progress away, the branch is back where it was */
    public void abortRebase() {
        cmd("git rebase --abort");
        PointerByReference rp = new PointerByReference();
        check(git.git_rebase_open(rp, handle(), null), "open rebase");
        try {
            check(git.git_rebase_abort(rp.getValue()), "abort rebase");
        } finally {
            git.git_rebase_free(rp.getValue());
        }
    }

    private void fastForward(String branch, String target, GitOid t) {
        PointerByReference op = new PointerByReference();
        check(git.git_revparse_single(op, handle(), target), "target");
        try {
            check(git.git_checkout_tree(handle(), op.getValue(), LibGit2.safeCheckoutOptions()), "checkout");
        } finally {
            git.git_object_free(op.getValue());
        }
        PointerByReference rp = new PointerByReference();
        check(git.git_reference_lookup(rp, handle(), "refs/heads/" + branch), "branch");
        try {
            PointerByReference np = new PointerByReference();
            check(git.git_reference_set_target(np, rp.getValue(), t, "pull: fast-forward"), "fast-forward");
            git.git_reference_free(np.getValue());
        } finally {
            git.git_reference_free(rp.getValue());
        }
    }

    // undo

    /** what a restore resets besides the references */
    public enum Restore {
        /** references only (undo commit: the changes come back staged) */
        REFS,
        /** references and the index (the changes come back unstaged) */
        INDEX,
        /** references, index and working directory (needs a clean working copy) */
        ALL
    }

    /**
     * where HEAD and the local branches pointed before an operation.
     *
     * @param head "refs/heads/..." or a commit id when detached, null when unborn
     */
    public record RefSnapshot(String label, String head, Map<String, String> branches, Restore restore) {
        public boolean soft() { return restore != Restore.ALL; }
    }

    /** @param soft true for {@link Restore#REFS}, false for {@link Restore#ALL} */
    public RefSnapshot snapshotRefs(String label, boolean soft) {
        return snapshotRefs(label, soft ? Restore.REFS : Restore.ALL);
    }

    public RefSnapshot snapshotRefs(String label, Restore restore) {
        Map<String, String> branches = new java.util.LinkedHashMap<>();
        for (Ref r : refs()) {
            if (r.kind() == Ref.Kind.LOCAL && r.target() != null) branches.put(r.name(), r.target());
        }
        String head = null;
        if (!isHeadUnborn()) {
            String b = headBranch();
            head = b != null && !"HEAD".equals(b) ? "refs/heads/" + b : revparse("HEAD");
        }
        return new RefSnapshot(label, head, branches, restore);
    }

    /**
     * puts HEAD and the local branches back (branches created later are kept).
     * a hard restore needs a clean working copy.
     */
    public void restore(RefSnapshot s) {
        StringBuilder sb = new StringBuilder();
        s.branches().forEach((k, v) -> sb.append(sb.isEmpty() ? "" : "\n").append("git update-ref ").append(q(k)).append(' ').append(v));
        if (s.head() != null) sb.append("\n").append(s.head().startsWith("refs/") ? "git symbolic-ref HEAD " + q(s.head()) : "git checkout --detach " + s.head());
        if (s.restore() != Restore.REFS) sb.append("\ngit reset ").append(s.restore() == Restore.ALL ? "--hard" : "--mixed").append(" HEAD");
        cmd(sb.toString(), "undo / redo of " + s.label());
        if (state() != State.NONE) throw new GitException("finish or abort the merge / rebase in progress first");
        if (!s.soft()) {
            Status st = status();
            if (!st.staged().isEmpty() || st.unstaged().stream().anyMatch(f -> f.kind() != FileChange.Kind.UNTRACKED)) {
                throw new GitException("commit or stash the local changes before undoing");
            }
        }
        for (Map.Entry<String, String> e : s.branches().entrySet()) {
            GitOid id = new GitOid();
            git.git_oid_fromstr(id, e.getValue());
            PointerByReference rp = new PointerByReference();
            check(git.git_reference_create(rp, handle(), e.getKey(), id, 1, "undo: " + s.label()), "restore " + e.getKey());
            git.git_reference_free(rp.getValue());
        }
        if (s.head() != null) {
            if (s.head().startsWith("refs/")) {
                check(git.git_repository_set_head(handle(), s.head()), "set HEAD");
            } else {
                GitOid id = new GitOid();
                git.git_oid_fromstr(id, s.head());
                check(git.git_repository_set_head_detached(handle(), id), "set HEAD");
            }
        }
        switch (s.restore()) {
            case ALL -> resetHardToHead0();
            case INDEX -> {
                if (!isHeadUnborn()) reset0(revparse("HEAD"), GIT_RESET_MIXED);
            }
            case REFS -> {}
        }
    }

    // file contents (for external tools)

    /** @return the content of "rev:path" (e.g. "HEAD:a.txt"), null when it does not exist there */
    public byte[] contentAt(String rev, String path) {
        PointerByReference op = new PointerByReference();
        if (git.git_revparse_single(op, handle(), rev + ":" + path) != 0) return null;
        try {
            return blobContent(new GitOid(git.git_object_id(op.getValue())));
        } finally {
            git.git_object_free(op.getValue());
        }
    }

    /**
     * @param stage 0: the staged content, 1: base, 2: ours, 3: theirs of a conflict
     * @return null when the index has no such entry
     */
    public byte[] indexContent(String path, int stage) {
        Pointer index = index();
        try {
            Pointer entry;
            if (stage == 0) {
                entry = git.git_index_get_bypath(index, path, 0);
            } else {
                PointerByReference a = new PointerByReference(), o = new PointerByReference(), t = new PointerByReference();
                if (git.git_index_conflict_get(a, o, t, index, path) != 0) return null;
                entry = (stage == 1 ? a : stage == 2 ? o : t).getValue();
            }
            return entry == null ? null : blobContent(new GitOid(entry.share(INDEX_ENTRY_ID)));
        } finally {
            git.git_index_free(index);
        }
    }

    private byte[] blobContent(GitOid id) {
        PointerByReference bp = new PointerByReference();
        check(git.git_blob_lookup(bp, handle(), id), "blob");
        try {
            long size = git.git_blob_rawsize(bp.getValue());
            return size == 0 ? new byte[0] : git.git_blob_rawcontent(bp.getValue()).getByteArray(0, (int) size);
        } finally {
            git.git_blob_free(bp.getValue());
        }
    }

    // conflicts

    /** offset of the git_oid in git_index_entry (ctime 8, mtime 8, dev ino mode uid gid file_size 24) */
    private static final int INDEX_ENTRY_ID = 40;

    /** resolves a conflicted file with our (HEAD) or their version, a missing side deletes the file */
    public void resolveConflict(String path, boolean ours) {
        cmd("git checkout " + (ours ? "--ours" : "--theirs") + " -- " + q(path) + " && git add -- " + q(path));
        Pointer index = index();
        try {
            PointerByReference a = new PointerByReference(), o = new PointerByReference(), t = new PointerByReference();
            check(git.git_index_conflict_get(a, o, t, index, path), "conflict " + path);
            Pointer entry = ours ? o.getValue() : t.getValue();
            Path file = workdir.resolve(path);
            if (entry == null) {
                Files.deleteIfExists(file);
                check(git.git_index_remove_bypath(index, path), "remove " + path);
            } else {
                GitOid id = new GitOid(entry.share(INDEX_ENTRY_ID));
                PointerByReference bp = new PointerByReference();
                check(git.git_blob_lookup(bp, handle(), id), "blob");
                try {
                    long size = git.git_blob_rawsize(bp.getValue());
                    byte[] content = size == 0 ? new byte[0] : git.git_blob_rawcontent(bp.getValue()).getByteArray(0, (int) size);
                    Files.createDirectories(file.getParent());
                    Files.write(file, content);
                } finally {
                    git.git_blob_free(bp.getValue());
                }
                check(git.git_index_add_bypath(index, path), "add " + path);
            }
            check(git.git_index_write(index), "write index");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            git.git_index_free(index);
        }
    }

    // commits

    /** @return true when a remote branch contains the commit (rewriting it rewrites published history) */
    public boolean isPublished(String oid) {
        return !publishedIn(oid).isEmpty();
    }

    /** @return the remote branches (e.g. "origin/main") containing the commit, empty when it is not pushed */
    public List<String> publishedIn(String oid) {
        List<String> list = new ArrayList<>();
        for (Ref r : refs()) {
            if (r.kind() != Ref.Kind.REMOTE || r.target() == null || r.shorthand().endsWith("/HEAD")) continue;
            if (contains(r.target(), oid)) list.add(r.shorthand());
        }
        return list;
    }

    /** @return true when the commit {@code tip} is {@code oid} or descends from it */
    public boolean contains(String tip, String oid) {
        if (tip.equals(oid)) return true;
        GitOid t = new GitOid(), c = new GitOid();
        git.git_oid_fromstr(t, tip);
        git.git_oid_fromstr(c, oid);
        return git.git_graph_descendant_of(handle(), t, c) == 1;
    }

    /**
     * the pushed commits a move of local branches would drop from them (reset, undo): a branch whose
     * current tip is pushed and whose new tip does not contain it.
     *
     * @param newTips full branch name ("refs/heads/main") → new tip
     * @return branch shorthand → the remote branches containing its current tip, empty when nothing pushed is dropped
     */
    public Map<String, List<String>> droppedPublished(Map<String, String> newTips) {
        Map<String, List<String>> dropped = new java.util.LinkedHashMap<>();
        for (Ref r : refs()) {
            if (r.kind() != Ref.Kind.LOCAL || r.target() == null) continue;
            String tip = newTips.get(r.name());
            if (tip == null || tip.equals(r.target()) || contains(tip, r.target())) continue;
            List<String> remotes = publishedIn(r.target());
            if (!remotes.isEmpty()) dropped.put(r.shorthand(), remotes);
        }
        return dropped;
    }

    /**
     * creates a copy of the commit with another author (the author date is kept), no reference is moved.
     * the copy replaces the commit with {@code HistoryOps.rewriteWith}.
     *
     * @return the id of the copy
     */
    public String copyWithAuthor(String oid, String name, String email) {
        Pointer c = lookupCommit(oid);
        PointerByReference ap = new PointerByReference();
        Pointer committer = null;
        try {
            vavi.apps.gitup.jna.Structs.GitSignature old = new vavi.apps.gitup.jna.Structs.GitSignature(git.git_commit_author(c));
            check(git.git_signature_new(ap, name, email, old.when.time, old.when.offset), "author");
            committer = signature();
            GitOid id = new GitOid();
            check(git.git_commit_amend(id, c, null, ap.getValue(), committer, null, null, null), "copy commit");
            return id.hex();
        } finally {
            if (ap.getValue() != null) git.git_signature_free(ap.getValue());
            if (committer != null) git.git_signature_free(committer);
            git.git_commit_free(c);
        }
    }

    /** reads one commit (without graph lanes) */
    public CommitLog.CommitRow commitRow(String oid) {
        Pointer c = lookupCommit(oid);
        try {
            int pc = git.git_commit_parentcount(c);
            List<String> parents = new ArrayList<>(pc);
            for (int i = 0; i < pc; i++) parents.add(git.git_oid_tostr_s(git.git_commit_parent_id(c, i)));
            vavi.apps.gitup.jna.Structs.GitSignature sig = new vavi.apps.gitup.jna.Structs.GitSignature(git.git_commit_author(c));
            String summary = git.git_commit_summary(c);
            String message = git.git_commit_message(c);
            return new CommitLog.CommitRow(oid, parents, summary != null ? summary : "", message != null ? message : "",
                    sig.name, sig.email, java.time.Instant.ofEpochSecond(sig.when.time), 0, new String[0], new String[0]);
        } finally {
            git.git_commit_free(c);
        }
    }

    /** a name, an email and a time with the time zone of the one who signed */
    public record Signature(String name, String email, java.time.ZonedDateTime time) {}

    /** the author and the committer of a commit */
    public record Signatures(Signature author, Signature committer) {}

    public Signatures signatures(String oid) {
        Pointer c = lookupCommit(oid);
        try {
            return new Signatures(signature(git.git_commit_author(c)), signature(git.git_commit_committer(c)));
        } finally {
            git.git_commit_free(c);
        }
    }

    private static Signature signature(Pointer p) {
        vavi.apps.gitup.jna.Structs.GitSignature sig = new vavi.apps.gitup.jna.Structs.GitSignature(p);
        java.time.ZoneOffset offset;
        try {
            offset = java.time.ZoneOffset.ofTotalSeconds(sig.when.offset * 60);
        } catch (java.time.DateTimeException e) {
            offset = java.time.ZoneOffset.UTC;
        }
        return new Signature(sig.name != null ? sig.name : "", sig.email != null ? sig.email : "",
                java.time.Instant.ofEpochSecond(sig.when.time).atZone(offset));
    }

    // stash

    /** a stash entry, index 0 is the newest */
    public record Stash(int index, String message, String oid) {}

    public List<Stash> stashes() {
        List<Stash> list = new ArrayList<>();
        LibGit2.StashCallback cb = (i, message, id, payload) -> {
            list.add(new Stash(i.intValue(), message, git.git_oid_tostr_s(id)));
            return 0;
        };
        check(git.git_stash_foreach(handle(), cb, null), "stash list");
        return list;
    }

    /** stashes the working copy changes, @return false when there was nothing to stash */
    public boolean stashSave(String message, boolean keepIndex, boolean includeUntracked) {
        cmd("git stash push" + (keepIndex ? " --keep-index" : "") + (includeUntracked ? " --include-untracked" : "")
                + (message == null || message.isBlank() ? "" : " -m " + CommandLog.message(message)));
        Pointer sig = signature();
        try {
            int flags = (keepIndex ? GIT_STASH_KEEP_INDEX : 0) | (includeUntracked ? GIT_STASH_INCLUDE_UNTRACKED : 0);
            int rc = git.git_stash_save(new GitOid(), handle(), sig, message == null || message.isBlank() ? null : message, flags);
            if (rc == GIT_ENOTFOUND) return false;
            check(rc, "stash");
            return true;
        } finally {
            git.git_signature_free(sig);
        }
    }

    public void stashApply(int index) {
        cmd("git stash apply stash@{" + index + "}");
        reloadIndex();
        check(git.git_stash_apply(handle(), new NativeLong(index), null), "stash apply");
    }

    public void stashPop(int index) {
        cmd("git stash pop stash@{" + index + "}");
        reloadIndex();
        check(git.git_stash_pop(handle(), new NativeLong(index), null), "stash pop");
    }

    public void stashDrop(int index) {
        cmd("git stash drop stash@{" + index + "}");
        check(git.git_stash_drop(handle(), new NativeLong(index)), "stash drop");
    }

    /** the message of the stashes made by {@link #autoStash()} */
    public static final String AUTO_STASH_MESSAGE = "gitup-autostash";

    /**
     * stashes the tracked local changes (staged and unstaged, untracked files stay) under {@link #AUTO_STASH_MESSAGE}
     * so that an operation needing a clean working copy can run, give it back with {@link #autoStashPop(String)}.
     *
     * @return the stash commit, null when there was nothing to stash
     */
    public String autoStash() {
        cmd("git stash push -m " + AUTO_STASH_MESSAGE, "auto stash");
        Pointer sig = signature();
        try {
            GitOid id = new GitOid();
            int rc = git.git_stash_save(id, handle(), sig, AUTO_STASH_MESSAGE, 0);
            if (rc == GIT_ENOTFOUND) return null;
            check(rc, "stash");
            id.read();
            return id.hex();
        } finally {
            git.git_signature_free(sig);
        }
    }

    /**
     * applies the stash made by {@link #autoStash()} (with its index when possible) and drops it.
     * when it conflicts with the new HEAD, the conflicts are left in the working copy and the stash is kept.
     *
     * @param oid the stash commit {@link #autoStash()} returned
     * @throws GitException when the stash was not given back (it is kept)
     */
    public void autoStashPop(String oid) {
        int index = stashes().stream().filter(s -> s.oid().equals(oid)).mapToInt(Stash::index).findFirst()
                .orElseThrow(() -> new GitException("the auto stash " + oid.substring(0, 7) + " is gone"));
        cmd("git stash pop --index stash@{" + index + "}", "auto stash");
        reloadIndex();
        int rc = git.git_stash_apply(handle(), new NativeLong(index), stashApplyOptions(GIT_STASH_APPLY_REINSTATE_INDEX));
        if (rc == GIT_ECONFLICT) {
            // the staged changes do not apply to the new index on their own: everything goes back unstaged
            cmd("git stash pop stash@{" + index + "}", "auto stash: the index could not be reinstated");
            rc = git.git_stash_apply(handle(), new NativeLong(index), stashApplyOptions(0));
        }
        String kept = ", they are kept in the stash \"" + AUTO_STASH_MESSAGE + "\" (stash@{" + index + "})";
        try {
            check(rc, "stash apply");
        } catch (GitException e) {
            throw new GitException("the local changes could not be restored (" + e.getMessage() + ")" + kept, e.code());
        }
        if (!conflictedPaths().isEmpty()) {
            throw new GitException("the local changes conflict with the new HEAD, resolve them" + kept);
        }
        check(git.git_stash_drop(handle(), new NativeLong(index)), "stash drop");
    }

    /** drops every stash */
    public void stashClear() {
        cmd("git stash clear");
        // dropping stash@{0} shifts the rest down
        for (int i = stashes().size(); i > 0; i--) {
            check(git.git_stash_drop(handle(), new NativeLong(0)), "stash drop");
        }
    }

    // ignore / tracking

    /** where an ignore pattern is written */
    public enum IgnoreTarget {
        /** .gitignore at the top of the working directory */
        REPOSITORY,
        /** .git/info/exclude, not shared */
        LOCAL,
        /** core.excludesFile (default ~/.config/git/ignore) */
        GLOBAL
    }

    /** removes files from the index but keeps them in the working directory (git rm --cached) */
    public void stopTracking(Collection<FileChange> files) {
        cmd("git rm --cached -q " + CommandLog.paths(pathsOf(files)));
        Pointer index = index();
        try {
            for (FileChange f : files) check(git.git_index_remove_bypath(index, f.path()), "remove " + f.path());
            check(git.git_index_write(index), "write index");
        } finally {
            git.git_index_free(index);
        }
    }

    public boolean isIgnored(String path) {
        IntByReference r = new IntByReference();
        check(git.git_ignore_path_is_ignored(r, handle(), path), "ignored " + path);
        return r.getValue() == 1;
    }

    /**
     * asks the git command which of the paths are ignored. libgit2 stops reading an ignore file at a NUL
     * (e.g. "Icon\0\0" written for "Icon\r\r"), so the rules after it are lost and {@link #isIgnored} misses them.
     *
     * @return the ignored ones of the paths, none when git cannot be run
     */
    public java.util.Set<String> ignoredByGit(Collection<String> paths) {
        if (paths.isEmpty()) return java.util.Set.of();
        try {
            Process p = new ProcessBuilder(SubtreeMove.Git.EXECUTABLE, "check-ignore", "--no-index", "--stdin", "-z")
                    .directory(workdir.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            Thread.ofVirtual().start(() -> { // a full pipe would block the process
                try (var out = p.getOutputStream()) {
                    for (String path : paths) out.write((path + "\0").getBytes(StandardCharsets.UTF_8));
                } catch (IOException e) {
                    // git quit early
                }
            });
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() > 1) return java.util.Set.of(); // 0: some ignored, 1: none
            java.util.Set<String> ignored = new java.util.HashSet<>();
            for (String s : out.split("\0")) if (!s.isEmpty()) ignored.add(s);
            return ignored;
        } catch (IOException e) {
            return java.util.Set.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return java.util.Set.of();
        }
    }

    /** @return the file the target stands for */
    public Path ignoreFile(IgnoreTarget target) {
        return switch (target) {
            case REPOSITORY -> workdir.resolve(".gitignore");
            case LOCAL -> Path.of(git.git_repository_path(handle())).resolve("info/exclude");
            case GLOBAL -> globalExcludesFile();
        };
    }

    private Path globalExcludesFile() {
        PointerByReference cp = new PointerByReference();
        check(git.git_repository_config_snapshot(cp, handle()), "config");
        try {
            PointerByReference vp = new PointerByReference();
            if (git.git_config_get_string(vp, cp.getValue(), "core.excludesfile") == 0) {
                String v = vp.getValue().getString(0, "UTF-8");
                if (v.startsWith("~/")) v = System.getProperty("user.home") + v.substring(1);
                return Path.of(v);
            }
        } finally {
            git.git_config_free(cp.getValue());
        }
        String xdg = System.getenv("XDG_CONFIG_HOME");
        Path base = xdg != null && !xdg.isEmpty() ? Path.of(xdg) : Path.of(System.getProperty("user.home"), ".config");
        return base.resolve("git/ignore");
    }

    /** appends the pattern to the ignore file of the target (creating it), @return the file */
    public Path ignore(String pattern, IgnoreTarget target) {
        Path file = ignoreFile(target);
        cmd("echo " + q(pattern) + " >> " + q(file.toString()));
        try {
            Files.createDirectories(file.getParent());
            String current = Files.exists(file) ? Files.readString(file) : "";
            if (current.lines().anyMatch(pattern::equals)) return file;
            String prefix = current.isEmpty() || current.endsWith("\n") ? "" : "\n";
            Files.writeString(file, current + prefix + pattern + "\n");
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** SourceTree's ways to ignore a file, as patterns */
    public static final class IgnorePatterns {
        private IgnorePatterns() {}

        /** the exact file, anchored at the top */
        public static String exact(String path) {
            return "/" + escape(path);
        }

        /** every file with the same extension, null when the file has none */
        public static String extension(String path) {
            String name = path.substring(path.lastIndexOf('/') + 1);
            int dot = name.lastIndexOf('.');
            return dot <= 0 || dot == name.length() - 1 ? null : "*" + escape(name.substring(dot));
        }

        /** everything beneath the directory ("a/b" -> "/a/b/") */
        public static String beneath(String dir) {
            return "/" + escape(dir) + "/";
        }

        /** parent directories of the path, nearest first ("a/b/c.txt" -> ["a/b", "a"]) */
        public static List<String> parents(String path) {
            List<String> list = new ArrayList<>();
            for (int i = path.lastIndexOf('/'); i > 0; i = path.lastIndexOf('/', i - 1)) list.add(path.substring(0, i));
            return list;
        }

        /** escapes glob characters, a leading '#' or '!' and trailing spaces */
        static String escape(String s) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '*' || c == '?' || c == '[' || c == '\\') sb.append('\\');
                else if (i == 0 && (c == '#' || c == '!')) sb.append('\\');
                sb.append(c);
            }
            int e = sb.length();
            while (e > 0 && sb.charAt(e - 1) == ' ') e--;
            if (e < sb.length()) {
                String tail = sb.substring(e).replace(" ", "\\ ");
                sb.setLength(e);
                sb.append(tail);
            }
            return sb.toString();
        }
    }

    // log

    /** @return a new history walker over all refs */
    public CommitLog log() {
        return new CommitLog(this, false);
    }

    /**
     * @param workingCopy true when an "Uncommitted changes" row is shown above,
     *                    the graph then starts with a lane leading to HEAD
     */
    public CommitLog log(boolean workingCopy) {
        return new CommitLog(this, workingCopy);
    }

    /** @param options SourceTree's branch / remote / order filters */
    public CommitLog log(boolean workingCopy, CommitLog.Options options) {
        return new CommitLog(this, workingCopy, options);
    }
}
