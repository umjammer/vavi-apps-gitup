/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package vavi.apps.gitup.objc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.function.Consumer;

import com.sun.jna.Pointer;
import org.rococoa.Foundation;
import org.rococoa.ID;
import org.rococoa.IDByReference;
import org.rococoa.Rococoa;
import org.rococoa.cocoa.foundation.NSUInteger;

import vavi.apps.gitup.jna.LibGit2;
import vavi.apps.gitup.model.GitException;


/**
 * fetch / push through GitUpKit's GCRepository, which brings GitUp's
 * transport and ssh handling. credentials are asked through {@link Prompter}.
 * <p>
 * call from the git thread; prompts are expected to block until answered.
 * <p>
 * objects are handled by plain ids, not by rococoa's wrappers: rococoa 0.8.18 releases what it wrapped only when
 * the application exits. a GCRemote keeps its connection until it is deallocated, so the background fetch
 * left an open socket every time (and over 10240 open files no process, e.g. git, can be started on macOS).
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-09-25 nsano initial version <br>
 */
public class RemoteOps implements AutoCloseable {

    /** asks the user for credentials, returns null when cancelled */
    public interface Prompter {
        /** @return {username, password} */
        String[] userPassword(String url, String user);
        String passphrase(String url, String privateKeyPath);
    }

    static {
        // GitUpKit must be loaded (on the main thread) before the class is looked up
        LibGit2.INSTANCE.hashCode();
    }

    /** GCRepository, owned, null when closed */
    private ID repo;
    /** owned, GCRepository.delegate is weak, this also keeps the callbacks */
    private ID delegateProxy;
    private final Delegate delegate;
    private vavi.apps.gitup.model.CommandLog commandLog = new vavi.apps.gitup.model.CommandLog();

    /** where the equivalent git commands go */
    public void setCommandLog(vavi.apps.gitup.model.CommandLog commandLog) {
        this.commandLog = commandLog;
    }

    public RemoteOps(Path workdir, Prompter prompter, Consumer<String> progress) {
        delegate = new Delegate(prompter, progress);
        ID pool = pool();
        try {
            IDByReference e = new IDByReference();
            // init releases the allocated object when it fails
            ID r = Foundation.sendReturnsID(Foundation.sendReturnsID(Foundation.getClass("GCRepository"), "alloc"),
                    "initWithExistingLocalRepository:error:", workdir.toString(), e);
            if (isNil(r)) throw error("open", e);
            repo = r;
            delegateProxy = Rococoa.wrap(delegate);
            Foundation.sendReturnsVoid(repo, "setDelegate:", delegateProxy);
        } finally {
            drain(pool);
        }
    }

    /** an NSAutoreleasePool, what the messages return lives until {@link #drain} */
    private static ID pool() {
        return Foundation.sendReturnsID(Foundation.getClass("NSAutoreleasePool"), "new");
    }

    private static void drain(ID pool) {
        Foundation.sendReturnsVoid(pool, "drain");
    }

    private static boolean isNil(ID id) {
        return id == null || id.isNull();
    }

    /** sends a message returning BOOL to the repository */
    private boolean send(String selector, Object... args) {
        return Foundation.send(repo, selector, Boolean.class, args);
    }

    private static String name(ID remote) {
        return Foundation.send(remote, "name", String.class);
    }

    /** NSError's message */
    private static String description(ID error) {
        return isNil(error) ? "unknown error" : Foundation.send(error, "localizedDescription", String.class);
    }

    private static GitException error(String what, IDByReference e) {
        return new GitException(what + ": " + description(e.getValue()));
    }

    /** @return GCRemote */
    private ID remote(String remoteName, IDByReference e) {
        ID remote = Foundation.sendReturnsID(repo, "lookupRemoteWithName:error:", remoteName, e);
        if (isNil(remote)) throw error("remote " + remoteName, e);
        return remote;
    }

    /** fetches the default branches (with prune) */
    private void fetch(ID remote, IDByReference e) {
        String remoteName = name(remote);
        commandLog.add("git fetch --prune " + vavi.apps.gitup.model.CommandLog.quote(remoteName), "GitUpKit transport");
        if (!send("fetchDefaultRemoteBranchesFromRemote:tagMode:prune:updatedTips:error:", remote, 0L, true, null, e)) {
            throw transferError("fetch " + remoteName, e.getValue());
        }
    }

    /**
     * the error of a transfer. when credentials were asked, libgit2 1.4 often reports a later
     * unrelated error (e.g. "config value 'http.followRedirects' was not found"), so say what happened.
     */
    private GitException transferError(String what, ID error) {
        GitException ge = new GitException(what + ": " + description(error));
        if (delegate.authAsked > 0) {
            String hint = delegate.authUrl == null ? ""
                    : delegate.authUrl.contains("github.com") ? " GitHub does not accept account passwords, use a personal access token as the password."
                    : delegate.authUrl.contains("bitbucket.org") ? vavi.apps.gitup.model.Accounts.BITBUCKET_HINT : "";
            return new GitException(what + ": authentication failed for " + delegate.authUrl + "." + hint
                    + " (" + ge.getMessage().substring(what.length() + 2) + ")");
        }
        return ge;
    }

