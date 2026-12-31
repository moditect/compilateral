# Compilateral

Speeds up Maven builds with large modules by compiling each module with several javac instances at once.

**Experimental.** There are no releases; build it from source. Use it for local builds, not for artifacts you publish.

## When does it help?

When one or two large Java modules take up most of the build. Times of entire Maven builds without tests, on a 16-core
Ryzen 9 9950X:

| Build | javac | Compilateral |
|---|---|---|
| Trino, `trino-main` and the modules it needs (`install`) | 37.9 s | 21.5 s |
| Hardwood (`verify`) | 8.4 s | 6.7 s |
| Debezium (`test-compile`) | 28.1 s | 28.1 s |
| Flink with `-T 8` (`install`) | 117 s | 118 s |

`trino-main` has about 5,000 source files. Debezium's code is spread over many small modules. In Flink, much of the time
goes into Scala and packaging, and `-T 8` already uses several cores.

One recorded run each of the Trino builds, with times as reported by Maven. The table has the average of two other runs,
including the start of the JVM.

![Timeline of two Maven builds of trino-main on a 16-core machine, without running tests. With plain javac, the build takes 38 seconds, 25 of them for compiling trino-main, and mostly uses only a few of the 32 CPU threads. With Compilateral, it takes 20 seconds, 7 of them for compiling trino-main, during which nearly all CPU threads are busy most of the time.](images/trino-main.png)

Main or test sources of a module with fewer than 200 files are compiled by plain javac, as generating the headers would
take longer than it saves.

## Usage

Build and install it (JDK 25):

    ./mvnw install

Then pass the extension to any Maven build. The project's POM needs no change:

    ./mvnw verify -Dmaven.ext.class.path=<this repo>/extension/target/compilateral-extension-0.1-SNAPSHOT.jar

The build must run on JDK 25 with `maven-compiler-plugin` 3.x (tried with 3.16.0), and with these JVM flags, in
`MAVEN_OPTS` or the project's `.mvn/jvm.config`:

    --add-exports=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED
    --add-exports=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED
    --add-exports=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED
    --add-exports=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED
    --add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED

`-Dmaven.compiler.compilerId=javac` turns it off for a build. Further system properties: `compilateral.threads`
(default: all cores) and `compilateral.minFiles` (default: 200).

## How it works

![Flow of a compilation. Turbine reads the sources, the dependency JARs and, packed into temporary JARs, the class directories of the class path, and writes headers.jar with the signatures of all sources. HeaderCompleter completes that file. One javac per CPU thread, 32 in this example, then compiles its group of the sources against headers.jar and the class path. The class files go to a staging directory and, if all groups succeed, to target/classes or target/test-classes.](images/flow.png)

1. [Turbine](https://github.com/google/turbine) writes a jar with the signatures of all sources of the module.
2. `HeaderCompleter` adds what Turbine omits: bridge methods and the `abstract` flag of enums with abstract methods.
3. The sources are split into groups of similar size, and one javac per thread compiles each group against that jar.
4. If all succeed, the classes move to the output directory.

Plain javac compiles instead, with the reason logged, for: modules with few files, annotation processors, `module-info`,
preview features, a forked javac, missing JVM flags, and sources whose signatures do not compile.

## Known limits

- Without `-parameters`, anonymous classes get `arg0`, ... as names of the constructor parameters they take over from a
  superclass, as they do for a superclass from a jar. This is debug information only.
- Some compiler-generated parameters lack the `final` flag, which is visible only through reflection.
- `HeaderCompleter` calls a non-public method of javac, `TransTypes.addBridges`, which a new JDK may change.
  `CompilateralCompilerTest` compares the class files with those of plain javac.
