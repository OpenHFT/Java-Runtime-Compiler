/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.compiler;

import org.junit.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Scanner;

import static org.junit.Assert.*;

/**
 * Pins the documented class name rule: dot-separated segments of ASCII letters, digits, {@code _} and {@code $},
 * optionally joined by {@code -}. It is stricter than the Java identifier rules for non-ASCII letters and looser for
 * hyphens.
 */
public class CachedCompilerClassNameTest {

    private static void assertRejectedBeforeCompiling(String className) throws Exception {
        try (CachedCompiler compiler = new CachedCompiler(null, null);
             URLClassLoader loader = new URLClassLoader(new URL[0], CachedCompilerClassNameTest.class.getClassLoader())) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> compiler.loadFromJava(loader, className, "public class " + className + " {}"));
            assertEquals("Invalid class name: " + className, e.getMessage());
        }
    }

    @Test
    public void nonAsciiJavaIdentifiersAreRejected() throws Exception {
        assertRejectedBeforeCompiling("Caf\u00e9");
        assertRejectedBeforeCompiling("\u0394elta");
        assertRejectedBeforeCompiling("pkg.Caf\u00e9");
    }

    @Test
    public void hyphenatedNamePassesTheCheckAndIsRejectedByJavac() throws Exception {
        StringWriter diagnostics = new StringWriter();
        try (CachedCompiler compiler = new CachedCompiler(null, null);
             URLClassLoader loader = new URLClassLoader(new URL[0], CachedCompilerClassNameTest.class.getClassLoader())) {
            assertThrows(ClassNotFoundException.class,
                    () -> compiler.loadFromJava(loader, "a-b", "public class Ab {}",
                            new PrintWriter(diagnostics)));
        }
        assertTrue(diagnostics.toString(), diagnostics.toString().contains("Ab"));
    }

    @Test
    public void packageMismatchIsAClassNotFoundException() throws Exception {
        try (CachedCompiler compiler = new CachedCompiler(null, null);
             URLClassLoader loader = new URLClassLoader(new URL[0], CachedCompilerClassNameTest.class.getClassLoader())) {
            ClassNotFoundException e = assertThrows(ClassNotFoundException.class,
                    () -> compiler.loadFromJava(loader, "a.b.C", "package x; public class C {}"));
            assertEquals("a.b.C", e.getMessage());
        }
    }

    @Test
    public void asciiNamesAreAccepted() throws Exception {
        try (CachedCompiler compiler = new CachedCompiler(null, null);
             URLClassLoader loader = new URLClassLoader(new URL[0], CachedCompilerClassNameTest.class.getClassLoader())) {
            Class<?> clazz = compiler.loadFromJava(loader, "qx16.Cafe_$1", "package qx16; public class Cafe_$1 {}");
            assertEquals("qx16.Cafe_$1", clazz.getName());
        }
    }

    @Test
    public void loadFromResourceAppliesTheSameRule() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> CompilerUtils.loadFromResource("Caf\u00e9", "=public class Caf\u00e9 {}"));
        assertEquals("Invalid class name: Caf\u00e9", e.getMessage());
    }

    @Test
    public void loadFromResourceTreatsALeadingEqualsSignAsInlineSource() throws Exception {
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (URLClassLoader isolated = new URLClassLoader(new URL[0], getClass().getClassLoader());
             InputStream input = getClass().getResourceAsStream("/eg/FooBarTee2.jcf");
             Scanner source = new Scanner(input, "UTF-8").useDelimiter("\\A")) {
            Thread.currentThread().setContextClassLoader(isolated);
            // Reuse the shared compiler's existing resource fixture and its exact source.
            Class<?> value = CompilerUtils.loadFromResource("eg.FooBarTee2", "=" + source.next());
            assertEquals("eg.FooBarTee2", value.getName());
            assertSame(isolated, value.getClassLoader());
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }
}
