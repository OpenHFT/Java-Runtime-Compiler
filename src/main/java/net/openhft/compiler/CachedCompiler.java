/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.compiler;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticListener;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import java.io.*;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static net.openhft.compiler.CompilerUtils.*;

/**
 * Manages in-memory compilation with an optional cache. When directories are
 * supplied to the constructors, source and class files are also written to
 * disk to aid debugging. Call {@link #close()} once finished and use
 * {@link #updateFileManagerForClassLoader(ClassLoader, java.util.function.Consumer)}
 * to tune a specific loader.
 * <p>
 * <b>Class names.</b> Because class names are turned into file paths, they are checked before
 * compiling: a name must be one or more dot-separated segments, each made of ASCII letters,
 * digits, {@code _} and {@code $}, optionally joined by single hyphens.
 * The name check allows compilation units named {@code package-info} or {@code module-info}.
 * <ul>
 *     <li>names with non-ASCII letters, such as an accented {@code e} or a Greek letter, are rejected with
 *     {@code IllegalArgumentException} even though javac accepts them.</li>
 *     <li>a name such as {@code a-b} passes validation. Loading it still requires the compiler
 *     or loader to supply a class with that exact binary name.</li>
 *     <li>a valid name whose package or class does not match the source, for example
 *     {@code a.b.C} for a source declaring {@code package x;}, compiles but fails with
 *     {@code ClassNotFoundException} naming {@code className}.</li>
 * </ul>
 * The same check is applied to every class produced by the compilation.
 * <p>
 * Classes loaded by {@code loadFromJava} are cached per instance, keyed on the
 * pair (class loader, class name). The source text is not part of the key: once
 * a class name has been loaded into a class loader, later calls with the same
 * loader and name return the same {@code Class} without reading or compiling
 * the new source, and report no diagnostic even if that source differs or does
 * not compile. A class loader cannot define the same name twice, so to load
 * changed source use a fresh {@link ClassLoader}. In-memory source units
 * are retained by name on the compiler instance. Compiling another type can define
 * a retained class in the new loader before its replacement source is supplied.
 * Use a fresh compiler and loader for independent versions of in-memory source.
 */
public class CachedCompiler implements Closeable {
    /**
     * Logger for compilation activity.
     */
    private static final Logger LOG = LoggerFactory.getLogger(CachedCompiler.class);
    /**
     * Writer used when no alternative is supplied.
     */
    private static final PrintWriter DEFAULT_WRITER = createDefaultWriter();
    /**
     * Default compiler flags including debug symbols.
     */
    private static final List<String> DEFAULT_OPTIONS = Arrays.asList("-g", "-nowarn");
    private static final Pattern CLASS_NAME_PATTERN = Pattern.compile("[\\p{Alnum}_$.\\-]+");
    private static final Pattern CLASS_NAME_SEGMENT_PATTERN = Pattern.compile("[\\p{Alnum}_$]+(?:-[\\p{Alnum}_$]+)*");
    static final int MAX_ERROR_DIAGNOSTICS = 20;
    static final int MAX_ERROR_MESSAGE_LENGTH = 4096;

    private final Map<ClassLoader, Map<String, Class<?>>> loadedClassesMap = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<ClassLoader, MyJavaFileManager> fileManagerMap = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<ClassLoader, ClassLoader> childClassLoaderMap = Collections.synchronizedMap(new WeakHashMap<>());
    /**
     * Optional testing hook to replace the file manager implementation.
     * <p>
     * This field remains {@code public} to preserve binary compatibility with callers that
     * accessed it directly in previous releases. Prefer {@link #setFileManagerOverride(Function)}
     * for source-compatible code.
     */
    @SuppressWarnings("WeakerAccess")
    public volatile Function<StandardJavaFileManager, MyJavaFileManager> fileManagerOverride;

    @Nullable
    private final File sourceDir;
    @Nullable
    private final File classDir;
    @NotNull
    private final List<String> options;

    private final ConcurrentMap<String, JavaFileObject> javaFileObjects = new ConcurrentHashMap<>();

    /**
     * Create a compiler that optionally writes sources and classes to the given
     * directories. When {@code sourceDir} or {@code classDir} is not null, the
     * corresponding files are written for debugging purposes.
     */
    public CachedCompiler(@Nullable File sourceDir, @Nullable File classDir) {
        this(sourceDir, classDir, DEFAULT_OPTIONS);
    }

