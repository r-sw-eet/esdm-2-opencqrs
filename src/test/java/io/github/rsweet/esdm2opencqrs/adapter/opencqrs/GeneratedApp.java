package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/** An app the generator wrote, compiled on the classpath it ships with, so a test runs the app and not a stand-in. */
final class GeneratedApp {

    /** One replacement in a file of the example, where {@code from} occurs once. */
    record Edit(String file, String from, String to) {}

    private static final Map<String, GeneratedApp> BUILT = new ConcurrentHashMap<>();
    private static final AtomicInteger ASKED = new AtomicInteger();
    private static Path root;

    final String name;
    final String basePackage;
    final boolean postgres;
    final Path directory;
    final Map<String, String> files;

    private GeneratedApp(String name, boolean postgres, Path directory, Map<String, String> files) {
        this.name = name;
        this.basePackage = basePackage(name);
        this.postgres = postgres;
        this.directory = directory;
        this.files = files;
    }

    private static String basePackage(String name) {
        return "app." + name.replaceAll("^\\d+-", "").replace("-", "");
    }

    static GeneratedApp of(String example, boolean postgres, Edit... edits) {
        String key = example + "|" + postgres + "|" + List.of(edits);
        return BUILT.computeIfAbsent(key, missing -> build(example, Family.example(example), "model", postgres, edits));
    }

    /** The example and edits that {@code data.models} of a vector file names. */
    static GeneratedApp of(Map<String, Object> model, boolean postgres) {
        Edit[] edits = ((List<?>) model.get("edits")).stream().map(Vectors::object)
                .map(edit -> new Edit((String) edit.get("file"), (String) edit.get("from"), (String) edit.get("to"))).toArray(Edit[]::new);
        String example = (String) model.get("example");
        String folder = String.valueOf(model.getOrDefault("folder", "model"));
        return BUILT.computeIfAbsent(example + "|" + postgres + "|" + List.of(edits),
                missing -> build(example, Family.example(example, folder), folder, postgres, edits));
    }

    /** An app from a folder that holds {@code model} and perhaps {@code external-systems}. */
    static GeneratedApp from(String name, Path folder, boolean postgres) {
        return build(name, folder, "model", postgres);
    }

    /** An example whose generated files are changed before they are compiled, for a fault that no store can bring about. */
    static GeneratedApp patched(String example, boolean postgres, Edit... generated) {
        return build(example, Family.example(example), "model", postgres, List.of(generated), new Edit[0]);
    }

    private static GeneratedApp build(String name, Path example, String models, boolean postgres, Edit... edits) {
        return build(name, example, models, postgres, List.of(), edits);
    }