    /** fetches the default branches of every remote (with prune) */
    public void fetchAll() {
        delegate.reset();
        ID pool = pool();
        try {
            IDByReference e = new IDByReference();
            ID remotes = Foundation.sendReturnsID(repo, "listRemotes:", e); // NSArray
            if (isNil(remotes)) throw error("list remotes", e);
            long count = Foundation.send(remotes, "count", Long.class);
            for (long i = 0; i < count; i++) fetch(Foundation.sendReturnsID(remotes, "objectAtIndex:", i), e);
        } finally {
            drain(pool);
        }
    }

    /** fetches the default branches of a remote (with prune) */
    public void fetch(String remoteName) {
        delegate.reset();
        ID pool = pool();
        try {
            IDByReference e = new IDByReference();
            fetch(remote(remoteName, e), e);
        } finally {
            drain(pool);
        }
    }

    /** pushes a local branch to its upstream, or to "origin" setting the upstream when there is none */
    public void push(String localBranch, boolean hasUpstream) {
        delegate.reset();
        ID pool = pool();
        try {
            IDByReference e = new IDByReference();
            ID branch = Foundation.sendReturnsID(repo, "findLocalBranchWithName:error:", localBranch, e);
            if (isNil(branch)) throw error("branch " + localBranch, e);
            commandLog.add(hasUpstream ? "git push origin " + vavi.apps.gitup.model.CommandLog.quote(localBranch)
                    : "git push -u origin " + vavi.apps.gitup.model.CommandLog.quote(localBranch), "GitUpKit transport, to the upstream");
            boolean ok;
            if (hasUpstream) {
                ok = send("pushLocalBranchToUpstream:force:usedRemote:error:", branch, false, null, e);
            } else {
                ok = send("pushLocalBranch:toRemote:force:setUpstream:error:", branch, remote("origin", e), false, true, e);
            }
            if (!ok) throw transferError("push " + localBranch, e.getValue());
        } finally {
            drain(pool);
        }
    }

    /** a local branch and the name of the branch on the remote (SourceTree's push dialog) */
    public record BranchPush(String localBranch, String remoteBranch) {}

    /**
     * {@code -[GCRepository _pushSourceReference:toRemote:destinationReference:force:error:]} takes
     * C strings and a git_remote*, sent with a fixed prototype
     */
    interface PushMsgSend extends com.sun.jna.Library {
        PushMsgSend INSTANCE = com.sun.jna.Native.load("objc", PushMsgSend.class,
                java.util.Map.of(com.sun.jna.Library.OPTION_STRING_ENCODING, "UTF-8"));

        com.sun.jna.Pointer sel_registerName(String name);

        byte objc_msgSend(com.sun.jna.Pointer self, com.sun.jna.Pointer sel, String source, com.sun.jna.Pointer remote,
                          String destination, byte force, com.sun.jna.ptr.PointerByReference error);
    }

    /**
     * pushes local branches to (possibly differently named) branches of a remote, then all tags when asked.
     * tracking is not set here (see {@code GitRepo#setUpstream}).
     */
    public void pushBranches(String remoteName, java.util.List<BranchPush> pushes, boolean tags, boolean force) {
        delegate.reset();
        ID pool = pool();
        try {
            IDByReference e = new IDByReference();
            ID remote = remote(remoteName, e);
            ID gitRemote = Foundation.sendReturnsID(remote, "private"); // git_remote*
            com.sun.jna.Pointer self = new com.sun.jna.Pointer(repo.longValue());
            com.sun.jna.Pointer sel = PushMsgSend.INSTANCE.sel_registerName("_pushSourceReference:toRemote:destinationReference:force:error:");
            for (BranchPush p : pushes) {
                commandLog.add("git push " + (force ? "--force " : "") + vavi.apps.gitup.model.CommandLog.quote(remoteName) + " "
                        + vavi.apps.gitup.model.CommandLog.quote(p.localBranch() + ":" + p.remoteBranch()), "GitUpKit transport");
                com.sun.jna.ptr.PointerByReference err = new com.sun.jna.ptr.PointerByReference();
                byte ok = PushMsgSend.INSTANCE.objc_msgSend(self, sel, "refs/heads/" + p.localBranch(),
                        new com.sun.jna.Pointer(gitRemote.longValue()), "refs/heads/" + p.remoteBranch(), (byte) (force ? 1 : 0), err);
                if (ok == 0) {
                    ID nsError = err.getValue() != null ? ID.fromLong(com.sun.jna.Pointer.nativeValue(err.getValue())) : null;
                    throw transferError("push " + p.localBranch() + " to " + remoteName + "/" + p.remoteBranch(), nsError);
                }
            }
            if (tags) {
                commandLog.add("git push " + (force ? "--force " : "") + "--tags " + vavi.apps.gitup.model.CommandLog.quote(remoteName), "GitUpKit transport");
                if (!send("pushAllTagsToRemote:force:error:", remote, force, e)) throw transferError("push tags to " + remoteName, e.getValue());
            }
        } finally {
            drain(pool);
        }
    }