    /**
     * Create a compiler with explicit compiler options. Directories behave as in
     * {@link #CachedCompiler(File, File)} and allow inspection of generated
     * output.
     *
     * @param sourceDir where sources are dumped when not null
     * @param classDir  where class files are dumped when not null
     * @param options   complete compiler option list, replacing the default {@code -g -nowarn};
     *                  include {@code -g} explicitly to retain local-variable debug information
     */
    public CachedCompiler(@Nullable File sourceDir,
                          @Nullable File classDir,
                          @NotNull List<String> options) {
        this.sourceDir = sourceDir;
        this.classDir = classDir;
        this.options = Collections.unmodifiableList(new ArrayList<>(options));
    }

    /**
     * Attempts to close every retained file manager. Later failures are suppressed on the first.
     * An initial IOException is wrapped in AssertionError. Runtime exceptions and errors propagate.
     * Finish compilation before closing this compiler and discard it afterwards.
     * Repeated calls attempt to close the retained managers again.
     */
    public void close() {
        List<MyJavaFileManager> managers;
        synchronized (fileManagerMap) {
            managers = new ArrayList<>(fileManagerMap.values());
        }
        Throwable first = null;
        for (MyJavaFileManager manager : managers) {
            try {
                manager.close();
            } catch (IOException | RuntimeException | Error failure) {
                if (first == null)
                    first = failure;
                else if (first != failure)
                    first.addSuppressed(failure);
            }
        }
        if (first instanceof Error)
            throw (Error) first;
        if (first instanceof RuntimeException)
            throw (RuntimeException) first;
        if (first != null)
            throw new AssertionError(first);
    }

    /**
     * Compile the supplied source and load the class using the class loader
     * that loaded this compiler's class ({@code getClass().getClassLoader()}),
     * not the caller's class loader. Loaded classes are cached against that
     * loader and {@code className}; see
     * {@link #loadFromJava(ClassLoader, String, String, PrintWriter)} for how
     * the cache treats changed source.
     *
     * @param className expected binary name of the class
     * @param javaCode  source code to compile
     * @return the loaded class instance
     * @throws ClassNotFoundException if the compiled class cannot be defined
     * @throws IllegalArgumentException if {@code className}, or the name of a class the source
     *                                  produces, is not a valid name as described in the
     *                                  {@linkplain CachedCompiler class documentation}
     */
    public Class<?> loadFromJava(@NotNull String className, @NotNull String javaCode) throws ClassNotFoundException {
        validateClassName(className);
        return loadFromJava(getClass().getClassLoader(), className, javaCode, DEFAULT_WRITER);
    }

    /**
     * Compile the source and load the class using a custom {@link DiagnosticListener}.
     *
     * @param className          expected binary name of the class
     * @param javaCode           source code to compile
     * @param diagnosticListener listener receiving compiler diagnostics, or {@code null} to log errors to stderr
     * @return the loaded class instance
     * @throws ClassNotFoundException if the compiled class cannot be defined
     */
    public Class<?> loadFromJava(@NotNull String className,
                                 @NotNull String javaCode,
                                 @Nullable DiagnosticListener<? super JavaFileObject> diagnosticListener) throws ClassNotFoundException {
        validateClassName(className);
        return loadFromJava(getClass().getClassLoader(), className, javaCode, DEFAULT_WRITER, diagnosticListener);
    }

    /**
     * Compile the source using the supplied class loader. Loaded classes are
     * cached against {@code classLoader} and {@code className}; see
     * {@link #loadFromJava(ClassLoader, String, String, PrintWriter)} for how
     * the cache treats changed source.
     *
     * @param classLoader loader to define the class with
     * @param className   expected binary name
     * @param javaCode    source code to compile
     * @return the loaded class instance
     * @throws ClassNotFoundException if definition fails
     * @throws IllegalArgumentException if {@code className}, or the name of a class the source
     *                                  produces, is not a valid name as described in the
     *                                  {@linkplain CachedCompiler class documentation}
     */
    public Class<?> loadFromJava(@NotNull ClassLoader classLoader,
                                 @NotNull String className,
                                 @NotNull String javaCode) throws ClassNotFoundException {
        validateClassName(className);
        return loadFromJava(classLoader, className, javaCode, DEFAULT_WRITER);
    }

