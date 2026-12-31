package org.moditect.compilateral;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.jar.JarFile;

import javax.inject.Named;
import javax.inject.Singleton;
import javax.tools.ToolProvider;

import org.codehaus.plexus.compiler.CompilerConfiguration;
import org.codehaus.plexus.compiler.CompilerException;
import org.codehaus.plexus.compiler.CompilerMessage;
import org.codehaus.plexus.compiler.CompilerResult;
import org.codehaus.plexus.compiler.javac.JavacCompiler;

import com.google.turbine.diag.TurbineError;
import com.google.turbine.main.Main;

/// Compiles the sources of one goal with several javac instances at once: Turbine writes a header jar of all sources,
/// [HeaderCompleter] adds what Turbine omits, and each thread then compiles its share of the files against that jar.
/// A compilation it does not support, and one whose headers fail, goes to plain javac.
@Named("compilateral")
@Singleton
public class CompilateralCompiler extends JavacCompiler {

    private static final List<String> INTERNALS = List.of("api", "code", "comp", "tree", "util");

    /// One pool for the whole build, so that modules built in parallel by `-T` share the cores.
    private ExecutorService pool;
    private Method completer;

    @Override
    public String getCompilerId() {
        return "compilateral";
    }

    @Override
    public CompilerResult performCompile(CompilerConfiguration config) throws CompilerException {
        String[] sources = getSourceFiles(config);
        int threads = Integer.getInteger("compilateral.threads", Runtime.getRuntime().availableProcessors());
        String reason = unsupported(config, sources, threads);
        if (reason != null) {
            if (sources.length > 0) {
                getLog().info("Compiling serially: " + reason);
            }
            return super.performCompile(config);
        }
        Path output = Path.of(config.getOutputLocation()).toAbsolutePath();
        Path work = null;
        try {
            Files.createDirectories(output);
            // next to the output, so that publishing the classes is a rename
            work = Files.createTempDirectory(output.getParent(), "compilateral");
            Path staging = Files.createDirectory(work.resolve("classes"));
            Path headers = work.resolve("headers.jar");
            long start = System.nanoTime();
            try {
                headers(config, sources, headers);
            }
            catch (Exception | LinkageError | TurbineError e) {
                // Invalid sources are the common case; javac reports them in its usual form, and all at once.
                getLog().info("Compiling serially: no headers (" + firstLine(e) + ")");
                getLog().debug("Header compilation failed", e);
                return super.performCompile(config);
            }
            long compiled = System.nanoTime();
            CompilerResult result = shards(config, sources, headers, staging, threads);
            if (result.isSuccess()) {
                publish(staging, output);
            }
            getLog().info(String.format("Compiled %d files in parallel: headers %d ms, bodies %d ms", sources.length,
                    (compiled - start) / 1_000_000, (System.nanoTime() - compiled) / 1_000_000));
            return result;
        }
        catch (IOException e) {
            throw new CompilerException("Parallel compilation failed", e);
        }
        finally {
            delete(work);
        }
    }

    /// @return why the compilation must go to plain javac, or `null` if it can run in parallel
    private static String unsupported(CompilerConfiguration config, String[] sources, int threads) throws CompilerException {
        int min = Integer.getInteger("compilateral.minFiles", 200);
        if (threads < 2) {
            return "only one thread";
        }
        if (sources.length < min) {
            return sources.length + " files, fewer than " + min;
        }
        if (config.isFork()) {
            return "javac is forked";
        }
        if (config.isEnablePreview()) {
            return "preview features are enabled";
        }
        if (!isEmpty(config.getModulepathEntries()) || Arrays.stream(sources).anyMatch(s -> s.endsWith("module-info.java"))) {
            return "the sources form a module";
        }
        Module javac = ToolProvider.getSystemJavaCompiler().getClass().getModule();
        Module unnamed = ClassLoader.getSystemClassLoader().getUnnamedModule();
        List<String> flags = new ArrayList<>();
        for (String p : INTERNALS) {
            String name = "com.sun.tools.javac." + p;
            // HeaderCompleter calls a package-private method of javac's TransTypes
            boolean open = p.equals("comp");
            if (open ? !javac.isOpen(name, unnamed) : !javac.isExported(name, unnamed)) {
                flags.add((open ? "--add-opens" : "--add-exports") + "=jdk.compiler/" + name + "=ALL-UNNAMED");
            }
        }
        if (!flags.isEmpty()) {
            return "add " + String.join(" ", flags) + " to .mvn/jvm.config";
        }
        String processor = processor(config);
        return processor == null ? null : "annotation processing is enabled (" + processor + ")";
    }

