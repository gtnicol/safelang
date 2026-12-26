package io.safelang.compiler.jvm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.safelang.SAFEException;
import io.safelang.TestHelper;
import io.safelang.runtime.HostCallback;
import org.junit.jupiter.api.Test;

class JvmRuntimeTests {

  /** A program that fails leaves nothing on the thread, like one that ends. */
  @Test
  void testCleanup() {
    assertEquals("1", TestHelper.jvm("program test;\nimport io;\nio:println(1);"));
    assertThrows(IllegalStateException.class, HostCallback::current);
    assertThrows(SAFEException.class, () -> TestHelper.jvm("program test;\nassert(1 == 2);"));
    assertThrows(IllegalStateException.class, HostCallback::current);
  }
}
