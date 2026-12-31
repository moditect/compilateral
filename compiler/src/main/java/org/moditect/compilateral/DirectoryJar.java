package org.moditect.compilateral;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/// Packs the classes of a directory into a jar, as Turbine reads its class path from jars only.
final class DirectoryJar {

    static void write(Path dir, Path jar) throws IOException {
        List<Path> classes;
        try (Stream<Path> w = Files.walk(dir)) {
            classes = w.filter(p -> p.toString().endsWith(".class")).sorted().toList();
        }
        try (ZipOutputStream o = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(jar)))) {
            o.setLevel(1);
            for (Path c : classes) {
                String name = dir.relativize(c).toString().replace('\\', '/');
                if (name.startsWith("META-INF/")) {
                    continue;
                }
                o.putNextEntry(new ZipEntry(name));
                Files.copy(c, o);
                o.closeEntry();
            }
        }
    }
}