    /// Finds an annotation processor javac would run. Compiler plugins such as Error Prone are none.
    private static String processor(CompilerConfiguration config) throws CompilerException {
        if ("none".equals(config.getProc())) {
            return null;
        }
        if (config.getAnnotationProcessors() != null && config.getAnnotationProcessors().length > 0) {
            return config.getAnnotationProcessors()[0];
        }
        if (!isEmpty(config.getProcessorModulePathEntries())) {
            return "processor module path";
        }
        List<String> path = config.getProcessorPathEntries();
        if (isEmpty(path)) {
            // Since JDK 23, javac only looks for processors on the class path when asked to.
            if (Runtime.version().feature() >= 23 && config.getProc() == null) {
                return null;
            }
            path = config.getClasspathEntries();
        }
        String service = "META-INF/services/javax.annotation.processing.Processor";
        for (String entry : path) {
            File f = new File(entry);
            if (f.isDirectory() && new File(f, service).exists()) {
                return entry;
            }
            if (f.isFile()) {
                try (JarFile jar = new JarFile(f)) {
                    if (jar.getEntry(service) != null) {
                        return f.getName();
                    }
                }
                catch (IOException e) {
                    throw new CompilerException("Cannot read " + f, e);
                }
            }
        }
        return null;
    }

    private void headers(CompilerConfiguration config, String[] sources, Path jar) throws Exception {
        List<String> platform = new ArrayList<>();
        List<String> args = new ArrayList<>(List.of("--output", jar.toString()));
        if (config.getReleaseVersion() != null && !config.getReleaseVersion().isEmpty()) {
            platform.addAll(List.of("--release", config.getReleaseVersion()));
        }
        else {
            args.addAll(List.of("--system", System.getProperty("java.home")));
        }
        args.add("--classpath");
        // Turbine rejects class path entries that are directories
        Path dirs = jar.resolveSibling("classpath");
        List<String> classpath = config.getClasspathEntries();
        int n = 0;
        for (String e : classpath) {
            Path p = Path.of(e);
            if (Files.isDirectory(p)) {
                Path zipped = Files.createDirectories(dirs).resolve(n++ + ".jar");
                DirectoryJar.write(p, zipped);
                args.add(zipped.toString());
            }
            else if (Files.exists(p)) {
                args.add(e);
            }
        }
        args.add("--sources");
        args.addAll(Arrays.asList(sources));
        args.add("--javacopts");
        args.addAll(platform);
        if (platform.isEmpty()) {
            if (config.getSourceVersion() != null) {
                args.addAll(List.of("-source", config.getSourceVersion()));
            }
            if (config.getTargetVersion() != null) {
                args.addAll(List.of("-target", config.getTargetVersion()));
            }
        }
        args.addAll(List.of("-parameters", "--"));
        Main.compile(args.toArray(String[]::new));
        try {
            completer().invoke(null, jar, String.join(File.pathSeparator, classpath), platform);
        }
        catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception x) {
                throw x;
            }
            throw e;
        }
    }

    private CompilerResult shards(CompilerConfiguration config, String[] sources, Path headers, Path staging, int threads) throws CompilerException, IOException {
        // javac's own arguments, but with the headers ahead of the class path and nothing to find on the source path:
        // a file of another shard found there would be compiled again.
        String[] args = buildCompilerArguments(config, sources, String.valueOf(Runtime.version().feature()));
        boolean classpath = false;
        boolean sourcepath = false;
        boolean destination = false;
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals("-classpath")) {
                args[i + 1] = headers + File.pathSeparator + args[i + 1];
                classpath = true;
            }
            else if (args[i].equals("-sourcepath")) {
                args[i + 1] = "";
                sourcepath = true;
            }
            else if (args[i].equals("-d")) {
                args[i + 1] = staging.toString();
                destination = true;
            }
        }
        if (!destination) {
            throw new CompilerException("javac arguments name no output directory");
        }
        List<String> all = new ArrayList<>(Arrays.asList(args));
        if (!classpath) {
            all.addAll(List.of("-classpath", headers.toString()));
        }
        if (!sourcepath) {
            all.addAll(List.of("-sourcepath", ""));
        }
        String[] shardArgs = all.toArray(String[]::new);

        List<Future<CompilerResult>> futures = new ArrayList<>();
        for (List<String> shard : split(sources, threads)) {
            futures.add(pool(threads).submit(() -> inProcessCompiler().compileInProcess(shardArgs, config, shard.toArray(String[]::new))));
        }
        boolean success = true;
        // shards repeat the messages that are about the compilation as a whole
        Map<String, CompilerMessage> messages = new LinkedHashMap<>();
        CompilerException failure = null;
        for (Future<CompilerResult> f : futures) {
            try {
                CompilerResult r = f.get();
                success &= r.isSuccess();
                for (CompilerMessage m : r.getCompilerMessages()) {
                    messages.putIfAbsent(m.getKind() + "|" + (m.getStartLine() > 0 ? m : m.getMessage()), m);
                }
            }
            catch (ExecutionException e) {
                failure = new CompilerException("A shard failed: " + e.getCause(), e.getCause());
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                futures.forEach(x -> x.cancel(true));
                throw new CompilerException("Interrupted", e);
            }
        }
        if (failure != null) {
            throw failure;
        }
        List<CompilerMessage> sorted = new ArrayList<>(messages.values());
        sorted.sort(Comparator.comparing((CompilerMessage m) -> m.getFile() == null ? "" : m.getFile()).thenComparingInt(CompilerMessage::getStartLine));
        return new CompilerResult(success, sorted);
    }

    /// Moves the classes of a successful compilation to the output directory; a failed one leaves that as it was.
    private static void publish(Path staging, Path output) throws IOException {
        Files.walkFileTree(staging, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) throws IOException {
                Files.createDirectories(output.resolve(staging.relativize(d)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                Files.move(f, output.resolve(staging.relativize(f)), StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /// Splits the files into groups of similar size, largest file first into the smallest group.
    static List<List<String>> split(String[] sources, int n) {
        Map<String, Long> size = new HashMap<>();
        for (String s : sources) {
            size.put(s, new File(s).length());
        }
        List<String> sorted = new ArrayList<>(size.keySet());
        sorted.sort(Comparator.comparing((String s) -> -size.get(s)).thenComparing(Comparator.naturalOrder()));
        List<List<String>> r = new ArrayList<>();
        long[] load = new long[Math.min(n, sorted.size())];
        for (int i = 0; i < load.length; i++) {
            r.add(new ArrayList<>());
        }
        for (String s : sorted) {
            int min = 0;
            for (int i = 1; i < load.length; i++) {
                if (load[i] < load[min]) {
                    min = i;
                }
            }
            r.get(min).add(s);
            load[min] += size.get(s);
        }
        r.forEach(Collections::sort);
        return r;
    }

    private synchronized ExecutorService pool(int threads) {
        if (pool == null) {
            pool = Executors.newFixedThreadPool(threads, r -> {
                Thread t = new Thread(r, "compilateral");
                t.setDaemon(true);
                return t;
            });
        }
        return pool;
    }

    private synchronized Method completer() throws ReflectiveOperationException {
        if (completer == null) {
            URL self = CompilateralCompiler.class.getProtectionDomain().getCodeSource().getLocation();
            ClassLoader loader = new URLClassLoader(new URL[] { self }, ClassLoader.getSystemClassLoader());
            completer = loader.loadClass("org.moditect.compilateral.HeaderCompleter").getMethod("complete", Path.class, String.class, List.class);
        }
        return completer;
    }

    private static boolean isEmpty(List<?> l) {
        return l == null || l.isEmpty();
    }

    private static String firstLine(Throwable e) {
        return e.toString().lines().findFirst().orElse("");
    }

    private static void delete(Path dir) {
        if (dir == null) {
            return;
        }
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                    Files.delete(f);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                    Files.delete(d);
                    return FileVisitResult.CONTINUE;
                }
            });
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
