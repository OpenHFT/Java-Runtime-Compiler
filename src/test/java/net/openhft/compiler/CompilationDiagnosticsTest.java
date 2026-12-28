/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.compiler;

import org.junit.Test;

import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class CompilationDiagnosticsTest {
    @Test
    public void exceptionIncludesLineAndErrorMessage() {
        String source = "package test;\npublic class BrokenOne {\n    int x = unknownSymbol;\n}\n";
        try (CachedCompiler compiler = new CachedCompiler(null, null)) {
            compiler.loadFromJava("test.BrokenOne", source);
            fail("Expected ClassNotFoundException");
        } catch (ClassNotFoundException expected) {
            String msg = expected.getMessage();
            assertTrue("Expected line number 3 in: " + msg, msg.contains(":3:"));
            assertTrue("Expected error message in: " + msg, msg.contains("cannot find symbol"));
        }
    }

    @Test
    public void listenerReceivesSameErrorsAsException() {
        String source = "package test;\npublic class BrokenListener {\n    String s = 123;\n}\n";
        List<Diagnostic<? extends JavaFileObject>> received = new ArrayList<>();
        try (CachedCompiler compiler = new CachedCompiler(null, null)) {
            compiler.loadFromJava("test.BrokenListener", source, received::add);
            fail("Expected ClassNotFoundException");
        } catch (ClassNotFoundException expected) {
            assertFalse("Listener should receive error diagnostic", received.isEmpty());
            assertTrue(received.stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR && d.getLineNumber() == 3));
            String msg = expected.getMessage();
            assertTrue("Exception should carry listener error text: " + msg, msg.contains("incompatible types"));
        }
    }

    @Test
    public void twoHundredErrorsProduceBoundedMessage() {
        String pad = "veryLongUndefinedIdentifierPaddingForTruncationTest_";
        StringBuilder sb = new StringBuilder("package test;\npublic class ManyErrors {\n");
        for (int i = 0; i < 200; i++) {
            sb.append("    int missing_").append(pad).append(i)
                    .append(" = noSuchVar_").append(pad).append(pad).append(i).append(";\n");
        }
        sb.append("}\n");
        try (CachedCompiler compiler = new CachedCompiler(null, null)) {
            compiler.loadFromJava("test.ManyErrors", sb.toString());
            fail("Expected ClassNotFoundException");
        } catch (ClassNotFoundException expected) {
            String msg = expected.getMessage();
            assertTrue("Expected compilation errors header: " + msg, msg.contains("Compilation errors:"));
            assertTrue("Expected truncation suffix to be exercised, got len=" + msg.length(),
                    msg.endsWith("... (truncated)"));
            assertTrue("Expected bounded message length <= " + CachedCompiler.MAX_ERROR_MESSAGE_LENGTH + ", got " + msg.length(),
                    msg.length() <= CachedCompiler.MAX_ERROR_MESSAGE_LENGTH);
        }
    }
}
