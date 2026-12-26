/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package vavi.apps.gitup.objc;

import java.nio.file.Path;

import org.rococoa.Foundation;
import org.rococoa.ID;
import org.rococoa.IDByReference;

import vavi.apps.gitup.jna.LibGit2;
import vavi.apps.gitup.model.GitException;


/**
 * GitUpKit objects handled by plain ids, not by rococoa's wrappers.
 * <p>
 * rococoa 0.8.18 releases what it wrapped only when the application exits. a GCRemote keeps its connection
 * and a GCRepository its pack files until they are deallocated, so the background fetch left an open socket every time
 * (and over 10240 open files no process, e.g. git, can be started on macOS).
 * even when the garbage collector releases them, it does not know how expensive they are.
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-12-27 nsano initial version <br>
 */
final class Objc {

    static {
        // GitUpKit must be loaded (on the main thread) before its classes are looked up
        LibGit2.INSTANCE.hashCode();
    }

    private Objc() {}

    /** an NSAutoreleasePool, what the messages return lives until {@link #drain} */
    static ID pool() {
        return Foundation.sendReturnsID(Foundation.getClass("NSAutoreleasePool"), "new");
    }

    static void drain(ID pool) {
        Foundation.sendReturnsVoid(pool, "drain");
    }

    static boolean isNil(ID id) {
        return id == null || id.isNull();
    }

    /** sends a message returning an object, not owned (except alloc, new, copy...) */
    static ID send(ID receiver, String selector, Object... args) {
        return Foundation.sendReturnsID(receiver, selector, args);
    }

    /** sends a message returning BOOL */
    static boolean sendBool(ID receiver, String selector, Object... args) {
        return Foundation.send(receiver, selector, Boolean.class, args);
    }

    /** sends a message returning NSString */
    static String sendString(ID receiver, String selector, Object... args) {
        return Foundation.send(receiver, selector, String.class, args);
    }

    /** NSArray's count */
    static long count(ID array) {
        return Foundation.send(array, "count", Long.class);
    }

    /** NSArray's element */
    static ID at(ID array, long index) {
        return send(array, "objectAtIndex:", index);
    }

    /** NSError's message */
    static String description(ID error) {
        return isNil(error) ? "unknown error" : sendString(error, "localizedDescription");
    }

    static GitException error(String what, IDByReference e) {
        return new GitException(what + ": " + description(e.getValue()));
    }

    /** opens a GCRepository, call in a pool. the caller owns it, {@link Foundation#cfRelease} */
    static ID openRepository(Path workdir) {
        IDByReference e = new IDByReference();
        // init releases the allocated object when it fails
        ID repo = send(send(Foundation.getClass("GCRepository"), "alloc"), "initWithExistingLocalRepository:error:", workdir.toString(), e);
        if (isNil(repo)) throw error("open", e);
        return repo;
    }
}
