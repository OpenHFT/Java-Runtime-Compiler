/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.compiler;

import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.DirectoryStream;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class CompilerUtilsParentlessFileTest {

    @Test
    public void writeTextAcceptsFileNameWithoutParent() throws Exception {
        String name = "compiler-utils-bare-" + System.nanoTime() + ".txt";
        File file = new File(name);
        assertNull("precondition: a bare file name has no parent", file.getParentFile());
        try {
            assertTrue(CompilerUtils.writeText(file, "first"));
            assertEquals("first", new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            assertTrue(CompilerUtils.writeText(file, "second"));
            assertEquals("second", new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            assertFalse(CompilerUtils.writeText(file, "second"));
        } finally {
            file.delete();
        }
    }

    @Test
    public void writeBytesAcceptsFileNameWithoutParent() throws Exception {
        File file = new File("compiler-utils-bare-" + System.nanoTime() + ".bin");
        try {
            assertTrue(CompilerUtils.writeBytes(file, new byte[]{1, 2, 3}));
            assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(file.toPath()));
        } finally {
            file.delete();
        }
    }
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void replacingOutputPreservesCallerBackup() throws IOException {
        Path target = folder.newFile("output").toPath();
        Path sibling = folder.newFile("output.bak").toPath();
        byte[] saved = {9, 8, 7};
        Files.write(sibling, saved);
        assertTrue(CompilerUtils.writeBytes(target.toFile(), new byte[]{1}));
        assertTrue(CompilerUtils.writeBytes(target.toFile(), new byte[]{2}));
        assertFalse(CompilerUtils.writeBytes(target.toFile(), new byte[]{2}));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(target));
        assertArrayEquals(saved, Files.readAllBytes(sibling));
        assertEquals(2, folder.getRoot().list().length);
    }

    @Test
    public void unchangedComparisonsCloseTheirInput() throws IOException {
        Path file = folder.newFile("existing.txt").toPath();
        byte[] data = {2, 3};
        Files.write(file, data);
        for (int i = 0; i < 4; i++)
            assertFalse(CompilerUtils.writeBytes(file.toFile(), data));
        assertReleased(file);
    }

    @Test
    public void writesCloseTheirOutput() throws IOException {
        Path file = folder.getRoot().toPath().resolve("written.txt");
        assertTrue(CompilerUtils.writeBytes(file.toFile(), new byte[]{2, 3}));
        assertReleased(file);
    }

    @Test
    public void failedBackupLeavesOriginalFileUntouched() throws IOException {
        Path target = folder.newFile("keep.txt").toPath();
        byte[] original = {1, 2, 3};
        Files.write(target, original);
        File refusesBackup = new File(target.toString()) {
            @Override
            public boolean renameTo(File backup) {
                return false;
            }
        };
        assertThrows(IllegalStateException.class, () -> CompilerUtils.writeBytes(refusesBackup, new byte[]{4}));
        assertArrayEquals(original, Files.readAllBytes(target));
        assertEquals(1, folder.getRoot().list().length);
    }

    @Test
    public void failedWriteRestoresOriginalAndPreservesCallerBackup() throws IOException {
        Path target = folder.newFile("restore.txt").toPath();
        Path sibling = folder.newFile("restore.txt.bak").toPath();
        Files.write(target, new byte[]{1});
        Files.write(sibling, new byte[]{9});
        File blocked = new File(target.toString()) {
            @Override
            public boolean renameTo(File destination) {
                if (!super.renameTo(destination))
                    return false;
                assertTrue(target.toFile().mkdir());
                return true;
            }
        };
        assertThrows(IllegalStateException.class, () -> CompilerUtils.writeBytes(blocked, new byte[]{2}));
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(target));
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(sibling));
        assertEquals(2, folder.getRoot().list().length);
    }

    @Test
    public void failedRestoreKeepsOriginalBytesInBackup() throws IOException {
        Path target = folder.newFile("recover.txt").toPath();
        Path sibling = folder.newFile("recover.txt.bak").toPath();
        byte[] saved = {9, 8, 7};
        Files.write(sibling, saved);
        AtomicReference<File> retained = new AtomicReference<>();
        byte[] original = {1, 2, 3};
        Files.write(target, original);
        File blockedTarget = new File(target.toString()) {
            @Override
            public boolean renameTo(File destination) {
                if (!super.renameTo(destination))
                    return false;
                retained.set(destination);
                try {
                    // A non-empty directory at the output path prevents both replacement and restoration.
                    Files.createDirectory(target);
                    Files.createFile(target.resolve("occupied"));
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
                return true;
            }
        };
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> CompilerUtils.writeBytes(blockedTarget, new byte[]{4}));
        assertArrayEquals(saved, Files.readAllBytes(sibling));
        assertArrayEquals(original, Files.readAllBytes(retained.get().toPath()));
        assertTrue(failure.getMessage().contains(retained.get().toString()));
        assertTrue(failure.getCause() instanceof IOException);
    }

    private static void assertReleased(Path file) throws IOException {
        Path descriptors = Paths.get("/proc/self/fd");
        if (Files.isDirectory(descriptors)) {
            Path expected = file.toRealPath();
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(descriptors)) {
                for (Path fd : entries) {
                    try {
                        assertNotEquals("descriptor still open for " + file, expected, Files.readSymbolicLink(fd));
                    } catch (NoSuchFileException closed) {
                        // Another thread may have closed this descriptor after it was listed.
                    }
                }
            }
        }
        Path moved = Files.move(file, file.resolveSibling(file.getFileName() + ".moved"));
        Files.delete(moved);
    }
}
