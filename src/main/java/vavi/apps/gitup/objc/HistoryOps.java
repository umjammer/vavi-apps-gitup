/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package vavi.apps.gitup.objc;

import java.lang.System.Logger.Level;
import java.nio.file.Path;

import com.sun.jna.Pointer;
import org.rococoa.Foundation;
import org.rococoa.ID;
import org.rococoa.IDByReference;
import org.rococoa.ObjCBlock;
import org.rococoa.ObjCBlocks;
import org.rococoa.ObjCBlocks.BlockLiteral;

import vavi.apps.gitup.model.GitException;

import static java.lang.System.getLogger;
import static vavi.apps.gitup.objc.Objc.at;
import static vavi.apps.gitup.objc.Objc.count;
import static vavi.apps.gitup.objc.Objc.drain;
import static vavi.apps.gitup.objc.Objc.error;
import static vavi.apps.gitup.objc.Objc.isNil;
import static vavi.apps.gitup.objc.Objc.openRepository;
import static vavi.apps.gitup.objc.Objc.pool;
import static vavi.apps.gitup.objc.Objc.send;
import static vavi.apps.gitup.objc.Objc.sendBool;
import static vavi.apps.gitup.objc.Objc.sendString;


/**
 * GitUp's history rewriting ("Edit Message" of any commit), not an ordinary git operation.
 * <p>
 * same steps as GitUp.app's {@code -[GIMapViewController editCommitMessage:]}:
 * copy the commit with the new message, replay the descendants with their trees copied
 * (so no conflict can happen), then move the references.
 * <p>
 * {@code GCHistory} holds the whole commit graph, it is loaded only for the operation and released after.
 * <p>
 * a replay that conflicts fails (nothing is changed) unless a {@link ConflictResolver} is given: then, like GitUp.app,
 * HEAD is detached at the commit replayed onto, the conflicted index is checked out in the working directory
 * and the resolver lets the user resolve it. the resolved index is committed in place of the replayed commit
 * and HEAD is restored.
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-09-25 nsano initial version <br>
 */
public final class HistoryOps {

    private static final System.Logger logger = getLogger(HistoryOps.class.getName());

    private HistoryOps() {}

    /**
     * lets the user resolve the conflicts of a replayed commit, called on the rewriting thread.
     * the working directory has the conflicted files (HEAD detached at {@code ours}), resolving means
     * staging the resolution, nothing must be committed.
     */
    public interface ConflictResolver {
        /**
         * @param ours the commit replayed onto
         * @param theirs the commit replayed
         * @param message the message of the commit to create
         * @return true when resolved, false aborts the whole rewrite (nothing is changed)
         */
        boolean resolve(String ours, String theirs, String message);
    }

    /** GCConflictHandler: {@code GCCommit* (^)(GCIndex*, GCCommit* ours, GCCommit* theirs, NSArray* parents, NSString* message, NSError**)} */
    public interface ConflictHandler extends ObjCBlock {
        ID apply(BlockLiteral block, ID index, ID ourCommit, ID theirCommit, ID parentCommits, ID message, Pointer outError);
    }

    /** a rewrite on the loaded history, returns a GCReferenceTransform or null (error set) */
    private interface Rewrite {
        /** @param created a rewrite that makes the new commit itself puts its SHA1 at [0] */
        ID apply(ID repo, ID history, ID commit, BlockLiteral handler, IDByReference newCommit, String[] created, IDByReference error);
    }

    /** what the conflict handler did during a rewrite */
    private static final class Resolution {
        /** why the handler returned nil (GitUpKit sets no error then) */
        String failure;
    }

    /**
     * {@code copyCommit:} returns an owned object (a name of the copy family), this one lives until the pool is drained.
     * @param message null: the same
     * @param parents null: the same
     * @param index null: the same tree
     */
    private static ID copyCommit(ID repo, ID commit, String message, ID parents, ID index, IDByReference e) {
        ID copy = send(repo, "copyCommit:withUpdatedMessage:updatedParents:updatedTreeFromIndex:updateCommitter:error:",
                commit, message, parents, index, true, e);
        return isNil(copy) ? copy : send(copy, "autorelease");
    }

    /** GCCheckoutOptions */
    private static final long CHECKOUT_FORCE = 1;
    /** GCResetMode */
    private static final long RESET_HARD = 2;

