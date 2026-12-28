/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.compiler;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

import static org.junit.Assert.*;

public class CachedCompilerOptionsContractTest {
    private static String classBytes(CachedCompiler compiler, String source) throws IOException {
        try (MyJavaFileManager manager = new MyJavaFileManager(
                CompilerUtils.s_compiler.getStandardFileManager(null, null, null))) {
            byte[] bytes = compiler.compileFromJava("OptionSample", source, manager).get("OptionSample");
            return new String(bytes, StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    public void explicitOptionsReplaceDebugDefaults() throws IOException {
        String source = "public class OptionSample { public int find(int size) { int value = size + 1; return value; } }";
        try (CachedCompiler defaults = new CachedCompiler(null, null);
             CachedCompiler parameters = new CachedCompiler(null, null, Collections.singletonList("-parameters"))) {
            String standard = classBytes(defaults, source);
            String explicit = classBytes(parameters, source);
            assertTrue(standard.contains("LocalVariableTable"));
            assertFalse(explicit.contains("LocalVariableTable"));
            assertTrue(explicit.contains("MethodParameters"));
        }
    }
}
