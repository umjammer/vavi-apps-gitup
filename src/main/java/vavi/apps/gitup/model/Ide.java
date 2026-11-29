/*
 * Copyright (c) 2026 by Naohide Sano, All rights reserved.
 *
 * Programmed by Naohide Sano
 */

package vavi.apps.gitup.model;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.stream.Stream;


/**
 * IDEs a repository can be opened in (the repository browser's "Open in IDE"), macOS application bundles
 * started by {@code open -a <bundle> <folder>}.
 *
 * @param apps the bundle names (without ".app") in order of preference, e.g. Ultimate before Community
 * @param markers the files or folders at a repository's top that tell it is a project of this IDE, a name or
 *                "*.ext", in order of preference
 * @param opensMarker true when the found marker (e.g. Xcode's *.xcodeproj) is opened instead of the folder
 * @author <a href="mailto:umjammer@gmail.com">Naohide Sano</a> (nsano)
 * @version 0.00 2026-11-04 nsano initial version <br>
 */
public record Ide(String id, String name, List<String> apps, List<String> markers, boolean opensMarker) {

    public static final String DEFAULT = "idea";

    public static final List<Ide> PRESETS = List.of(
            new Ide("idea", "IntelliJ IDEA", List.of("IntelliJ IDEA", "IntelliJ IDEA Ultimate", "IntelliJ IDEA CE", "IntelliJ IDEA OSS", "IntelliJ IDEA Community Edition"), List.of(".idea", "*.iml", "*.ipr")),
            new Ide("eclipse", "Eclipse", List.of("Eclipse", "Eclipse IDE", "Eclipse Java"), List.of(".project", ".classpath")),
            new Ide("vscode", "Visual Studio Code", List.of("Visual Studio Code", "Visual Studio Code - Insiders"), List.of(".vscode", "*.code-workspace")),
            new Ide("cursor", "Cursor", List.of("Cursor"), List.of(".cursor", ".cursorrules")),
            new Ide("windsurf", "Windsurf", List.of("Windsurf"), List.of(".windsurf", ".windsurfrules")),
            new Ide("zed", "Zed", List.of("Zed", "Zed Preview"), List.of(".zed")),
            new Ide("fleet", "Fleet", List.of("Fleet"), List.of(".fleet")),
            new Ide("android-studio", "Android Studio", List.of("Android Studio", "Android Studio Preview"), List.of()),
            new Ide("pycharm", "PyCharm", List.of("PyCharm", "PyCharm Professional Edition", "PyCharm CE", "PyCharm Community Edition"), List.of()),
            new Ide("webstorm", "WebStorm", List.of("WebStorm"), List.of()),
            new Ide("goland", "GoLand", List.of("GoLand"), List.of()),
            new Ide("clion", "CLion", List.of("CLion"), List.of()),
            new Ide("rider", "Rider", List.of("Rider"), List.of()),
            new Ide("rustrover", "RustRover", List.of("RustRover"), List.of()),
            new Ide("netbeans", "Apache NetBeans", List.of("Apache NetBeans", "NetBeans"), List.of("nbproject", "nb-configuration.xml")),
            new Ide("xcode", "Xcode", List.of("Xcode"), List.of("*.xcworkspace", "*.xcodeproj"), true),
            new Ide("sublime", "Sublime Text", List.of("Sublime Text"), List.of("*.sublime-project")),
            new Ide("nova", "Nova", List.of("Nova"), List.of(".nova")),
            new Ide("bbedit", "BBEdit", List.of("BBEdit"), List.of()));

    public Ide(String id, String name, List<String> apps, List<String> markers) {
        this(id, name, apps, markers, false);
    }

    public static Ide preset(String id) {
        return PRESETS.stream().filter(t -> t.id().equals(id)).findFirst().orElse(PRESETS.getFirst());
    }

    /** where application bundles are looked up, including one level of sub folders (e.g. JetBrains Toolbox's) */
    private static final List<Path> APP_DIRS = List.of(Path.of("/Applications"), Path.of(System.getProperty("user.home"), "Applications"));

