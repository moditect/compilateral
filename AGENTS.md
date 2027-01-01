# Compilateral

A Maven core extension that compiles a large module with several javac instances at once. Read the README's "How it
works" and "Known limits" before changing the compiler.

- `compiler/`: `CompilateralCompiler`, a Plexus compiler (`compilerId` `compilateral`). It writes a header jar with
  Turbine, completes it with `HeaderCompleter`, splits the sources into groups, and runs one javac per thread against
  that jar. It is built for Java 25 and uses javac internals (`com.sun.tools.javac.*`).
- `extension/`: `CompilateralExtension`, a lifecycle participant that adds the compiler to every project's
  `maven-compiler-plugin`. It is built with `release 17` because it runs in Maven's own JVM. Keep it free of JDK 25
  APIs.

# Building

Run `mvn` from a JDK 25 installation. The repository has no Maven wrapper. Use `mvn verify` to build and test, and
`mvn install` before you try the extension on another project.

The compiler module's `compilerArgs` and surefire `argLine` already pass the `--add-exports`/`--add-opens` flags for
`jdk.compiler`. Any new use of a javac-internal package needs its flag in four places: those two, `INTERNALS` in
`CompilateralCompiler` (which checks at run time that the flag is set), and the README's list of the flags users must
set.

To try a change on a real build, run that build with
`-Dmaven.ext.class.path=<this repo>/extension/target/compilateral-extension-0.1-SNAPSHOT.jar`, the README's JVM
flags, and optionally `-Dcompilateral.threads=N` or `-Dcompilateral.minFiles=N`. Compare it with
`-Dmaven.compiler.compilerId=javac`, which turns Compilateral off.

# Correctness

The class files must match those of plain javac, apart from the README's "Known limits". Any new difference goes in
that list. `CompilateralCompilerTest` compares the class files of both, so a change to `HeaderCompleter` or to how
the sources are split needs a case there.

When Compilateral cannot handle a compilation, it hands it to plain javac and logs `Compiling serially: <reason>`. A
new limitation becomes another reason in `unsupported()`. Sources whose headers Turbine cannot compile also go to
javac, so that the user sees javac's usual errors. Never fail a build that plain javac would pass.

When a shard fails, the output directory receives no class files: the shards write to a staging directory next to it,
which moves into place only when all of them succeed.

`HeaderCompleter` calls `TransTypes.addBridges`, a non-public javac method. On a new JDK, check it first.

# Coding

- Fail early: validate inputs and throw on misuse. Silent failures are never an option.
- To fix a bug, start with a failing test. Then fix the bug and show that the test passes.
- No unsafe downcasts that can lose a value. Use `Math.toIntExact()` and similar.
- Keep cyclomatic complexity low. Before writing new code, look for an existing helper in the same class or package.
- Add imports instead of fully-qualified class names. Do not use `var`. Nothing enforces these yet.
- `CompilateralCompiler` is a `@Singleton` with one thread pool for the whole build. With `mvn -T`, several modules
  call `performCompile` at once, so keep the state of one compilation in local variables, not in fields or
  `ThreadLocal`s.
- Tests use JUnit Jupiter and AssertJ, without Mockito mocks.

# Maven

- Plugin versions belong in the parent `pom.xml`'s `<pluginManagement>`. Module POMs name plugins by
  `groupId`/`artifactId` only.
- Versions of the Maven and Plexus APIs go in the parent POM's properties (`maven.version`,
  `plexus.compiler.version`), because they must match the Maven the extension runs in.

# Git

Several agent sessions may work on this repository at once, and sessions that share a checkout share HEAD. Before
committing to a branch, move into your own worktree under `.claude/worktrees/<branch-name>`, which `.gitignore`
excludes. Remove the worktree once its work is pushed. Reading a branch or a PR (`gh pr diff`, or `git fetch` and then
`git diff FETCH_HEAD`) needs no worktree.

- Stage explicit paths. Never `git add -A` or `git commit -a`.
- Before committing, check that `git rev-parse --abbrev-ref HEAD` is the branch you expect, and that `git status`
  lists only files you touched.
- Commit subjects are short and in the imperative mood, as in the existing history. Begin with `#<issue>` when the
  change has a GitHub issue. The body explains why, not what.

# Reviews

When asked to review a change, write the findings to a Markdown file with a `[ ]` checkbox in front of each actionable
item. When addressing them later, check each one off (`[x]`) as it is resolved.