    /**
     * Compile the source and define the resulting classes using a caller-supplied
     * {@link MethodHandles.Lookup} without requiring {@code --add-opens=java.base/java.lang}.
     *
     * @param lookup    lookup in the target package for class definition
     * @param className expected binary name
     * @param javaCode  source code to compile
     * @return the loaded class instance
     * @throws ClassNotFoundException if compilation or definition fails
     */
    public Class<?> loadFromJava(@NotNull MethodHandles.Lookup lookup,
                                 @NotNull String className,
                                 @NotNull String javaCode) throws ClassNotFoundException {
        Objects.requireNonNull(lookup, "lookup");
        validateClassName(className);
        ClassLoader classLoader = lookup.lookupClass().getClassLoader();
        Class<?> clazz = null;
        Map<String, Class<?>> loadedClasses;
        synchronized (loadedClassesMap) {
            loadedClasses = loadedClassesMap.get(classLoader);
            if (loadedClasses == null)
                loadedClassesMap.put(classLoader, loadedClasses = new LinkedHashMap<>());
            else
                clazz = loadedClasses.get(className);
        }
        if (clazz != null)
            return clazz;

        MyJavaFileManager fileManager = getOrCreateFileManager(classLoader);
        final Map<String, byte[]> compiled = compileFromJava(className, javaCode, DEFAULT_WRITER, fileManager);
        for (Map.Entry<String, byte[]> entry : compiled.entrySet()) {
            String className2 = entry.getKey();
            validateClassName(className2);
            synchronized (className2.intern()) {
                synchronized (loadedClassesMap) {
                    if (loadedClasses.containsKey(className2))
                        continue;
                }
                Class<?> clazz2 = CompilerUtils.defineClass(lookup, entry.getValue());
                synchronized (loadedClassesMap) {
                    loadedClasses.put(className2, clazz2);
                }
            }
        }
        synchronized (loadedClassesMap) {
            clazz = loadedClasses.get(className);
            if (clazz == null) {
                clazz = classLoader.loadClass(className);
                loadedClasses.put(className, clazz);
            }
        }
        return clazz;
    }

    private MyJavaFileManager getOrCreateFileManager(@NotNull ClassLoader classLoader) {
        synchronized (fileManagerMap) {
            MyJavaFileManager fileManager = fileManagerMap.get(classLoader);
            if (fileManager == null) {
                StandardJavaFileManager standardJavaFileManager = s_compiler.getStandardFileManager(null, null, null);
                fileManager = getFileManager(standardJavaFileManager);
                fileManagerMap.put(classLoader, fileManager);
            }
            return fileManager;
        }
    }

    /**
     * Compile source code into byte arrays using the provided file manager.
     * Results are cached and reused on subsequent calls when compilation
     * succeeds.
     *
     * @param className   name of the primary class
     * @param javaCode    source to compile
     * @param fileManager manager responsible for storing the compiled output
     * @return map of class names to compiled bytecode
     */
    @NotNull
    Map<String, byte[]> compileFromJava(@NotNull String className,
                                        @NotNull String javaCode,
                                        MyJavaFileManager fileManager) {
        validateClassName(className);
        return compileFromJava(className, javaCode, DEFAULT_WRITER, fileManager);
    }