    private static volatile List<Path> bundles;

    /** @return the application bundles, scanned once (a few directory listings) */
    private static List<Path> bundles() {
        if (bundles == null) {
            List<Path> list = new ArrayList<>();
            for (Path dir : APP_DIRS) {
                for (Path p : list(dir)) {
                    if (p.getFileName().toString().endsWith(".app")) list.add(p);
                    else for (Path q : list(p)) if (q.getFileName().toString().endsWith(".app")) list.add(q);
                }
            }
            bundles = List.copyOf(list);
        }
        return bundles;
    }

    private static List<Path> list(Path dir) {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isDirectory).toList();
        } catch (IOException | UncheckedIOException e) {
            return List.of();
        }
    }

    /** @return the installed bundle of this IDE, null when not found */
    public Path bundle() {
        for (String app : apps) {
            String file = app + ".app";
            for (Path b : bundles()) if (b.getFileName().toString().equals(file)) return b;
        }
        return null;
    }

    public boolean installed() {
        return bundle() != null;
    }

    /** @return the installed presets */
    public static List<Ide> installedPresets() {
        return PRESETS.stream().filter(Ide::installed).toList();
    }

    /** @return the first entry at the top of the folder matching one of the markers (in the markers' order), null when none */
    public Path marker(Path folder) {
        if (markers.isEmpty()) return null;
        List<Path> entries;
        try (Stream<Path> s = Files.list(folder)) {
            entries = s.sorted().toList();
        } catch (IOException | UncheckedIOException e) {
            return null;
        }
        return marker(entries);
    }

    private Path marker(List<Path> entries) {
        for (String m : markers) {
            for (Path e : entries) if (matches(m, e.getFileName().toString())) return e;
        }
        return null;
    }

    private static boolean matches(String marker, String file) {
        return marker.startsWith("*") ? file.endsWith(marker.substring(1)) && file.length() > marker.length() - 1 : file.equals(marker);
    }

    /**
     * the IDE to open a repository in: the IDEs whose project files are at the folder's top, the preferred one
     * (the settings') when it is among them, else the first of them in {@link #PRESETS}' order; IDEs not installed
     * are skipped. the preferred one when no installed IDE's project files are found.
     *
     * @param folder the repository's work tree
     * @param preferred the settings' IDE
     */
    public static Ide detect(Path folder, Ide preferred) {
        return detect(folder, preferred, Ide::installed);
    }

    static Ide detect(Path folder, Ide preferred, Predicate<Ide> installed) {
        List<Ide> found = detectAll(folder, installed);
        if (found.isEmpty() || found.contains(preferred)) return preferred;
        return found.getFirst();
    }

    /** @return the installed IDEs whose project files are at the folder's top, in {@link #PRESETS}' order */
    public static List<Ide> detectAll(Path folder) {
        return detectAll(folder, Ide::installed);
    }

    static List<Ide> detectAll(Path folder, Predicate<Ide> installed) {
        List<Path> entries;
        try (Stream<Path> s = Files.list(folder)) {
            entries = s.sorted().toList();
        } catch (IOException | UncheckedIOException e) {
            return List.of();
        }
        return PRESETS.stream().filter(i -> !i.markers.isEmpty() && i.marker(entries) != null && installed.test(i)).toList();
    }

    /**
     * opens the folder in this IDE, by the found bundle or else by the name (Launch Services looks it up).
     * when {@link #opensMarker} the project file found in the folder is opened instead.
     */
    public void open(Path folder) throws IOException {
        Path b = bundle();
        Path target = opensMarker ? Objects.requireNonNullElse(marker(folder), folder) : folder;
        new ProcessBuilder("open", "-a", b != null ? b.toString() : apps.getFirst(), target.toString()).start();
    }

    @Override
    public String toString() {
        return name + (installed() ? "" : " (not found)");
    }
}
