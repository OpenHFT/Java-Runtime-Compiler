/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.compiler;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class CompilerUtilsParentlessFileTest {

    @Test
    public void writeTextAcceptsFileNameWithoutParent() throws Exception {
        String name = "compiler-utils-bare-" + System.nanoTime() + ".txt";
        File file = new File(name);
        File bak = new File(name + ".bak");
        assertNull("precondition: a bare file name has no parent", file.getParentFile());
        try {
            assertTrue(CompilerUtils.writeText(file, "first"));
            assertEquals("first", new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            // rewriting an existing file goes through the .bak path
            assertTrue(CompilerUtils.writeText(file, "second"));
            assertEquals("second", new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            assertFalse("backup should be removed after a successful write", bak.exists());
            assertFalse(CompilerUtils.writeText(file, "second"));
        } finally {
            file.delete();
            bak.delete();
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

}
