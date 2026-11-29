import com.sun.source.tree.MemberSelectTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.lang.model.element.ExecutableElement;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

/**
 * 在实际发行 runtime 内检查 Java 21 语义分析和固定 JAR 依赖读取。
 */
public final class JavaCompilerRuntimeProbe {
    public static void main(String[] args) throws Exception {
        if (args.length != 1 || Runtime.version().feature() != 21) {
            throw new IllegalStateException("Java 21 runtime and an isolated probe directory are required");
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null || ModuleLayer.boot().findModule("jdk.compiler").isEmpty()
                || ModuleLayer.boot().findModule("jdk.zipfs").isEmpty()) {
            throw new IllegalStateException("Compiler or JAR filesystem provider is unavailable");
        }
        Path work = Path.of(args[0]);
        Path dependency = work.resolve("fixed-dependency.jar");
        try (var jar = new JarOutputStream(Files.newOutputStream(dependency));
                var bytes = JavaCompilerRuntimeProbe.class.getResourceAsStream("/RuntimeProbeDependency.class")) {
            if (bytes == null) throw new IllegalStateException("Fixed dependency fixture is missing");
            jar.putNextEntry(new JarEntry("RuntimeProbeDependency.class"));
            bytes.transferTo(jar);
            jar.closeEntry();
        }
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            files.setLocationFromPaths(StandardLocation.CLASS_PATH, List.of(dependency));
            files.setLocationFromPaths(StandardLocation.ANNOTATION_PROCESSOR_PATH, List.of(work.resolve("empty")));
            var source = new SimpleJavaFileObject(URI.create("string:///BoundProbe.java"), JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return "record FixedRecord(int n) {} class BoundProbe { String value(Object input, RuntimeProbeDependency dep) {"
                            + " return switch(input) { case String text -> dep.value() + text; default -> \"\"; }; } }";
                }
            };
            var task = (JavacTask) compiler.getTask(null, files, diagnostics,
                    List.of("--release", "21", "-proc:none", "-implicit:none"), null, List.of(source));
            var units = task.parse();
            task.analyze();
            if (diagnostics.getDiagnostics().stream().anyMatch(item -> item.getKind() == Diagnostic.Kind.ERROR)) {
                throw new IllegalStateException("Fixed semantic probe failed: " + diagnostics.getDiagnostics());
            }
            var trees = Trees.instance(task);
            var matches = new AtomicInteger();
            for (var unit : units) {
                new TreePathScanner<Void, Void>() {
                    @Override public Void visitMemberSelect(MemberSelectTree tree, Void ignored) {
                        var element = trees.getElement(getCurrentPath());
                        if (element instanceof ExecutableElement method && method.getSimpleName().contentEquals("value")
                                && method.getEnclosingElement().getSimpleName().contentEquals("RuntimeProbeDependency")) {
                            matches.incrementAndGet();
                        }
                        return super.visitMemberSelect(tree, ignored);
                    }
                }.scan(unit, null);
            }
            if (matches.get() != 1) throw new IllegalStateException("Fixed JAR method binding was not resolved exactly once");
        }
        System.out.println("WORKBENCH_JAVA21_COMPILER_PROBE_OK");
    }
}

/**
 * 仅供发行探测的固定依赖，不包含项目代码。
 */
final class RuntimeProbeDependency {
    public String value() { return "fixed"; }
}