    private static GeneratedApp build(String name, Path example, String models, boolean postgres, List<Edit> patches, Edit... edits) {
        try {
            Path directory = Files.createTempDirectory(root(), name + "-");
            Path source = directory.resolve("source");
            copy(example, source);
            for (Edit edit : edits) {
                edit(source.resolve(edit.file()), edit.from(), edit.to());
            }
            Map<String, Object> options = new LinkedHashMap<>();
            options.put("appName", name);
            options.put("basePackage", basePackage(name));
            if (Files.isDirectory(source.resolve("external-systems"))) {
                options.put("wiring", Wiring.load(source.resolve("external-systems")));
            }
            OpenCqrsAdapter adapter = postgres ? new OpenCqrsPostgresAdapter() : new OpenCqrsAdapter();
            var project = adapter.generate(ModelFactory.create(DocumentLoader.loadDirectory(source.resolve(models))), options);
            project.writeTo(directory.resolve("app"));
            for (Edit patch : patches) {
                edit(directory.resolve("app/src/main/java").resolve(basePackage(name).replace('.', '/')).resolve(patch.file()), patch.from(), patch.to());
            }
            GeneratedApp app = new GeneratedApp(name, postgres, directory, project.files());
            app.compile(sources(directory.resolve("app/src/main/java")), app.classes());
            copy(directory.resolve("app/src/main/resources"), app.classes());
            return app;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void edit(Path file, String from, String to) throws IOException {
        String text = Files.readString(file);
        if (text.indexOf(from) < 0 || text.indexOf(from) != text.lastIndexOf(from)) {
            throw new IllegalStateException(file.getFileName() + ": the text to replace does not occur once: " + from);
        }
        Files.writeString(file, text.replace(from, to));
    }

    private static synchronized Path root() throws IOException {
        if (root == null) {
            Path created = Files.createTempDirectory("opencqrs-apps-");
            root = created;
            java.lang.Runtime.getRuntime().addShutdownHook(new Thread(() -> delete(created)));
        }
        return root;
    }

    private static void delete(Path folder) {
        try (Stream<Path> files = Files.walk(folder)) {
            files.sorted(Comparator.reverseOrder()).forEach(file -> file.toFile().delete());
        } catch (IOException ignored) {
            // a file that went away meanwhile
        }
    }

    /** A copy of an example that a test changes file by file. */
    static Path copyOf(String example) {
        try {
            Path folder = Files.createTempDirectory(root(), example + "-source-");
            copy(Family.example(example), folder);
            return folder;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> files = Files.walk(from)) {
            for (Path file : files.filter(found -> !found.startsWith(from.resolve("generated"))).toList()) {
                Path target = to.resolve(from.relativize(file).toString());
                if (Files.isDirectory(file)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(file, target);
                }
            }
        }
    }

    private static List<Path> sources(Path folder) throws IOException {
        try (Stream<Path> files = Files.walk(folder)) {
            return files.filter(file -> file.toString().endsWith(".java")).toList();
        }
    }

    Path classes() {
        return directory.resolve("classes");
    }

    /** The classpath of the running app, its own classes first. */
    String classpath() {
        return classes() + File.pathSeparator + libraries();
    }

    private String libraries() {
        return System.getProperty("esdm2opencqrs.app." + (postgres ? "postgres" : "eventsourcingdb"));
    }

    /** What the compiler says about the app with every warning on. */
    List<String> warnings() {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        var found = new javax.tools.DiagnosticCollector<JavaFileObject>();
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(null, null, null)) {
            Path to = Files.createDirectories(directory.resolve("linted"));
            compiler.getTask(null, manager, found, List.of("-proc:none", "-parameters", "-Xlint:all,-processing,-classfile", "-d", to.toString(), "-cp", classpath()), null,
                    manager.getJavaFileObjectsFromPaths(sources(directory.resolve("app/src/main/java")))).call();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return found.getDiagnostics().stream().map(Object::toString).toList();
    }

    private void compile(List<Path> sources, Path to) throws IOException {
        compile(sources, to, classpath());
    }

    private void compile(List<Path> sources, Path to, String path) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        Files.createDirectories(to);
        java.io.StringWriter errors = new java.io.StringWriter();
        try (StandardJavaFileManager manager = compiler.getStandardFileManager(null, null, null)) {
            Iterable<? extends JavaFileObject> units = manager.getJavaFileObjectsFromPaths(sources);
            List<String> options = List.of("-proc:none", "-parameters", "-nowarn", "-d", to.toString(), "-cp", path);
            if (!compiler.getTask(errors, manager, null, options, null, units).call()) {
                throw new AssertionError("the generated app does not compile:\n" + errors);
            }
        }
    }

    /**
     * Runs a method body inside the app, in its package {@code support} with everything {@code Kit} has in scope;
     * {@code env} and {@code input} are its arguments. The result comes back as parsed JSON.
     */
    Object ask(Map<String, String> env, Map<String, ?> input, String body, String... kits) {
        String asked = "Ask" + ASKED.incrementAndGet();
        Path folder = directory.resolve("asked/" + asked);
        try {
            String pkg = basePackage + ".support";
            Path source = folder.resolve(asked + ".java");
            Files.createDirectories(folder);
            Files.writeString(source, "package " + pkg + ";\nimport java.util.*;\nimport java.util.concurrent.*;\n"
                    + "import java.util.concurrent.atomic.*;\nimport org.bson.Document;\nimport com.mongodb.client.MongoCollection;\nimport static " + pkg + ".Kit.*;\n"
                    + java.util.Arrays.stream(kits).map(each -> "import static " + pkg + "." + each + ".*;\n").collect(java.util.stream.Collectors.joining())
                    + "public final class " + asked + " {\n  public static Object ask(Map<String, Object> input) throws Throwable {\n"
                    + body + "\n  }\n}\n");
            Path kit = folder.resolve("Kit.java");
            try (var in = GeneratedApp.class.getResourceAsStream("/kit/" + (postgres ? "Postgres" : "EventSourcingDb") + "Kit.java.tmpl");
                    var shared = GeneratedApp.class.getResourceAsStream("/kit/Kit.java.tmpl")) {
                String text = new String(shared.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                        .replace("{{stores}}", new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                Files.writeString(kit, text.replace("{{pkg}}", basePackage));
            }
            List<Path> units = new ArrayList<>(List.of(source, kit));
            for (String each : kits) {
                try (var in = GeneratedApp.class.getResourceAsStream("/kit/" + each + ".java.tmpl")) {
                    units.add(Files.writeString(folder.resolve(each + ".java"),
                            new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).replace("{{pkg}}", basePackage)));
                }
            }
            Path classes = folder.resolve("classes");
            compile(units, classes);
            return run(pkg + "." + asked, pkg + ".Kit", classes, env, input);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Object run(String type, String kit, Path classes, Map<String, String> env, Map<String, ?> input) {
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        try (URLClassLoader loader = new URLClassLoader(urls(classes), ClassLoader.getPlatformClassLoader())) {
            thread.setContextClassLoader(loader);
            Class<?> kitType = loader.loadClass(kit);
            kitType.getMethod("open", Map.class).invoke(null, env);
            try {
                String answer = (String) kitType.getMethod("ask", Class.class, Map.class)
                        .invoke(null, loader.loadClass(type), new LinkedHashMap<>(input));
                return Family.JSON.readValue(answer, Object.class);
            } finally {
                kitType.getMethod("close").invoke(null);
            }
        } catch (java.lang.reflect.InvocationTargetException e) {
            // As text: the classes of the cause are gone with their loader, and the test worker hangs on one it cannot load.
            java.io.StringWriter trace = new java.io.StringWriter();
            e.getCause().printStackTrace(new java.io.PrintWriter(trace));
            throw new AssertionError("the driver failed: " + trace);
        } catch (ReflectiveOperationException | IOException e) {
            throw new IllegalStateException(e);
        } finally {
            thread.setContextClassLoader(before);
        }
    }

    private URL[] urls(Path first) {
        List<URL> urls = new ArrayList<>();
        try {
            urls.add(first.toUri().toURL());
            for (String entry : classpath().split(File.pathSeparator)) {
                urls.add(Path.of(entry).toUri().toURL());
            }
        } catch (MalformedURLException e) {
            throw new IllegalStateException(e);
        }
        return urls.toArray(URL[]::new);
    }

    /** Starts the app in a process of its own, as its container does; the arguments go to its main class. */
    RunningApp start(Map<String, String> env, String... arguments) {
        return RunningApp.start(this, env, arguments);
    }

    record Tested(List<String> passed, List<String> failed, String output) {}

    /** Compiles and runs the tests that the generator wrote for the app, in a process of their own. */
    Tested tests() {
        try {
            Path classes = directory.resolve("test-classes");
            Path reports = directory.resolve("reports");
            String path = classes + File.pathSeparator + classes() + File.pathSeparator
                    + System.getProperty("esdm2opencqrs.app." + (postgres ? "postgres" : "eventsourcingdb") + ".tests");
            compile(sources(directory.resolve("app/src/test/java")), classes, path);
            Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", path,
                    "org.junit.platform.console.ConsoleLauncher", "execute", "--scan-classpath=" + classes, "--disable-banner", "--details=none", "--reports-dir=" + reports)
                    .redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            process.waitFor();
            List<String> passed = new ArrayList<>();
            List<String> failed = new ArrayList<>();
            var cases = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(reports.resolve("TEST-junit-jupiter.xml").toFile())
                    .getElementsByTagName("testcase");
            for (int n = 0; n < cases.getLength(); n++) {
                var one = (org.w3c.dom.Element) cases.item(n);
                boolean bad = one.getElementsByTagName("failure").getLength() + one.getElementsByTagName("error").getLength() + one.getElementsByTagName("skipped").getLength() > 0;
                (bad ? failed : passed).add(one.getAttribute("name").replaceAll("\\(.*", ""));
            }
            return new Tested(passed, failed, output);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException | javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Runs one {@code ops} command of the app and waits for its end. */
    RunningApp.Ended ops(Map<String, String> env, String... arguments) {
        String[] all = Stream.concat(Stream.of("ops"), Stream.of(arguments)).toArray(String[]::new);
        try (RunningApp app = start(env, all)) {
            return new RunningApp.Ended(app.exit(60), app.out(), app.err());
        }
    }
}