    /** the conflict handler block given to GitUpKit, null without resolver */
    private static BlockLiteral conflictHandler(ID repo, ConflictResolver resolver, Resolution resolution) {
        if (resolver == null) return null;
        ConflictHandler handler = (block, index, ours, theirs, parents, message, outError) -> {
            IDByReference e = new IDByReference();
            IDByReference head = new IDByReference(), branch = new IDByReference();
            if (!sendBool(repo, "lookupHEADCurrentCommit:branch:error:", head, branch, e)) return failed(resolution, "HEAD", e);
            ID headCommit = head.getValue(), headBranch = branch.getValue();
            try {
                // detach HEAD at "ours", the conflicted index into the repository and the working directory (conflict markers)
                if (!sendBool(repo, "checkoutCommit:options:error:", ours, 0L, e)) return failed(resolution, "checkout", e);
                if (!sendBool(repo, "checkoutIndex:withOptions:error:", index, 0L, e)) return failed(resolution, "checkout index", e);

                String msg = Foundation.toString(message);
                if (!resolver.resolve(sha1(ours), sha1(theirs), msg)) {
                    resolution.failure = "aborted";
                    return null;
                }

                ID resolved = send(repo, "readRepositoryIndex:", e);
                if (isNil(resolved)) return failed(resolution, "read index", e);
                if (sendBool(resolved, "hasConflicts")) {
                    resolution.failure = "conflicts are not resolved";
                    return null;
                }
                // a copy of "theirs" keeps its author
                ID commit = copyCommit(repo, theirs, msg, parents, resolved, e);
                if (isNil(commit)) return failed(resolution, "commit", e);
                return commit;
            } catch (RuntimeException x) {
                logger.log(Level.WARNING, x.getMessage(), x);
                resolution.failure = String.valueOf(x.getMessage());
                return null;
            } finally {
                // back to the branch (references are moved by the transform later), index and working directory too
                IDByReference ignored = new IDByReference();
                if (!isNil(headBranch)) {
                    sendBool(repo, "checkoutLocalBranch:options:error:", headBranch, CHECKOUT_FORCE, ignored);
                } else if (!isNil(headCommit)) {
                    sendBool(repo, "checkoutCommit:options:error:", headCommit, CHECKOUT_FORCE, ignored);
                }
                sendBool(repo, "resetToHEAD:error:", RESET_HARD, ignored);
            }
        };
        return ObjCBlocks.block(handler);
    }

    private static ID failed(Resolution resolution, String what, IDByReference e) {
        resolution.failure = error(what, e).getMessage();
        return null;
    }

    private static String sha1(ID commit) {
        return sendString(commit, "SHA1");
    }

    /**
     * loads the history, runs the rewrite on the commit, applies the reference transform.
     * without a conflict handler GitUpKit fails (nothing is changed) when a replay conflicts.
     *
     * @return the SHA1 of the new commit set by the rewrite, null when it sets none
     */
    private static String rewrite(Path workdir, String sha1, String what, ConflictResolver resolver, Rewrite rewrite) {
        ID pool = pool();
        ID repo = null;
        try {
            repo = openRepository(workdir);
            IDByReference e = new IDByReference();
            ID history = send(repo, "loadHistoryUsingSorting:error:", 0L, e); // kGCHistorySorting_None
            if (isNil(history)) throw error("load history", e);
            ID commit = send(history, "historyCommitWithSHA1:", sha1);
            if (isNil(commit)) throw new GitException("commit not found: " + sha1);

            IDByReference newCommit = new IDByReference();
            String[] created = new String[1];
            Resolution resolution = new Resolution();
            BlockLiteral handler = conflictHandler(repo, resolver, resolution);
            ID transform = rewrite.apply(repo, history, commit, handler, newCommit, created, e);
            java.lang.ref.Reference.reachabilityFence(handler);
            if (isNil(transform)) {
                if (resolution.failure != null) throw new GitException(what + ": " + resolution.failure);
                throw error(what, e);
            }
            if (!sendBool(repo, "applyReferenceTransform:error:", transform, e)) throw error("update references", e);
            if (created[0] != null) return created[0];
            return isNil(newCommit.getValue()) ? null : sha1(newCommit.getValue());
        } finally {
            drain(pool); // the history and the commits, before the repository they belong to
            if (repo != null) Foundation.cfRelease(repo);
        }
    }

    /**
     * replaces the message of a commit, descendants are rewritten and local branches (and HEAD) moved.
     *
     * @return the new commit id
     */
    public static String editMessage(Path workdir, String sha1, String message) {
        return rewrite(workdir, sha1, "rewrite", null, (repo, history, commit, handler, newCommit, created, e) -> {
            ID updated = copyCommit(repo, commit, message, null, null, e);
            if (isNil(updated)) return null;
            created[0] = sha1(updated);
            return send(history, "rewriteCommit:withUpdatedCommit:copyTrees:conflictHandler:error:", commit, updated, true, null, e);
        });
    }

