/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.compiler;

import org.junit.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URL;
import java.net.URLClassLoader;

import static org.junit.Assert.*;

/**
 * Pins the documented cache contract of {@link CachedCompiler#loadFromJava}: the cache is keyed on
 * (class loader, class name) and the source text is not part of the key.
 */
public class CachedCompilerCacheKeyTest {

    private static String source(String simpleName, String value) {
        return "package cachekey; public class " + simpleName
                + " { public String toString() { return \"" + value + "\"; } }";
    }

    private static String valueOf(Class<?> clazz) throws Exception {
        return clazz.getDeclaredConstructor().newInstance().toString();
    }

    private static URLClassLoader newLoader() {
        return new URLClassLoader(new URL[0], CachedCompilerCacheKeyTest.class.getClassLoader());
    }

    @Test
    public void sameLoaderAndNameReturnsFirstClassForChangedSource() throws Exception {
        CachedCompiler cc = new CachedCompiler(null, null);
        try (URLClassLoader loader = newLoader()) {
            Class<?> first = cc.loadFromJava(loader, "cachekey.Changed", source("Changed", "1"));
            StringWriter out = new StringWriter();
            Class<?> second = cc.loadFromJava(loader, "cachekey.Changed", source("Changed", "2"),
                    new PrintWriter(out));
            assertSame(first, second);
            assertEquals("1", valueOf(second));
            assertEquals("no diagnostic for the ignored source", "", out.toString());
        } finally {
            cc.close();
        }
    }

    @Test
    public void sameLoaderAndNameIgnoresInvalidSource() throws Exception {
        CachedCompiler cc = new CachedCompiler(null, null);
        try (URLClassLoader loader = newLoader()) {
            Class<?> first = cc.loadFromJava(loader, "cachekey.Invalid", source("Invalid", "1"));
            StringWriter out = new StringWriter();
            Class<?> second = cc.loadFromJava(loader, "cachekey.Invalid", "this is not java",
                    new PrintWriter(out));
            assertSame(first, second);
            assertEquals("", out.toString());
        } finally {
            cc.close();
        }
    }

    @Test
    public void newClassLoaderCompilesChangedSource() throws Exception {
        CachedCompiler cc = new CachedCompiler(null, null);
        try (URLClassLoader loader1 = newLoader(); URLClassLoader loader2 = newLoader()) {
            Class<?> first = cc.loadFromJava(loader1, "cachekey.Reloaded", source("Reloaded", "1"));
            Class<?> second = cc.loadFromJava(loader2, "cachekey.Reloaded", source("Reloaded", "2"));
            assertNotSame(first, second);
            assertEquals("1", valueOf(first));
            assertEquals("2", valueOf(second));
        } finally {
            cc.close();
        }
    }

    @Test
    public void childOfHolderCanDefineItsOwnVersion() throws Exception {
        try (CachedCompiler compiler = new CachedCompiler(null, null);
             URLClassLoader parent = newLoader();
             URLClassLoader child = new URLClassLoader(new URL[0], parent)) {
            Class<?> first = compiler.loadFromJava(parent, "cachekey.Child", source("Child", "parent"));
            Class<?> second = compiler.loadFromJava(child, "cachekey.Child", source("Child", "child"));
            assertSame(parent, first.getClassLoader());
            assertSame(child, second.getClassLoader());
            assertEquals("child", valueOf(second));
        }
    }

    @Test
    public void interveningCompilationDefinesRetainedSourceInSecondLoader() throws Exception {
        try (CachedCompiler compiler = new CachedCompiler(null, null);
             URLClassLoader first = newLoader(); URLClassLoader second = newLoader()) {
            compiler.loadFromJava(first, "cachekey.Retained", source("Retained", "old"));
            compiler.loadFromJava(second, "cachekey.Other", source("Other", "other"));
            Class<?> retained = compiler.loadFromJava(second, "cachekey.Retained", source("Retained", "changed"));
            assertSame(second, retained.getClassLoader());
            assertEquals("old", valueOf(retained));
        }
    }

    @Test
    public void twoArgOverloadUsesTheCompilerLoader() throws Exception {
        // An empty compilation unit lets the loader resolve this existing test class.
        String name = getClass().getName();
        ClassLoader previous = Thread.currentThread().getContextClassLoader();
        try (CachedCompiler compiler = new CachedCompiler(null, null);
             URLClassLoader empty = new URLClassLoader(new URL[0], null)) {
            Thread.currentThread().setContextClassLoader(empty);
            Class<?> existing = compiler.loadFromJava(name, "package net.openhft.compiler;");
            assertSame(getClass(), existing);
            assertSame(existing, compiler.loadFromJava(CachedCompiler.class.getClassLoader(), name, "invalid"));
        } finally {
            Thread.currentThread().setContextClassLoader(previous);
        }
    }
}
