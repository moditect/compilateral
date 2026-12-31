package org.moditect.compilateral;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/// Packs the classes of a directory into a jar, as Turbine reads its class path from jars only.
/// The jar is temporary: the classes are read in parallel and stored uncompressed.
final class DirectoryJar {

    private record Entry(ZipEntry header, byte[] content) {
    }

    static void write(Path dir, Path jar) throws IOException {
        List<Path> classes;
        try (Stream<Path> w = Files.walk(dir)) {
            classes = w.filter(p -> p.toString().endsWith(".class") && !dir.relativize(p).startsWith("META-INF")).sorted().toList();
        }
        List<Entry> entries;
        try {
            entries = classes.parallelStream().map(c -> read(dir, c)).toList();
        }
        catch (UncheckedIOException e) {
            throw e.getCause();
        }
        try (ZipOutputStream o = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(jar)))) {
            for (Entry e : entries) {
                o.putNextEntry(e.header());
                o.write(e.content());
                o.closeEntry();
            }
        }
    }

    private static Entry read(Path dir, Path file) {
        try {
            byte[] content = Files.readAllBytes(file);
            CRC32 crc = new CRC32();
            crc.update(content);
            // a stored entry needs its size and checksum up front
            ZipEntry header = new ZipEntry(dir.relativize(file).toString().replace('\\', '/'));
            header.setMethod(ZipEntry.STORED);
            header.setSize(content.length);
            header.setCrc(crc.getValue());
            return new Entry(header, content);
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
