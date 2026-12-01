/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.compiler;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import javax.tools.JavaCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * Pins the documented contract of {@link CompilerUtils#writeBytes(File, byte[])},
 * {@link CompilerUtils#writeText(File, String)} and {@link CompilerUtils#addClassPath(String)}.
 */
public class CompilerUtilsWriteAndClassPathContractTest {

    private static final String JAVA_CLASS_PATH = "java.class.path";

    /**
     * Creates a sparse file whose length exceeds a tenth of the current heap, without using that much disk.
     */
    private static File largeExistingFile(Path dir) throws IOException {
        File file = dir.resolve("large.bin").toFile();
        long length = Runtime.getRuntime().maxMemory() / 10 + 1;
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(length);
        }
        assertTrue(file.length() > Runtime.getRuntime().totalMemory() / 10);
        return file;
    }

    @Test
    public void writeBytesOverLargeExistingFileThrowsBecauseItIsReadBack() throws Exception {
        Path dir = Files.createTempDirectory("compiler-utils-large-bytes");
        File file = largeExistingFile(dir);
        long before = file.length();
        try {
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> CompilerUtils.writeBytes(file, new byte[10]));
            assertTrue(ex.getMessage(), ex.getMessage().contains("Attempted to read large file"));
            assertEquals("existing file is left unchanged", before, file.length());
        } finally {
            Files.deleteIfExists(file.toPath());
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void writeTextOverLargeExistingFileThrowsBecauseItIsReadBack() throws Exception {
        Path dir = Files.createTempDirectory("compiler-utils-large-text");
        File file = largeExistingFile(dir);
        try {
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> CompilerUtils.writeText(file, "small"));
            assertTrue(ex.getMessage(), ex.getMessage().contains("Attempted to read large file"));
        } finally {
            Files.deleteIfExists(file.toPath());
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void addClassPathReturnsTrueWithoutAppendingWhenAlreadyPresent() throws Exception {
        Path dir = Files.createTempDirectory("compiler-utils-cp-dup");
        String original = System.getProperty(JAVA_CLASS_PATH);
        JavaCompiler previousCompiler = CompilerUtils.s_compiler;
        try {
            String canonical = dir.toFile().getCanonicalPath();
            assertTrue(CompilerUtils.addClassPath(dir.toString()));
            String afterFirst = System.getProperty(JAVA_CLASS_PATH);
            assertEquals(1, count(afterFirst, canonical));

            assertTrue("already present still returns true", CompilerUtils.addClassPath(dir.toString()));
            assertEquals("class path is not appended again", afterFirst, System.getProperty(JAVA_CLASS_PATH));
        } finally {
            System.setProperty(JAVA_CLASS_PATH, original);
            CompilerUtils.s_compiler = previousCompiler;
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void addClassPathAcceptsRegularFile() throws Exception {
        Path dir = Files.createTempDirectory("compiler-utils-cp-file");
        Path jar = Files.createFile(dir.resolve("lib.jar"));
        String original = System.getProperty(JAVA_CLASS_PATH);
        JavaCompiler previousCompiler = CompilerUtils.s_compiler;
        try {
            assertTrue("an existing regular file is accepted", CompilerUtils.addClassPath(jar.toString()));
            assertEquals(1, count(System.getProperty(JAVA_CLASS_PATH), jar.toFile().getCanonicalPath()));
        } finally {
            System.setProperty(JAVA_CLASS_PATH, original);
            CompilerUtils.s_compiler = previousCompiler;
            Files.deleteIfExists(jar);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void addClassPathReturnsFalseForMissingPathAndLeavesClassPath() {
        String original = System.getProperty(JAVA_CLASS_PATH);
        File missing = new File("missing-" + System.nanoTime());
        assertFalse(missing.exists());
        assertFalse(CompilerUtils.addClassPath(missing.getPath()));
        assertEquals(original, System.getProperty(JAVA_CLASS_PATH));
    }

    private static int count(String classPath, String entry) {
        List<String> entries = Arrays.asList(classPath.split(File.pathSeparator));
        int n = 0;
        for (String e : entries)
            if (e.equals(entry))
                n++;
        return n;
    }
}
