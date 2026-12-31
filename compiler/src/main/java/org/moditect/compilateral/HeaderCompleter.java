package org.moditect.compilateral;

import java.io.*;
import java.lang.classfile.*;
import java.lang.classfile.attribute.*;
import java.lang.constant.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import javax.tools.*;
import com.sun.tools.javac.api.JavacTaskImpl;
import com.sun.tools.javac.code.*;
import com.sun.tools.javac.code.Symbol.*;
import com.sun.tools.javac.comp.Enter;
import com.sun.tools.javac.comp.Env;
import com.sun.tools.javac.comp.TransTypes;
import com.sun.tools.javac.tree.*;
import com.sun.tools.javac.util.*;

/// Completes a Turbine header jar with what javac records but Turbine omits: bridge methods, chosen by javac's own
/// TransTypes over the header classes, and the ABSTRACT flag of enums that declare abstract methods.
///
/// Runs in its own class loader below the system one, as Maven's plugin realms do not see `jdk.compiler`; it must
/// therefore depend on nothing but the JDK.
public class HeaderCompleter {
    record M(String name, String desc, int flags) {}

    public static int[] complete(Path jar, String cp, java.util.List<String> options) throws Exception {
        LinkedHashMap<String, byte[]> cls = new LinkedHashMap<>(), other = new LinkedHashMap<>();
        try (ZipFile z = new ZipFile(jar.toFile())) {
            for (ZipEntry e : Collections.list(z.entries())) {
                if (e.isDirectory()) continue;
                byte[] b = z.getInputStream(e).readAllBytes();
                if (e.getName().endsWith(".class") && !e.getName().startsWith("META-INF/")) cls.put(e.getName().substring(0, e.getName().length() - 6), b);
                else other.put(e.getName(), b);
            }
        }
        Map<String, java.util.List<M>> add = new HashMap<>();
        Set<String> abstractEnums = new HashSet<>();
        java.util.List<String> opts = new ArrayList<>(options);
        opts.addAll(java.util.List.of("-proc:none", "-classpath", jar + File.pathSeparator + cp));
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        JavaCompiler jc = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager fm = jc.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            JavaFileObject dummy = new SimpleJavaFileObject(URI.create("string:///Dummy$$.java"), JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean i) { return "class Dummy$$ {}"; }
            };
            JavacTaskImpl task = (JavacTaskImpl) jc.getTask(null, fm, diagnostics, opts, null, java.util.List.of(dummy));
            task.enter(task.parse());
            Context c = task.getContext();
            Symtab syms = Symtab.instance(c); Names names = Names.instance(c); Types types = Types.instance(c);
            TransTypes tt = TransTypes.instance(c);
            Field make = TransTypes.class.getDeclaredField("make"); make.setAccessible(true); make.set(tt, TreeMaker.instance(c));
            // only used for casts in the bridge bodies, which are discarded; visit() points it at the class in hand
            Field envField = TransTypes.class.getDeclaredField("env"); envField.setAccessible(true);
            Env<?> env = Enter.instance(c).getEnv(syms.enterClass(syms.unnamedModule, names.fromString("Dummy$$")));
            envField.set(tt, env);
            Method ab = TransTypes.class.getDeclaredMethod("addBridges", JCDiagnostic.DiagnosticPosition.class, ClassSymbol.class, ListBuffer.class); ab.setAccessible(true);
            Set<ClassSymbol> done = new HashSet<>();
            for (String n : cls.keySet()) {
                if (n.endsWith("package-info") || n.endsWith("module-info")) continue;
                ClassSymbol s = syms.enterClass(syms.unnamedModule, names.fromString(n.replace('/', '.')));
                s.complete();
                visit(s, cls.keySet(), done, types, tt, env, ab, add, abstractEnums);
            }
        }
        for (Diagnostic<?> d : diagnostics.getDiagnostics())
            if (d.getKind() == Diagnostic.Kind.ERROR) throw new IllegalStateException("completing headers: " + d.getMessage(Locale.ROOT));
        int nb = 0;
        for (java.util.List<M> l : add.values()) nb += l.size();
        Path tmp = jar.resolveSibling(jar.getFileName() + ".tmp");
        ClassFile cf = ClassFile.of();
        try (ZipOutputStream o = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
            o.setLevel(1);
            for (Map.Entry<String, byte[]> e : other.entrySet()) put(o, e.getKey(), e.getValue());
            for (Map.Entry<String, byte[]> e : cls.entrySet()) {
                byte[] b = e.getValue();
                java.util.List<M> ms = add.getOrDefault(e.getKey(), java.util.List.of());
                ClassModel m = cf.parse(b);
                boolean inner = !abstractEnums.isEmpty() && m.findAttribute(Attributes.innerClasses()).map(a -> a.classes().stream().anyMatch(i -> abstractEnums.contains(i.innerClass().asInternalName()))).orElse(false);
                boolean self = abstractEnums.contains(e.getKey());
                if (!ms.isEmpty() || inner || self) {
                    b = cf.transformClass(m, new ClassTransform() {
                        @Override public void accept(ClassBuilder cb, ClassElement el) {
                            if (self && el instanceof AccessFlags f) cb.withFlags(f.flagsMask() | ClassFile.ACC_ABSTRACT);
                            else if (inner && el instanceof InnerClassesAttribute ic) cb.with(InnerClassesAttribute.of(ic.classes().stream().map(i ->
                                    abstractEnums.contains(i.innerClass().asInternalName()) ? InnerClassInfo.of(i.innerClass(), i.outerClass(), i.innerName(), i.flagsMask() | ClassFile.ACC_ABSTRACT) : i).toList()));
                            else cb.with(el);
                        }
                        @Override public void atEnd(ClassBuilder cb) {
                            for (M x : ms) cb.withMethod(x.name, MethodTypeDesc.ofDescriptor(x.desc), x.flags, mb -> { });
                        }
                    });
                }
                put(o, e.getKey() + ".class", b);
            }
        }
        Files.move(tmp, jar, StandardCopyOption.REPLACE_EXISTING);
        return new int[] { nb, abstractEnums.size() };
    }

    static void put(ZipOutputStream o, String n, byte[] b) throws IOException { o.putNextEntry(new ZipEntry(n)); o.write(b); o.closeEntry(); }

    /// Supertypes first, as in TransTypes.translateClass: a class sees the bridges its superclasses already have.
    static void visit(ClassSymbol s, Set<String> own, Set<ClassSymbol> done, Types types, TransTypes tt, Env<?> env, Method ab,
            Map<String, java.util.List<M>> add, Set<String> abstractEnums) throws Exception {
        String n = s.flatname.toString().replace('.', '/');
        if (!own.contains(n) || !done.add(s)) return;
        if (types.supertype(s.type).tsym instanceof ClassSymbol p) visit(p, own, done, types, tt, env, ab, add, abstractEnums);
        for (Type i : types.interfaces(s.type)) if (i.tsym instanceof ClassSymbol p) visit(p, own, done, types, tt, env, ab, add, abstractEnums);
        if ((s.flags() & Flags.ENUM) != 0) for (Symbol m : s.members().getSymbols()) if (m.kind == Kinds.Kind.MTH && (m.flags() & Flags.ABSTRACT) != 0) { abstractEnums.add(n); break; }
        ListBuffer<JCTree> out = new ListBuffer<>();
        env.enclClass.sym = s;
        env.toplevel.packge = s.packge();
        ab.invoke(tt, null, s, out);
        for (JCTree t : out) {
            MethodSymbol b = ((JCTree.JCMethodDecl) t).sym;
            StringBuilder d = new StringBuilder("(");
            Type e = types.erasure(b.type);
            for (Type p : e.getParameterTypes()) desc(p, types, d);
            desc(e.getReturnType(), types, d.append(')'));
            add.computeIfAbsent(n, k -> new ArrayList<>()).add(new M(b.name.toString(), d.toString(), (int) (b.flags() & (Flags.PUBLIC | Flags.PROTECTED)) | ClassFile.ACC_SYNTHETIC | ClassFile.ACC_BRIDGE));
        }
    }

    static void desc(Type t, Types types, StringBuilder b) {
        switch (t.getTag()) {
            case BYTE -> b.append('B'); case CHAR -> b.append('C'); case SHORT -> b.append('S'); case INT -> b.append('I');
            case LONG -> b.append('J'); case FLOAT -> b.append('F'); case DOUBLE -> b.append('D'); case BOOLEAN -> b.append('Z'); case VOID -> b.append('V');
            case ARRAY -> desc(types.elemtype(t), types, b.append('['));
            case CLASS -> b.append('L').append(((ClassSymbol) t.tsym).flatname.toString().replace('.', '/')).append(';');
            default -> throw new IllegalStateException("unexpected erased type " + t + " " + t.getTag());
        }
    }
}
