/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package vavi.apps.gitup.model;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;


/**
 * IdeTest. the repository browser's "Open in IDE" detection.
 *
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-11-23 nsano initial version <br>
 */
class IdeTest {

    @TempDir
    Path dir;

    static final Predicate<Ide> ALL = i -> true;

    static final Ide IDEA = Ide.preset("idea");
    static final Ide ECLIPSE = Ide.preset("eclipse");
    static final Ide XCODE = Ide.preset("xcode");
    static final Ide ZED = Ide.preset("zed");

    @Test
    void noMarkersUsesPreferred() {
        assertEquals(List.of(), Ide.detectAll(dir, ALL));
        assertEquals(ZED, Ide.detect(dir, ZED, ALL));
    }

    @Test
    void onlyXcodeProject() throws Exception {
        Files.createDirectory(dir.resolve("Foo.xcodeproj"));
        assertEquals(XCODE, Ide.detect(dir, IDEA, ALL));
        assertEquals(dir.resolve("Foo.xcodeproj"), XCODE.marker(dir));
    }

    @Test
    void workspaceBeforeProject() throws Exception {
        Files.createDirectory(dir.resolve("Foo.xcodeproj"));
        Files.createDirectory(dir.resolve("Foo.xcworkspace"));
        assertEquals(dir.resolve("Foo.xcworkspace"), XCODE.marker(dir));
    }

    @Test
    void severalUsesPreferred() throws Exception {
        Files.createDirectory(dir.resolve(".idea"));
        Files.createFile(dir.resolve(".project"));
        Files.createFile(dir.resolve(".classpath"));
        assertEquals(List.of(IDEA, ECLIPSE), Ide.detectAll(dir, ALL));
        assertEquals(IDEA, Ide.detect(dir, IDEA, ALL));
        assertEquals(ECLIPSE, Ide.detect(dir, ECLIPSE, ALL));
        // the preferred one is not among them -> the presets' order
        assertEquals(IDEA, Ide.detect(dir, ZED, ALL));
    }

    @Test
    void notInstalledIsSkipped() throws Exception {
        Files.createDirectory(dir.resolve("Foo.xcodeproj"));
        assertEquals(IDEA, Ide.detect(dir, IDEA, i -> i != XCODE));
    }

    @Test
    void globNeedsName() throws Exception {
        Files.createFile(dir.resolve(".iml"));
        assertNull(IDEA.marker(dir));
        Files.createFile(dir.resolve("foo.iml"));
        assertEquals(dir.resolve("foo.iml"), IDEA.marker(dir));
    }
}
