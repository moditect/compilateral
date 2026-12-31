package org.moditect.compilateral;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.codehaus.plexus.compiler.CompilerConfiguration;
import org.codehaus.plexus.compiler.CompilerMessage;
import org.codehaus.plexus.compiler.CompilerResult;
import org.codehaus.plexus.compiler.javac.InProcessCompiler;
import org.codehaus.plexus.compiler.javac.JavacCompiler;
import org.codehaus.plexus.compiler.javac.JavaxToolsCompiler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/// Compiles with one shard per source file, so that all classes see each other through the headers only.
class CompilateralCompilerTest {

    private static final Map<String, String> SOURCES = Map.of(
            // A subclass must not repeat the bridge methods of its superclass: a generic parameter, a covariant
            // return type, and a public method inherited from a class that is not public
            "Key", "public abstract class Key implements Comparable<Key> { public int compareTo(Key o) { return 0; } }",
            "BlobKey", "public class BlobKey extends Key { }",
            "Vertex", "public class Vertex { public Object[] tasks() { return null; } }",
            "JobVertex", "public class JobVertex extends Vertex { @Override public String[] tasks() { return null; } }",
            "SpeculativeVertex", "public class SpeculativeVertex extends JobVertex { }",
            "Hidden", "class Hidden { public void run() { } }",
            "Visible", "public class Visible extends Hidden { }",
            "MoreVisible", "public class MoreVisible extends Visible { }",
            // Users of an enum with abstract methods record it as abstract
            "Stats", "public class Stats { public enum Granularity { SINGLE { String id() { return \"s\"; } }; abstract String id(); } }",
            "StatsUser", "public class StatsUser { String id(Stats.Granularity g) { return g.id(); } Object key = new BlobKey() { }; }");

    @TempDir
    Path dir;

    private final AtomicInteger javacRuns = new AtomicInteger();

    @BeforeEach
    void oneShardPerFile() {
        System.setProperty("compilateral.minFiles", "2");
        System.setProperty("compilateral.threads", String.valueOf(SOURCES.size() + 1));
    }

    @AfterEach
    void clearProperties() {
        System.clearProperty("compilateral.minFiles");
        System.clearProperty("compilateral.threads");
    }

    @Test
    void writesTheSameClassFilesAsJavac() throws Exception {
        writeSources(SOURCES);

        CompilerResult serial = new JavacCompiler() {
            @Override
            protected InProcessCompiler inProcessCompiler() {
                return new JavaxToolsCompiler();
            }
        }.performCompile(configuration("serial"));
        CompilerResult parallel = parallelCompiler().performCompile(configuration("parallel"));

        assertThat(serial.isSuccess()).isTrue();
        assertThat(parallel.isSuccess()).isTrue();
        assertThat(javacRuns).hasValue(SOURCES.size());
        Map<String, byte[]> expected = classFiles("serial");
        Map<String, byte[]> actual = classFiles("parallel");
        assertThat(actual.keySet()).isEqualTo(expected.keySet());
        assertThat(expected.keySet()).filteredOn(name -> !Arrays.equals(expected.get(name), actual.get(name))).isEmpty();
    }

    @Test
    void writesNoClassFilesWhenAShardFails() throws Exception {
        writeSources(SOURCES);
        writeSources(Map.of("Broken", "class Broken { int f() { return \"x\"; } }"));

        CompilerResult result = parallelCompiler().performCompile(configuration("parallel"));

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getCompilerMessages()).filteredOn(CompilerMessage::isError).extracting(CompilerMessage::getMessage)
                .containsExactly("incompatible types: java.lang.String cannot be converted to int");
        assertThat(javacRuns).hasValue(SOURCES.size() + 1);
        assertThat(classFiles("parallel").keySet()).isEmpty();
        try (Stream<Path> left = Files.list(dir)) {
            assertThat(left.map(p -> p.getFileName().toString())).containsExactlyInAnyOrder("src", "parallel");
        }
    }

    @Test
    void leavesAnInvalidSignatureToJavac() throws Exception {
        writeSources(SOURCES);
        writeSources(Map.of("Broken", "class Broken { Missing f() { return null; } }"));

        CompilerResult result = parallelCompiler().performCompile(configuration("parallel"));

        assertThat(result.isSuccess()).isFalse();
        assertThat(javacRuns).hasValue(1);
        assertThat(result.getCompilerMessages()).filteredOn(CompilerMessage::isError).singleElement()
                .satisfies(m -> assertThat(m.getMessage().lines().findFirst()).hasValue("cannot find symbol"));
    }

    private CompilateralCompiler parallelCompiler() {
        InProcessCompiler javac = new JavaxToolsCompiler();
        return new CompilateralCompiler() {
            @Override
            protected InProcessCompiler inProcessCompiler() {
                return (args, config, sources) -> {
                    javacRuns.incrementAndGet();
                    return javac.compileInProcess(args, config, sources);
                };
            }
        };
    }

    private void writeSources(Map<String, String> sources) throws IOException {
        Path src = Files.createDirectories(dir.resolve("src/p"));
        for (Map.Entry<String, String> s : sources.entrySet()) {
            Files.writeString(src.resolve(s.getKey() + ".java"), "package p;\n" + s.getValue() + "\n");
        }
    }

    private CompilerConfiguration configuration(String output) throws IOException {
        CompilerConfiguration c = new CompilerConfiguration();
        c.addSourceLocation(dir.resolve("src").toString());
        Set<File> files = new HashSet<>();
        try (Stream<Path> w = Files.walk(dir.resolve("src"))) {
            w.filter(Files::isRegularFile).map(Path::toFile).forEach(files::add);
        }
        c.setSourceFiles(files);
        c.setOutputLocation(Files.createDirectories(dir.resolve(output)).toString());
        c.setClasspathEntries(List.of(c.getOutputLocation()));
        c.setReleaseVersion("21");
        c.setDebug(true);
        c.setParameters(true);
        return c;
    }

    private Map<String, byte[]> classFiles(String output) throws IOException {
        Path root = dir.resolve(output);
        Map<String, byte[]> r = new TreeMap<>();
        try (Stream<Path> w = Files.walk(root)) {
            for (Path p : w.filter(Files::isRegularFile).toList()) {
                r.put(root.relativize(p).toString(), Files.readAllBytes(p));
            }
        }
        return r;
    }
}