    /** deletes a branch on its remote, e.g. "origin/topic" */
    public void deleteRemoteBranch(String remoteBranch) {
        delegate.reset();
        int slash = remoteBranch.indexOf('/');
        commandLog.add("git push " + vavi.apps.gitup.model.CommandLog.quote(remoteBranch.substring(0, Math.max(slash, 0)))
                + " --delete " + vavi.apps.gitup.model.CommandLog.quote(remoteBranch.substring(slash + 1)), "GitUpKit transport");
        ID pool = pool();
        try {
            IDByReference e = new IDByReference();
            ID branch = Foundation.sendReturnsID(repo, "findRemoteBranchWithName:error:", remoteBranch, e);
            if (isNil(branch)) throw error("remote branch " + remoteBranch, e);
            if (!send("deleteRemoteBranchFromRemote:error:", branch, e)) throw transferError("delete " + remoteBranch, e.getValue());
        } finally {
            drain(pool);
        }
    }

    @Override
    public void close() {
        if (repo == null) return;
        Foundation.sendReturnsVoid(repo, "setDelegate:", (Object) null);
        Foundation.cfRelease(repo);
        repo = null;
        Foundation.cfRelease(delegateProxy);
        delegateProxy = null;
    }

    /** GCRepositoryDelegate, methods are called by name through the rococoa proxy */
    public static class Delegate {

        private final Prompter prompter;
        private final Consumer<String> progress;

        /** credentials asked in the current operation (by GitUpKit, on the main thread) */
        volatile int authAsked;
        volatile String authUrl;

        void reset() {
            authAsked = 0;
            authUrl = null;
        }

        Delegate(Prompter prompter, Consumer<String> progress) {
            this.prompter = prompter;
            this.progress = progress;
        }

        private static String str(ID id) {
            return id == null || id.isNull() ? null : Foundation.toString(Foundation.sendReturnsID(id, "description"));
        }

        /** writes an autoreleased NSString to an {@code NSString**} */
        private static void out(long pointer, String value) {
            if (pointer == 0 || value == null) return;
            ID s = Foundation.cfString(value);
            Foundation.sendReturnsID(s, "autorelease");
            new Pointer(pointer).setLong(0, s.longValue());
        }

        public void repository_willStartTransferWithURL(ID repository, ID url) {
            progress.accept("transferring " + str(url));
        }

        public void repository_updateTransferProgress_transferredBytes(ID repository, float p, NSUInteger bytes) {
            progress.accept(String.format("transferring %d%% (%,d bytes)", Math.round(p * 100), bytes.longValue()));
        }

        public void repository_didFinishTransferWithURL_success(ID repository, ID url, boolean success) {
            progress.accept(success ? "done" : "failed");
        }

        // NSString** parameters are received as raw addresses

        public boolean repository_requiresPlainTextAuthenticationForURL_user_username_password(ID repository, ID url, ID user, long username, long password) {
            authAsked++;
            authUrl = str(url);
            String[] up = prompter.userPassword(str(url), str(user));
            if (up == null) return false;
            out(username, up[0]);
            out(password, up[1]);
            return true;
        }

        public boolean repository_requiresSSHAuthenticationForURL_user_username_publicKeyPath_privateKeyPath_passphrase(
                ID repository, ID url, ID user, long username, long publicKeyPath, long privateKeyPath, long passphrase) {
            authAsked++;
            authUrl = str(url);
            Path ssh = Path.of(System.getProperty("user.home"), ".ssh");
            Path key = null;
            for (String name : new String[] {"id_ed25519", "id_ecdsa", "id_rsa"}) {
                if (Files.isRegularFile(ssh.resolve(name))) {
                    key = ssh.resolve(name);
                    break;
                }
            }
            if (key == null) return false;
            String pass = "";
            if (isEncrypted(key)) {
                pass = prompter.passphrase(str(url), key.toString());
                if (pass == null) return false;
            }
            String u = str(user);
            out(username, u != null ? u : "git");
            out(publicKeyPath, key + ".pub");
            out(privateKeyPath, key.toString());
            out(passphrase, pass);
            return true;
        }

        /** PEM "ENCRYPTED" or openssh-key-v1 with a cipher other than "none" */
        static boolean isEncrypted(Path key) {
            try {
                String s = Files.readString(key, StandardCharsets.US_ASCII);
                if (s.contains("ENCRYPTED")) return true;
                if (!s.contains("OPENSSH PRIVATE KEY")) return false;
                String b64 = s.replaceAll("-----[^-]+-----", "").replaceAll("\\s", "");
                byte[] b = Base64.getDecoder().decode(b64);
                int p = "openssh-key-v1".length() + 1;
                int len = ((b[p] & 0xff) << 24) | ((b[p + 1] & 0xff) << 16) | ((b[p + 2] & 0xff) << 8) | (b[p + 3] & 0xff);
                return !"none".equals(new String(b, p + 4, len, StandardCharsets.US_ASCII));
            } catch (IOException | RuntimeException e) {
                return false;
            }
        }
    }
}