    /**
     * replaces a commit with another one already created (e.g. with another author), descendants are
     * rewritten with their trees copied and local branches (and HEAD) moved.
     *
     * @return the replacement id
     */
    public static String rewriteWith(Path workdir, String sha1, String replacementSha1) {
        return rewrite(workdir, sha1, "rewrite", null, (repo, history, commit, handler, newCommit, created, e) -> {
            ID updated = send(repo, "findCommitWithSHA1:error:", replacementSha1, e);
            if (isNil(updated)) return null;
            created[0] = replacementSha1;
            return send(history, "rewriteCommit:withUpdatedCommit:copyTrees:conflictHandler:error:", commit, updated, true, null, e);
        });
    }

    /** melds the commit into its parent with the message, @return the new commit id */
    public static String squashWithParent(Path workdir, String sha1, String message) {
        return rewrite(workdir, sha1, "squash", null, (repo, history, commit, handler, newCommit, created, e) ->
                send(history, "squashCommit:withMessage:newCommit:error:", commit, message, newCommit, e));
    }

    /** melds the commit into its parent keeping the parent's message, @return the new commit id */
    public static String fixupWithParent(Path workdir, String sha1) {
        return rewrite(workdir, sha1, "fixup", null, (repo, history, commit, handler, newCommit, created, e) ->
                send(history, "fixupCommit:newCommit:error:", commit, newCommit, e));
    }

    /**
     * melds the commit into an ancestor keeping the ancestor's message ({@code git commit --fixup} + autosquash):
     * the commit is moved down (swapped with its parent) {@code between} times, then fixed up into the target.
     * each step is a rewrite of its own, when one fails the previous ones are kept, the caller restores the references.
     *
     * @param between the number of commits between the target and the commit, 0 is {@link #fixupWithParent}
     * @param resolver conflicts of the moves (nullable)
     * @return the new commit id
     */
    public static String fixupInto(Path workdir, String sha1, String targetSha1, int between, ConflictResolver resolver) {
        String moved = sha1;
        for (int i = 0; i < between; i++) moved = swapWithParent(workdir, moved, resolver);
        return rewrite(workdir, moved, "fixup", null, (repo, history, commit, handler, newCommit, created, e) -> {
            ID parents = send(commit, "parents");
            if (isNil(parents) || count(parents) != 1 || !targetSha1.equals(sha1(at(parents, 0))))
                throw new GitException("the commit did not reach " + targetSha1.substring(0, 7));
            return send(history, "fixupCommit:newCommit:error:", commit, newCommit, e);
        });
    }

    /** removes the commit, descendants are replayed on its parent. fails on a conflict */
    public static void delete(Path workdir, String sha1) {
        delete(workdir, sha1, null);
    }

    /** removes the commit, descendants are replayed on its parent, conflicts go to the resolver (nullable) */
    public static void delete(Path workdir, String sha1, ConflictResolver resolver) {
        rewrite(workdir, sha1, "delete (conflicts?)", resolver, (repo, history, commit, handler, newCommit, created, e) ->
                send(history, "deleteCommit:withConflictHandler:error:", commit, handler, e));
    }

    /** swaps the commit with its parent (moves it down), fails on a conflict, @return the new id of the commit */
    public static String swapWithParent(Path workdir, String sha1) {
        return swapWithParent(workdir, sha1, null);
    }

    /** swaps the commit with its parent (moves it down), conflicts go to the resolver (nullable), @return the new id of the commit */
    public static String swapWithParent(Path workdir, String sha1, ConflictResolver resolver) {
        return rewrite(workdir, sha1, "swap (conflicts?)", resolver, (repo, history, commit, handler, newCommit, created, e) ->
                send(history, "swapCommitWithItsParent:conflictHandler:newChildCommit:newParentCommit:error:", commit, handler, null, newCommit, e));
    }

    /** swaps the commit with its (only) child (moves it up), fails on a conflict, @return the new id of the commit */
    public static String swapWithChild(Path workdir, String sha1) {
        return swapWithChild(workdir, sha1, null);
    }

    /** swaps the commit with its (only) child (moves it up), conflicts go to the resolver (nullable), @return the new id of the commit */
    public static String swapWithChild(Path workdir, String sha1, ConflictResolver resolver) {
        return rewrite(workdir, sha1, "swap (conflicts?)", resolver, (repo, history, commit, handler, newCommit, created, e) -> {
            ID children = send(commit, "children");
            if (isNil(children) || count(children) != 1) throw new GitException("the commit needs exactly one child to move up");
            ID child = at(children, 0);
            return send(history, "swapCommitWithItsParent:conflictHandler:newChildCommit:newParentCommit:error:", child, handler, newCommit, null, e);
        });
    }
}
