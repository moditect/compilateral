# Compilateral

Speeds up Maven builds with large modules by compiling each module with several javac instances at once.

**Experimental.** There are no releases; build it from source. Use it for local builds, not for artifacts you publish.

## Usage

Build and install it (JDK 25):

    mvn install

Then pass the extension to any Maven build. The project's POM needs no change:

    ./mvnw verify -Dmaven.ext.class.path=<this repo>/extension/target/compilateral-extension-0.1-SNAPSHOT.jar

The build must run on JDK 25 with `maven-compiler-plugin` 3.x (tried with 3.16.0), and with these JVM flags, in
`MAVEN_OPTS` or the project's `.mvn/jvm.config`:

    --add-exports=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED
    --add-exports=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED
    --add-exports=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED
    --add-exports=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED
    --add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED

For builds of some seconds, add `-XX:TieredStopAtLevel=1` to `MAVEN_OPTS`: the C2 compiler otherwise competes with
javac for the cores. Leave it out for builds of a minute or more, which are faster with C2.

`-Dmaven.compiler.compilerId=javac` turns it off for a build. Further system properties: `compilateral.threads`
(default: all cores) and `compilateral.minFiles` (default: 200).

## How it works

1. [Turbine](https://github.com/google/turbine) writes a jar with the signatures of all sources of the module.
2. `HeaderCompleter` adds what Turbine omits: bridge methods and the `abstract` flag of enums with abstract methods.
3. The sources are split into groups of similar size, and one javac per thread compiles each group against that jar.
4. If all succeed, the classes move to the output directory.

Plain javac compiles instead, with the reason logged, for: modules with few files, annotation processors, `module-info`,
preview features, a forked javac, missing JVM flags, and sources whose signatures do not compile.

## Known limits

- Without `-parameters`, anonymous classes get `arg0`, ... as names of the constructor parameters they take over from a
  superclass, as they do for a superclass from a jar. This is debug information only.
- `HeaderCompleter` calls a non-public method of javac, `TransTypes.addBridges`, which a new JDK may change.
  `CompilateralCompilerTest` compares the class files with those of plain javac.
