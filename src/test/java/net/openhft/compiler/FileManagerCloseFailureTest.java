/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.compiler;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

import static org.junit.Assert.*;

public class FileManagerCloseFailureTest {
    @Test
    public void closesBothManagersAndRetainsBothFailures() throws Exception {
        CachedCompiler compiler = new CachedCompiler(null, null);
        AtomicInteger closed = new AtomicInteger();
        compiler.setFileManagerOverride(manager -> new MyJavaFileManager(manager) {
            @Override
            public void close() throws IOException {
                super.close();
                throw new IOException("manager " + closed.incrementAndGet());
            }
        });
        ClassLoader first = new ClassLoader(getClass().getClassLoader()) {};
        ClassLoader second = new ClassLoader(getClass().getClassLoader()) {};
        compiler.loadFromJava(first, "First", "public class First {}", null);
        compiler.loadFromJava(second, "Second", "public class Second {}", null);
        AssertionError thrown = assertThrows(AssertionError.class, compiler::close);
        assertEquals(2, closed.get());
        assertTrue(thrown.getCause() instanceof IOException);
        assertEquals("manager 1", thrown.getCause().getMessage());
        assertEquals("manager 2", thrown.getCause().getSuppressed()[0].getMessage());
        assertNotSame(first, second);
    }

    @Test
    public void retainsFirstRuntimeExceptionAndAttemptsEveryManager() throws Exception {
        CachedCompiler compiler = new CachedCompiler(null, null);
        AtomicInteger closed = new AtomicInteger();
        IllegalStateException failure = new IllegalStateException("first");
        compiler.setFileManagerOverride(manager -> new MyJavaFileManager(manager) {
            @Override
            public void close() throws IOException {
                super.close();
                int attempt = closed.incrementAndGet();
                if (attempt == 1)
                    throw failure;
                if (attempt == 3)
                    throw new IOException("last");
            }
        });
        ClassLoader[] loaders = new ClassLoader[3];
        for (int i = 0; i < loaders.length; i++) {
            loaders[i] = new ClassLoader(getClass().getClassLoader()) {};
            String name = "Close" + i;
            compiler.loadFromJava(loaders[i], name, "public class " + name + " {}", null);
        }
        assertSame(failure, assertThrows(IllegalStateException.class, compiler::close));
        assertEquals(3, closed.get());
        assertEquals("last", failure.getSuppressed()[0].getMessage());
        assertNotSame(loaders[0], loaders[2]);
    }
}
