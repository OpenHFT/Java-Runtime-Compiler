/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.compiler;

import org.junit.Test;

import java.lang.invoke.MethodHandles;
import java.net.URL;
import java.net.URLClassLoader;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assume.assumeTrue;

public class ZeroOpensDefineClassTest {

    @Test
    public void lookupDefineClassWorksWithoutAddOpens() throws Exception {
        assumeTrue(RuntimeAccessDiagnostics.featureVersion(System.getProperty("java.specification.version")) >= 9);
        CachedCompiler cc = new CachedCompiler(null, null);
        String name = "net.openhft.compiler.LookupDefinedSample";
        String code = "package net.openhft.compiler;\n"
                + "public class LookupDefinedSample {\n"
                + "    public String greeting() { return \"zero-opens-lookup\"; }\n"
                + "}\n";
        Class<?> clazz = cc.loadFromJava(MethodHandles.lookup(), name, code);
        assertSame(ZeroOpensDefineClassTest.class.getClassLoader(), clazz.getClassLoader());
        Object instance = clazz.getDeclaredConstructor().newInstance();
        assertEquals("zero-opens-lookup", clazz.getMethod("greeting").invoke(instance));
        assertSame(clazz, cc.loadFromJava(MethodHandles.lookup(), name, code));
    }

    @Test
    public void cachedCompilerDefinesArbitraryPackageWithoutAddOpens() throws Exception {
        CachedCompiler cc = new CachedCompiler(null, null);
        ClassLoader parent = new URLClassLoader(new URL[0], ZeroOpensDefineClassTest.class.getClassLoader());
        String name = "zeroopens.dynamic.ArbitrarySample";
        String code = "package zeroopens.dynamic;\n"
                + "public class ArbitrarySample {\n"
                + "    public int compute() { return 42; }\n"
                + "}\n";
        Class<?> clazz = cc.loadFromJava(parent, name, code);
        Object instance = clazz.getDeclaredConstructor().newInstance();
        assertEquals(42, clazz.getMethod("compute").invoke(instance));
        assertSame(clazz, cc.loadFromJava(parent, name, code));
    }

    @Test
    public void childClassLoaderDefinesBytecodeWithoutAddOpens() throws Exception {
        CachedCompiler cc = new CachedCompiler(null, null);
        ClassLoader child = CompilerUtils.newChildClassLoader(ZeroOpensDefineClassTest.class.getClassLoader());
        String name = "zeroopens.child.ChildLoadedSample";
        String code = "package zeroopens.child;\n"
                + "public class ChildLoadedSample {\n"
                + "    public String tag() { return \"child-loader\"; }\n"
                + "}\n";
        Class<?> clazz = cc.loadFromJava(child, name, code);
        assertSame(child, clazz.getClassLoader());
        Object instance = clazz.getDeclaredConstructor().newInstance();
        assertEquals("child-loader", clazz.getMethod("tag").invoke(instance));
    }
}
