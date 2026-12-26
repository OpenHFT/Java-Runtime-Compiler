/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package mytest;

import net.openhft.compiler.CachedCompiler;
import net.openhft.compiler.CompilerUtils;
import org.junit.Test;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class RuntimeCompileTest {
    private static String code = "package mytest;\n" +
            "public class Test implements IntConsumer {\n" +
            "    public void accept(int num) {\n" +
            "        if ((byte) num != num)\n" +
            "            throw new IllegalArgumentException();\n" +
            "    }\n" +
            "}\n";

    @Test
    public void outOfBounds() throws Exception {
        ClassLoader cl = new URLClassLoader(new URL[0]);
        Class<?> aClass = CompilerUtils.CACHED_COMPILER.
                loadFromJava(cl, "mytest.Test", code);
        IntConsumer consumer = (IntConsumer) aClass.getDeclaredConstructor().newInstance();
        consumer.accept(1); // ok
        try {
            consumer.accept(128); // no ok
            fail();
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test(timeout = 90_000)
    public void testMultiThread() throws Exception {
        StringBuilder largeClass = new StringBuilder("package mytest;\n" +
                "public class Test2 implements IntConsumer, java.util.function.IntSupplier {\n" +
                "    static final java.util.concurrent.atomic.AtomicInteger called = new java.util.concurrent.atomic.AtomicInteger(0);\n" +
                "    public int getAsInt() { return called.get(); }\n" +
                "    public void accept(int num) {\n" +
                "        called.incrementAndGet();\n" +
                "    }\n");
        for (int j=0; j<1_000; j++) {
            largeClass.append("    public void accept"+j+"(int num) {\n" +
                    "        if ((byte) num != num)\n" +
                    "            throw new IllegalArgumentException();\n" +
                    "    }\n");
        }
        largeClass.append("}\n");
        final String code2 = largeClass.toString();

        // JRC-TEST-015 requires 64 concurrent requests, independent of the agent's CPU count.
        final int nThreads = 64;
        final CountDownLatch startGate = new CountDownLatch(nThreads);
        final ExecutorService executor = Executors.newFixedThreadPool(nThreads);
        final List<Callable<Void>> tasks = new ArrayList<>(nThreads);
        try (URLClassLoader cl = new URLClassLoader(new URL[0]);
             CachedCompiler cc = new CachedCompiler(null, null)) {
            for (int i = 0; i < nThreads; i++) {
                final int value = i;
                tasks.add(() -> {
                    startGate.countDown();
                    assertTrue("Compilation start gate timed out", startGate.await(10, TimeUnit.SECONDS));
                    Class<?> aClass = cc.loadFromJava(cl, "mytest.Test2", code2);
                    IntConsumer consumer = (IntConsumer) aClass.getDeclaredConstructor().newInstance();
                    consumer.accept(value);
                    return null;
                });
            }
            try {
                List<Future<Void>> futures = executor.invokeAll(tasks, 60, TimeUnit.SECONDS);
                for (Future<Void> future : futures) {
                    assertFalse("Concurrent compilation timed out", future.isCancelled());
                    future.get();
                }
                Class<?> aClass = cc.loadFromJava(cl, "mytest.Test2", code2);
                IntSupplier consumer = (IntSupplier) aClass.getDeclaredConstructor().newInstance();
                assertEquals(nThreads, consumer.getAsInt());
            } finally {
                executor.shutdownNow();
                assertTrue("Compiler workers did not terminate", executor.awaitTermination(10, TimeUnit.SECONDS));
            }
        }
    }
}