    /**
     * Compile source using the given writer and file manager. The resulting
     * byte arrays are cached for the life of this compiler instance.
     *
     * @param className   name of the primary class
     * @param javaCode    source to compile
     * @param writer      destination for diagnostic output
     * @param fileManager file manager used to collect compiled classes
     * @return map of class names to compiled bytecode
     */
    @NotNull
    Map<String, byte[]> compileFromJava(@NotNull String className,
                                        @NotNull String javaCode,
                                        final @NotNull PrintWriter writer,
                                        MyJavaFileManager fileManager) {
        DiagnosticListener<JavaFileObject> listener = diagnostic -> {
            if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                writer.println(diagnostic);
            }
        };
        return compileFromJava(className, javaCode, writer, listener, fileManager);
    }

    @NotNull
    Map<String, byte[]> compileFromJava(@NotNull String className,
                                        @NotNull String javaCode,
                                        final @NotNull PrintWriter writer,
                                        final @NotNull DiagnosticListener<? super JavaFileObject> diagnosticListener,
                                        MyJavaFileManager fileManager) {
        validateClassName(className);
        Iterable<? extends JavaFileObject> compilationUnits;
        if (sourceDir != null) {
            String filename = className.replaceAll("\\.", '\\' + File.separator) + ".java";
            File file = safeResolve(sourceDir, filename);
            writeText(file, javaCode);
            if (s_standardJavaFileManager == null)
                s_standardJavaFileManager = s_compiler.getStandardFileManager(null, null, null);
            compilationUnits = s_standardJavaFileManager.getJavaFileObjects(file);

        } else {
            javaFileObjects.put(className, new JavaSourceFromString(className, javaCode));
            compilationUnits = new ArrayList<>(javaFileObjects.values()); // To prevent CME from compiler code
        }
        // reuse the same file manager to allow caching of jar files
        boolean ok = s_compiler.getTask(writer, fileManager, diagnosticListener, options, null, compilationUnits).call();

        if (!ok) {
            // compilation error, so we want to exclude this file from future compilation passes
            if (sourceDir == null)
                javaFileObjects.remove(className);

            // nothing to return due to compiler error
            return Collections.emptyMap();
        } else {
            Map<String, byte[]> result = fileManager.getAllBuffers();

            return result;
        }
    }


    /**
     * Compile and load using a specific class loader and writer. The loaded
     * class is cached against {@code classLoader} and {@code className}.
     * <p>
     * The source is not part of the cache key. If this compiler has already
     * loaded {@code className} into {@code classLoader}, the cached
     * {@code Class} is returned and {@code javaCode} is neither read nor
     * compiled, so a changed or invalid source is silently ignored and nothing
     * is written to {@code writer}. To load a different version of an in-memory
     * source unit under the same name, use a fresh compiler and class loader.
     *
     * @param classLoader loader to define the class with
     * @param className   expected binary name
     * @param javaCode    source code to compile
     * @param writer      destination for diagnostic messages, may be null
     * @return the loaded class instance
     * @throws ClassNotFoundException if definition fails
     * @throws IllegalArgumentException if {@code className}, or the name of a class the source
     *                                  produces, is not a valid name as described in the
     *                                  {@linkplain CachedCompiler class documentation}
     */
    public Class<?> loadFromJava(@NotNull ClassLoader classLoader,
                                 @NotNull String className,
                                 @NotNull String javaCode,
                                 @Nullable PrintWriter writer) throws ClassNotFoundException {
        return loadFromJava(classLoader, className, javaCode, writer, null);
    }

    /**
     * Compile and load using a specific class loader, writer, and optional diagnostic listener.
     * On compilation failure the thrown {@link ClassNotFoundException} includes a bounded summary
     * of the reported error diagnostics.
     */
    public Class<?> loadFromJava(@NotNull ClassLoader classLoader,
                                 @NotNull String className,
                                 @NotNull String javaCode,
                                 @Nullable PrintWriter writer,
                                 @Nullable DiagnosticListener<? super JavaFileObject> diagnosticListener) throws ClassNotFoundException {
        Class<?> clazz = null;
        Map<String, Class<?>> loadedClasses;
        synchronized (loadedClassesMap) {
            loadedClasses = loadedClassesMap.get(classLoader);
            if (loadedClasses == null)
                loadedClassesMap.put(classLoader, loadedClasses = new LinkedHashMap<>());
            else
                clazz = loadedClasses.get(className);
        }
        PrintWriter printWriter = writer == null ? DEFAULT_WRITER : writer;
        if (clazz != null)
            return clazz;

        final DiagnosticListener<? super JavaFileObject> effectiveListener = diagnosticListener != null
                ? diagnosticListener
                : diagnostic -> {
                    if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                        printWriter.println(diagnostic);
                    }
                };
        List<Diagnostic<?>> errorDiagnostics = Collections.synchronizedList(new ArrayList<>());
        DiagnosticListener<JavaFileObject> wrappingListener = diagnostic -> {
            if (diagnostic.getKind() == Diagnostic.Kind.ERROR && errorDiagnostics.size() < MAX_ERROR_DIAGNOSTICS) {
                errorDiagnostics.add(diagnostic);
            }
            effectiveListener.report(diagnostic);
        };

        MyJavaFileManager fileManager = getOrCreateFileManager(classLoader);
        final Map<String, byte[]> compiled = compileFromJava(className, javaCode, printWriter, wrappingListener, fileManager);
        ClassLoader definingLoader = classLoader;
        for (Map.Entry<String, byte[]> entry : compiled.entrySet()) {
            String className2 = entry.getKey();
            validateClassName(className2);
            synchronized (loadedClassesMap) {
                if (loadedClasses.containsKey(className2))
                    continue;
            }
            byte[] bytes = entry.getValue();
            if (classDir != null) {
                String filename = className2.replaceAll("\\.", '\\' + File.separator) + ".class";
                boolean changed = writeBytes(safeResolve(classDir, filename), bytes);
                if (changed) {
                    LOG.info("Updated {} in {}", className2, classDir);
                }
            }

            synchronized (className2.intern()) { // To prevent duplicate class definition error
                synchronized (loadedClassesMap) {
                    if (loadedClasses.containsKey(className2))
                        continue;
                }

                Class<?> clazz2 = CompilerUtils.tryDefineClassInLoader(definingLoader, className2, bytes);
                if (clazz2 == null) {
                    synchronized (childClassLoaderMap) {
                        ClassLoader child = childClassLoaderMap.get(classLoader);
                        if (child == null) {
                            child = CompilerUtils.newChildClassLoader(classLoader);
                            childClassLoaderMap.put(classLoader, child);
                        }
                        definingLoader = child;
                    }
                    clazz2 = CompilerUtils.defineClass(definingLoader, className2, bytes);
                }
                synchronized (loadedClassesMap) {
                    loadedClasses.put(className2, clazz2);
                }
            }
        }
        synchronized (loadedClassesMap) {
            clazz = loadedClasses.get(className);
            if (clazz == null) {
                try {
                    clazz = definingLoader.loadClass(className);
                } catch (ClassNotFoundException e) {
                    if (errorDiagnostics.isEmpty()) {
                        throw e;
                    }
                    String details = errorDiagnostics.stream()
                            .map(Diagnostic::toString)
                            .collect(Collectors.joining("\n"));
                    String message = "Failed to load class " + className + "\nCompilation errors:\n" + details;
                    if (message.length() > MAX_ERROR_MESSAGE_LENGTH) {
                        String suffix = "\n... (truncated)";
                        message = message.substring(0, MAX_ERROR_MESSAGE_LENGTH - suffix.length()) + suffix;
                    }
                    throw new ClassNotFoundException(message, e);
                }
                loadedClasses.put(className, clazz);
            }
        }
        return clazz;
    }

    /**
     * Update the file manager for a specific class loader. This is mainly a
     * testing utility and is ignored when no manager exists for the loader.
     *
     * @param classLoader       the class loader to update
     * @param updateFileManager function applying the update
     */
    public void updateFileManagerForClassLoader(ClassLoader classLoader, Consumer<MyJavaFileManager> updateFileManager) {
        MyJavaFileManager fileManager = fileManagerMap.get(classLoader);
        if (fileManager != null) {
            updateFileManager.accept(fileManager);
        }
    }

    public void setFileManagerOverride(Function<StandardJavaFileManager, MyJavaFileManager> fileManagerOverride) {
        this.fileManagerOverride = fileManagerOverride;
    }

    private @NotNull MyJavaFileManager getFileManager(StandardJavaFileManager fm) {
        return fileManagerOverride != null
                ? fileManagerOverride.apply(fm)
                : new MyJavaFileManager(fm);
    }

    private static void validateClassName(String className) {
        Objects.requireNonNull(className, "className");
        if (!CLASS_NAME_PATTERN.matcher(className).matches()) {
            throw new IllegalArgumentException("Invalid class name: " + className);
        }
        for (String segment : className.split("\\.", -1)) {
            if (!CLASS_NAME_SEGMENT_PATTERN.matcher(segment).matches()) {
                throw new IllegalArgumentException("Invalid class name: " + className);
            }
        }
    }

    static File safeResolve(File root, String relativePath) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(relativePath, "relativePath");
        Path base = root.toPath().toAbsolutePath().normalize();
        Path candidate = base.resolve(relativePath).normalize();
        if (!candidate.startsWith(base)) {
            throw new IllegalArgumentException("Attempted path traversal for " + relativePath);
        }
        return candidate.toFile();
    }

    private static PrintWriter createDefaultWriter() {
        OutputStreamWriter writer = new OutputStreamWriter(System.err, StandardCharsets.UTF_8);
        return new PrintWriter(writer, true) {
            @Override
            public void close() {
                flush(); // never close System.err
            }
        };
    }
}
