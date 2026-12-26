package io.safelang.compiler.jvm;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** The settings that a deployed jar reads from its environment. */
class JvmPolicyTests {

  @Test
  void testAbsent() {
    final var policy = JvmRuntime.policy(Map.of());
    assertTrue(policy.execAllowed("echo"));
    assertTrue(policy.hostAllowed("allowed.example"));
  }

  @Test
  void testEmpty() {
    final var policy = JvmRuntime.policy(Map.of("SAFE_EXEC_ALLOW", "", "SAFE_NET_ALLOW", ""));
    assertFalse(policy.execAllowed("echo"));
    assertFalse(policy.hostAllowed("allowed.example"));
  }

  @Test
  void testListed() {
    final var policy =
        JvmRuntime.policy(Map.of("SAFE_EXEC_ALLOW", "echo,cat", "SAFE_NET_ALLOW", "a.example"));
    assertTrue(policy.execAllowed("cat"));
    assertFalse(policy.execAllowed("sh"));
    assertTrue(policy.hostAllowed("a.example"));
    assertFalse(policy.hostAllowed("b.example"));
  }
}
