/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.compiler;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.*;
import java.lang.invoke.MethodHandles;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Provides static utility methods for runtime Java compilation, dynamic class loading,
 * and class-path manipulation. Acts as the primary entry point for simple compilation tasks.
 */
public enum CompilerUtils {
    ; // none
    /**
     * Indicates whether the JVM started with debugging enabled.
     */
    public static final boolean DEBUGGING = isDebug();

    /**
     * In-memory singleton compiler reused across calls.
     */
    public static final CachedCompiler CACHED_COMPILER = new CachedCompiler(null, null);

    private static final Logger LOGGER = LoggerFactory.getLogger(CompilerUtils.class);
    private static final Method DEFINE_CLASS_METHOD = resolveClassLoaderDefineClass();
    private static final Method LOOKUP_DEFINE_CLASS = resolveLookupDefineClass();
    private static final Method PRIVATE_LOOKUP_IN = resolvePrivateLookupIn();
    private static final Object STACK_WALKER = resolveStackWalker();
    private static final Method STACK_WALKER_WALK = resolveStackWalkerWalk();
    private static final Method STACK_FRAME_GET_DECLARING_CLASS = resolveStackFrameGetDeclaringClass();
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final String JAVA_CLASS_PATH = "java.class.path";
    static JavaCompiler s_compiler;
    static StandardJavaFileManager s_standardJavaFileManager;

