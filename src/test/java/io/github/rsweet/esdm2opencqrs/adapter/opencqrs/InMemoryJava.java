package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/** Compiles emitted Java sources in memory, so a test runs the generated code instead of reading it. */
final class InMemoryJava {

    private final ClassLoader loader;
    private final Map<String, ByteArrayOutputStream> classes;

    private InMemoryJava(ClassLoader loader, Map<String, ByteArrayOutputStream> classes) {
        this.loader = loader;
        this.classes = classes;
    }

    /** Writes the compiled classes under {@code dir}, so a child JVM can run them and end with its own exit code. */
    Path writeTo(Path dir) throws IOException {
        for (Map.Entry<String, ByteArrayOutputStream> compiled : classes.entrySet()) {
            Path file = dir.resolve(compiled.getKey().replace('.', '/') + ".class");
            Files.createDirectories(file.getParent());
            Files.write(file, compiled.getValue().toByteArray());
        }
        return dir;
    }

    /** The {@code -Xlint:all} warnings javac gives on the sources whose class name starts with {@code prefix}. */
    static List<String> warnings(Map<String, String> sources, String prefix) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        List<JavaFileObject> units = new ArrayList<>();
        sources.forEach((name, code) -> units.add(new SimpleJavaFileObject(
                URI.create("string:///" + name.replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return code;
            }
        }));
        javax.tools.DiagnosticCollector<JavaFileObject> diagnostics = new javax.tools.DiagnosticCollector<>();
        JavaFileManager files = new ForwardingJavaFileManager<>(compiler.getStandardFileManager(null, null, null)) {
            @Override
            public JavaFileObject getJavaFileForOutput(
                    Location location, String className, JavaFileObject.Kind kind, FileObject sibling) {
                return new SimpleJavaFileObject(URI.create("bytes:///" + className), kind) {
                    @Override
                    public OutputStream openOutputStream() {
                        return new ByteArrayOutputStream();
                    }
                };
            }
        };
        boolean ok = compiler.getTask(null, files, diagnostics, List.of("-proc:none", "-Xlint:all", "-Xmaxwarns", "10000"), null, units)
                .call();
        List<String> found = new ArrayList<>();
        for (javax.tools.Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
            String source = diagnostic.getSource() == null ? "" : diagnostic.getSource().toUri().getPath().substring(1).replace('/', '.');
            if (!ok && diagnostic.getKind() == javax.tools.Diagnostic.Kind.ERROR) {
                throw new AssertionError("emitted code does not compile: " + source + ": " + diagnostic.getMessage(null));
            }
            if (source.startsWith(prefix) && diagnostic.getKind() != javax.tools.Diagnostic.Kind.NOTE) {
                found.add(source + ":" + diagnostic.getLineNumber() + ": " + diagnostic.getMessage(null));
            }
        }
        return found;
    }

    /** Sources by fully qualified class name. */
    static InMemoryJava compile(Map<String, String> sources) {
        return compile(sources, Map.of());
    }

    /** Sources by class name, plus classpath resources by path (as the app's jar would carry them). */
    static InMemoryJava compile(Map<String, String> sources, Map<String, String> resources) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        Map<String, ByteArrayOutputStream> classes = new HashMap<>();
        List<JavaFileObject> units = new ArrayList<>();
        sources.forEach((name, code) -> units.add(new SimpleJavaFileObject(
                URI.create("string:///" + name.replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return code;
            }
        }));
        JavaFileManager files = new ForwardingJavaFileManager<>(compiler.getStandardFileManager(null, null, null)) {
            @Override
            public JavaFileObject getJavaFileForOutput(
                    Location location, String className, JavaFileObject.Kind kind, FileObject sibling) {
                return new SimpleJavaFileObject(URI.create("bytes:///" + className), kind) {
                    @Override
                    public OutputStream openOutputStream() {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        classes.put(className, out);
                        return out;
                    }
                };
            }
        };
        StringWriter errors = new StringWriter();
        boolean ok = compiler.getTask(errors, files, null, List.of("-proc:none"), null, units).call();
        if (!ok) {
            throw new AssertionError("emitted code does not compile:\n" + errors);
        }
        return new InMemoryJava(new ClassLoader(InMemoryJava.class.getClassLoader()) {
            // Child first: a stand-in compiled here wins over a real class of the same name on the test classpath.
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded == null && classes.containsKey(name)) {
                        loaded = findClass(name);
                    }
                    if (loaded == null) {
                        return super.loadClass(name, resolve);
                    }
                    if (resolve) {
                        resolveClass(loaded);
                    }
                    return loaded;
                }
            }

            @Override
            public java.io.InputStream getResourceAsStream(String name) {
                String text = resources.get(name);
                return text != null ? new java.io.ByteArrayInputStream(text.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        : super.getResourceAsStream(name);
            }

            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                ByteArrayOutputStream bytes = classes.get(name);
                if (bytes == null) {
                    throw new ClassNotFoundException(name);
                }
                byte[] code = bytes.toByteArray();
                return defineClass(name, code, 0, code.length);
            }
        }, classes);
    }

    Class<?> type(String name) {
        try {
            return loader.loadClass(name);
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
    }

    /** Calls the static method of that name whose parameters take these arguments. */
    Object call(String type, String method, Object... arguments) {
        for (Method candidate : type(type).getDeclaredMethods()) {
            if (candidate.getName().equals(method) && candidate.getParameterCount() == arguments.length
                    && accepts(candidate, arguments)) {
                candidate.setAccessible(true);
                try {
                    return candidate.invoke(null, arguments);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    if (e.getCause() instanceof RuntimeException runtime) {
                        throw runtime;
                    }
                    throw new AssertionError(e.getCause());
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
            }
        }
        throw new AssertionError("no method " + type + "." + method + "/" + arguments.length);
    }

    private static boolean accepts(Method method, Object[] arguments) {
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < arguments.length; i++) {
            if (arguments[i] != null && !types[i].isPrimitive() && !types[i].isInstance(arguments[i])) {
                return false;
            }
        }
        return true;
    }
}