    private static Method resolveClassLoaderDefineClass() {
        try {
            Method m = ClassLoader.class.getDeclaredMethod("defineClass", String.class, byte[].class, int.class, int.class);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method resolveLookupDefineClass() {
        try {
            return MethodHandles.Lookup.class.getMethod("defineClass", byte[].class);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static Method resolvePrivateLookupIn() {
        try {
            return MethodHandles.class.getMethod("privateLookupIn", Class.class, MethodHandles.Lookup.class);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static Object resolveStackWalker() {
        try {
            Class<?> walkerClass = Class.forName("java.lang.StackWalker");
            Class<?> optionClass = Class.forName("java.lang.StackWalker$Option");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object retain = Enum.valueOf((Class) optionClass, "RETAIN_CLASS_REFERENCE");
            Method getInstance = walkerClass.getMethod("getInstance", optionClass);
            return getInstance.invoke(null, retain);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method resolveStackWalkerWalk() {
        if (STACK_WALKER == null) {
            return null;
        }
        try {
            return STACK_WALKER.getClass().getMethod("walk", Function.class);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static Method resolveStackFrameGetDeclaringClass() {
        if (STACK_WALKER == null) {
            return null;
        }
        try {
            return Class.forName("java.lang.StackWalker$StackFrame").getMethod("getDeclaringClass");
        } catch (Throwable ignored) {
            return null;
        }
    }

    static final class BytecodeClassLoader extends ClassLoader {
        BytecodeClassLoader(@Nullable ClassLoader parent) {
            super(parent);
        }

        Class<?> define(@NotNull String className, @NotNull byte[] bytes) {
            return defineClass(className, bytes, 0, bytes.length);
        }
    }

    /**
     * Creates a child {@link ClassLoader} capable of defining compiled bytecode in any package
     * without requiring {@code --add-opens=java.base/java.lang}.
     *
     * @param parent parent class loader to delegate to.
     * @return a new child class loader.
     */
    public static ClassLoader newChildClassLoader(@Nullable ClassLoader parent) {
        return new BytecodeClassLoader(parent);
    }

    static {
        reset();
    }

    private static boolean isDebug() {
        String inputArguments = ManagementFactory.getRuntimeMXBean().getInputArguments().toString();
        return inputArguments.contains("-Xdebug") || inputArguments.contains("-agentlib:jdwp=");
    }

    /**
     * Reinitialises the cached {@link JavaCompiler}. This method is not thread-safe
     * and callers must serialise access if used outside static initialisation.
     *
     * @throws AssertionError if the compiler classes cannot be loaded.
     */
    private static void reset() {
        s_compiler = ToolProvider.getSystemJavaCompiler();
        if (s_compiler == null) {
            try {
                Class<?> javacTool = Class.forName("com.sun.tools.javac.api.JavacTool");
                Method create = javacTool.getMethod("create");
                s_compiler = (JavaCompiler) create.invoke(null);
            } catch (Exception e) {
                throw RuntimeAccessDiagnostics.missingCompiler(e);
            }
        }
    }

    /**
     * Loads a class from a source file found on the class-path or local file system, or from inline source.
     * The shared {@link #CACHED_COMPILER} loads the class into the thread context class loader.
     * An already cached class with the same loader and name is returned even when the resource changes.
     *
     * @param className    expected class name of the outer class.
     * @param resourceName a class-path resource or file name with extension, or, if it starts with
     *                     {@code '='}, the Java source itself (the rest of the string after the {@code '='}).
     * @return the loaded outer class.
     * @throws IOException            if the resource cannot be read.
     * @throws ClassNotFoundException if the compiled class name differs or fails to initialise.
     * @throws IllegalArgumentException if {@code className}, or the name of a class the source
     *                                  produces, is not a valid name as described in the
     *                                  {@linkplain CachedCompiler class documentation}
     */
    public static Class<?> loadFromResource(@NotNull String className, @NotNull String resourceName) throws IOException, ClassNotFoundException {
        return loadFromJava(className, readText(resourceName));
    }

    /**
     * Load a java class from text.
     *
     * @param className expected class name of the outer class.
     * @param javaCode  to compile and load.
     * @return the outer class loaded.
     * @throws ClassNotFoundException the class name didn't match or failed to initialise.
     */
    private static Class<?> loadFromJava(@NotNull String className, @NotNull String javaCode) throws ClassNotFoundException {
        return CACHED_COMPILER.loadFromJava(Thread.currentThread().getContextClassLoader(), className, javaCode);
    }

    /**
     * Adds a directory or jar file to the compilation class-path. This method is not thread-safe
     * and should be called in a single-threaded context.
     * <p>
     * If the path exists, its canonical form is appended to {@code java.class.path} unless it is
     * already present, and the shared compiler is reset in either case.
     *
     * @param dir directory or jar file to add.
     * @return {@code true} if the path exists (whether or not it was already on the class-path),
     * {@code false} if it does not exist, in which case nothing is changed.
     * @throws AssertionError if the compiler cannot be reinitialised.
     */
    public static boolean addClassPath(@NotNull String dir) {
        File file = new File(dir);
        if (file.exists()) {
            String path;
            try {
                path = file.getCanonicalPath();
            } catch (IOException ignored) {
                path = file.getAbsolutePath();
            }
            if (!Arrays.asList(System.getProperty(JAVA_CLASS_PATH).split(File.pathSeparator)).contains(path))
                System.setProperty(JAVA_CLASS_PATH, System.getProperty(JAVA_CLASS_PATH) + File.pathSeparator + path);

        } else {
            return false;
        }
        reset();
        return true;
    }

    /**
     * Normalizes relative paths and rejects traversal attempts beyond the current root.
     *
     * @param path value to sanitize.
     * @return normalized path when safe.
     * @throws IllegalArgumentException if the path attempts to traverse upward ("..").
     */
    static Path sanitizePath(@NotNull Path path) {
        Objects.requireNonNull(path, "path");
        Path normalized = path.normalize();
        if (normalized.isAbsolute()) {
            return normalized;
        }
        if (normalized.getNameCount() > 0 && "..".equals(normalized.getName(0).toString())) {
            throw new IllegalArgumentException("Path traversal attempt: " + path);
        }
        return normalized;
    }

    /**
     * Define a class for byte code.
     *
     * @param className expected to load.
     * @param bytes     of the byte code.
     */
    public static void defineClass(@NotNull String className, @NotNull byte[] bytes) {
        defineClass(Thread.currentThread().getContextClassLoader(), className, bytes);
    }

    /**
     * Defines a class from compiled bytecode using a caller-supplied {@link MethodHandles.Lookup}
     * (Java 9+ {@code Lookup.defineClass}), requiring zero {@code --add-opens} flags.
     *
     * @param lookup lookup whose package matches the class being defined.
     * @param bytes  compiled bytecode for the class.
     * @return the defined class instance.
     */
    public static Class<?> defineClass(@NotNull MethodHandles.Lookup lookup, @NotNull byte[] bytes) {
        Objects.requireNonNull(lookup, "lookup");
        Objects.requireNonNull(bytes, "bytes");
        if (LOOKUP_DEFINE_CLASS == null) {
            throw new UnsupportedOperationException(
                    "MethodHandles.Lookup.defineClass(byte[]) requires Java 9 or higher");
        }
        try {
            return (Class<?>) LOOKUP_DEFINE_CLASS.invoke(lookup, bytes);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new AssertionError(cause);
        }
    }

    /**
     * Defines a class from the supplied bytecode.
     * Uses {@link MethodHandles.Lookup} on Java 9+ when {@code java.base/java.lang} is not opened,
     * falling back to reflective {@code ClassLoader.defineClass} on Java 8 or when opened.
     *
     * @param classLoader class loader to define the class within.
     * @param className   expected binary name.
     * @param bytes       compiled bytecode for the class.
     * @return the defined class instance.
     * @throws AssertionError if {@code defineClass} cannot be invoked.
     */
    public static Class<?> defineClass(@Nullable ClassLoader classLoader, @NotNull String className, @NotNull byte[] bytes) {
        Class<?> defined = tryDefineClassInLoader(classLoader, className, bytes);
        if (defined != null) {
            return defined;
        }
        throw new UnsupportedOperationException(
                "Unable to define " + className + " in " + classLoader
                        + " without --add-opens=java.base/java.lang=ALL-UNNAMED; "
                        + "use CompilerUtils.defineClass(MethodHandles.Lookup, byte[]), "
                        + "CompilerUtils.newChildClassLoader(ClassLoader), or CachedCompiler.loadFromJava(...)");
    }

    @Nullable
    static Class<?> tryDefineClassInLoader(@Nullable ClassLoader classLoader, @NotNull String className, @NotNull byte[] bytes) {
        if (classLoader instanceof BytecodeClassLoader) {
            return ((BytecodeClassLoader) classLoader).define(className, bytes);
        }
        if (DEFINE_CLASS_METHOD != null) {
            try {
                return (Class<?>) DEFINE_CLASS_METHOD.invoke(classLoader, className, bytes, 0, bytes.length);
            } catch (IllegalAccessException e) {
                throw new AssertionError(e);
            } catch (InvocationTargetException e) {
                //noinspection ThrowInsideCatchBlockWhichIgnoresCaughtException
                throw new AssertionError(e.getCause());
            }
        }
        return tryDefineWithLookup(classLoader, className, bytes);
    }

    @Nullable
    private static Class<?> tryDefineWithLookup(@Nullable ClassLoader classLoader, @NotNull String className, @NotNull byte[] bytes) {
        if (LOOKUP_DEFINE_CLASS == null) {
            return null;
        }
        ClassLoader targetLoader = classLoader != null ? classLoader : ClassLoader.getSystemClassLoader();
        String pkg = packageNameOf(className);
        if (targetLoader == CompilerUtils.class.getClassLoader()
                && pkg.equals(packageNameOf(CompilerUtils.class.getName()))) {
            return defineClass(MethodHandles.lookup(), bytes);
        }
        if (PRIVATE_LOOKUP_IN == null) {
            return null;
        }
        Class<?> anchor = findSamePackageAnchor(targetLoader, pkg);
        if (anchor == null) {
            return null;
        }
        try {
            MethodHandles.Lookup targetLookup = (MethodHandles.Lookup) PRIVATE_LOOKUP_IN.invoke(
                    null, anchor, MethodHandles.lookup());
            return defineClass(targetLookup, bytes);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    private static Class<?> findSamePackageAnchor(@NotNull ClassLoader targetLoader, @NotNull String pkg) {
        if (STACK_WALKER != null && STACK_WALKER_WALK != null && STACK_FRAME_GET_DECLARING_CLASS != null) {
            try {
                Function<Stream<?>, Class<?>> finder = stream -> stream
                        .map(frame -> {
                            try {
                                return (Class<?>) STACK_FRAME_GET_DECLARING_CLASS.invoke(frame);
                            } catch (Throwable ignored) {
                                return null;
                            }
                        })
                        .filter(c -> c != null && c.getClassLoader() == targetLoader
                                && pkg.equals(packageNameOf(c.getName())))
                        .findFirst()
                        .orElse(null);
                Class<?> fromStack = (Class<?>) STACK_WALKER_WALK.invoke(STACK_WALKER, finder);
                if (fromStack != null) {
                    return fromStack;
                }
            } catch (Throwable ignored) {
                // Fall through to package-info probe
            }
        }
        if (!pkg.isEmpty()) {
            try {
                Class<?> pkgInfo = Class.forName(pkg + ".package-info", false, targetLoader);
                if (pkgInfo.getClassLoader() == targetLoader) {
                    return pkgInfo;
                }
            } catch (Throwable ignored) {
                // No package-info anchor available
            }
        }
        return null;
    }

    private static String packageNameOf(@NotNull String binaryClassName) {
        int idx = binaryClassName.lastIndexOf('.');
        return idx < 0 ? "" : binaryClassName.substring(0, idx);
    }

    /**
     * Reads the supplied resource as UTF-8 text. Thread-safe.
     *
     * @param resourceName resource path or inline text prefixed with '='.
     * @return the text contents of the resource.
     * @throws IOException if an I/O error occurs while reading.
     */
    private static String readText(@NotNull String resourceName) throws IOException {
        if (resourceName.startsWith("="))
            return resourceName.substring(1);
        StringWriter sw = new StringWriter();
        Reader isr = new InputStreamReader(getInputStream(resourceName), UTF_8);
        try {
            char[] chars = new char[8 * 1024];
            int len;
            while ((len = isr.read(chars)) > 0)
                sw.write(chars, 0, len);
        } finally {
            close(isr);
        }
        return sw.toString();
    }

    @NotNull
    private static String decodeUTF8(@NotNull byte[] bytes) {
        try {
            return new String(bytes, UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    @Nullable
    @SuppressWarnings("ReturnOfNull")
    private static byte[] readBytes(@NotNull File file) {
        if (!file.exists()) return null;
        long len = file.length();
        if (len > Runtime.getRuntime().totalMemory() / 10)
            throw new IllegalStateException("Attempted to read large file " + file + " was " + len + " bytes.");
        byte[] bytes = new byte[(int) len];
        try (DataInputStream dis = new DataInputStream(new FileInputStream(file))) {
            dis.readFully(bytes);
        } catch (IOException e) {
            LOGGER.warn("Unable to read {}", file, e);
            throw new IllegalStateException("Unable to read file " + file, e);
        }

        return bytes;
    }

    private static void close(@Nullable Closeable closeable) {
        if (closeable != null)
            try {
                closeable.close();
            } catch (IOException e) {
                LOGGER.trace("Failed to close {}", closeable, e);
            }
    }

    /**
     * Writes the provided text to the target file using UTF-8.
     * Not thread-safe and may create or overwrite the file.
     *
     * @param file destination file.
     * @param text text to write.
     * @return {@code true} if the contents changed.
     * @throws IllegalStateException if the file cannot be written or its existing contents are too
     *                               large to compare, as described by {@link #writeBytes(File, byte[])}.
     */
    public static boolean writeText(@NotNull File file, @NotNull String text) {
        return writeBytes(file, encodeUTF8(text));
    }

    /**
     * Encodes the given text as UTF-8 bytes.
     *
     * @param text value to encode.
     * @return UTF-8 encoded representation.
     * @throws AssertionError if the JVM does not support UTF-8.
     */
    @NotNull
    private static byte[] encodeUTF8(@NotNull String text) {
        try {
            return text.getBytes(UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Writes the given bytes to the specified file. Not thread-safe.
     * <p>
     * If the file already exists, it is read back in full and compared with {@code bytes}, so an unchanged
     * file is not rewritten. If the existing file is too large to read back relative to the
     * committed heap, the comparison fails before any replacement bytes are written.
     * <p>
     * When replacing an existing file, keeps its original contents in a temporary
     * directory alongside the output. If restoration fails, the exception gives
     * the path to the retained original. A caller's sibling backup is preserved.
     *
     * @param file  destination file.
     * @param bytes bytes to write.
     * @return {@code true} if the file contents were updated.
     * @throws IllegalStateException if the parent directory cannot be created, the write fails, or the
     *                               existing file is too large to read back as described above.
     */
    public static boolean writeBytes(@NotNull File file, @NotNull byte[] bytes) {
        File parentDir = file.getAbsoluteFile().getParentFile();
        if (!parentDir.isDirectory() && !parentDir.mkdirs())
            throw new IllegalStateException("Unable to create directory " + parentDir);
        // only write to disk if it has changed.
        File bak = null;
        if (file.exists()) {
            byte[] bytes2 = readBytes(file);
            if (Arrays.equals(bytes, bytes2))
                return false;
            bak = backUp(file, parentDir);
        }

        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(bytes);
        } catch (IOException e) {
            LOGGER.warn("Unable to write {} as {}", file, decodeUTF8(bytes), e);
            file.delete();
            if (bak != null) {
                if (!bak.renameTo(file))
                    throw new IllegalStateException("Unable to restore " + file + ". Original retained at " + bak, e);
                deleteBackupPath(bak.getParentFile());
            }
            throw new IllegalStateException("Unable to write " + file, e);
        }
        if (bak != null) {
            deleteBackupPath(bak);
            deleteBackupPath(bak.getParentFile());
        }
        return true;
    }

    private static File backUp(File file, File parentDir) {
        final File directory;
        try {
            directory = Files.createTempDirectory(parentDir.toPath(), ".compiler-").toFile();
        } catch (IOException e) {
            throw new IllegalStateException("Unable to reserve a backup for " + file, e);
        }
        File original = new File(directory, "original");
        if (!file.renameTo(original)) {
            deleteBackupPath(directory);
            throw new IllegalStateException("Unable to back up " + file + " to " + original);
        }
        return original;
    }

    private static void deleteBackupPath(File path) {
        if (!path.delete())
            LOGGER.debug("Unable to delete backup path {}", path);
    }

    /**
     * Opens the named resource as an {@link InputStream}. Thread-safe.
     *
     * @param filename name of a class-path resource or file; a leading '=' denotes inline text.
     * @return stream for the resource.
     * @throws FileNotFoundException if no file or resource exists.
     */
    @NotNull
    private static InputStream getInputStream(@NotNull String filename) throws FileNotFoundException {
        if (filename.isEmpty()) throw new IllegalArgumentException("The file name cannot be empty.");
        if (filename.charAt(0) == '=') return new ByteArrayInputStream(encodeUTF8(filename.substring(1)));
        ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
        InputStream is = contextClassLoader.getResourceAsStream(filename);
        if (is != null) return is;
        InputStream is2 = contextClassLoader.getResourceAsStream('/' + filename);
        if (is2 != null) return is2;
        return new FileInputStream(filename);
    }
}
