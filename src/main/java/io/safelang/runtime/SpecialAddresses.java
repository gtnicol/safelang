package io.safelang.runtime;

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * Addresses that are not public servers: private and local networks, documentation, tests and
 * reserved ranges. The C runtime holds the same table in {@code safe_address_refused}.
 */
final class SpecialAddresses {

  /** The addresses whose first {@code bits} bits equal those of {@code network}. */
  private record Range(int network, int bits) {
    boolean holds(final int value) {
      return (value ^ network) >>> (32 - bits) == 0;
    }
  }

  private static final List<Range> IPV4 =
      List.of(
          new Range(0x00000000, 8), // 0.0.0.0, this network
          new Range(0x0A000000, 8), // 10.0.0.0, private
          new Range(0x64400000, 10), // 100.64.0.0, shared by a provider
          new Range(0x7F000000, 8), // 127.0.0.0, loopback
          new Range(0xA9FE0000, 16), // 169.254.0.0, link-local and cloud metadata
          new Range(0xAC100000, 12), // 172.16.0.0, private
          new Range(0xC0000000, 24), // 192.0.0.0, protocol assignments
          new Range(0xC0000200, 24), // 192.0.2.0, documentation
          new Range(0xC0586300, 24), // 192.88.99.0, former 6to4 relay
          new Range(0xC0A80000, 16), // 192.168.0.0, private
          new Range(0xC6120000, 15), // 198.18.0.0, benchmarks
          new Range(0xC6336400, 24), // 198.51.100.0, documentation
          new Range(0xCB007100, 24), // 203.0.113.0, documentation
          new Range(0xE0000000, 4), // 224.0.0.0, multicast
          new Range(0xF0000000, 4)); // 240.0.0.0, reserved

  /** By the first 32 bits. All public addresses start with those of {@link #GLOBAL}. */
  private static final List<Range> IPV6 =
      List.of(
          new Range(0x20010000, 23), // 2001::, protocol assignments
          new Range(0x20010DB8, 32), // 2001:db8::, documentation
          new Range(0x3FFF0000, 20)); // 3fff::, documentation

  private static final Range GLOBAL = new Range(0x20000000, 3);
  private static final Range RELAY = new Range(0x20020000, 16); // 2002::, 6to4

  private SpecialAddresses() {}

  static boolean contains(final InetAddress address) {
    final var bytes = ByteBuffer.wrap(address.getAddress());
    if (bytes.capacity() == 4) return special(bytes.getInt(0));
    final var first = bytes.getInt(0);
    final var second = bytes.getInt(4);
    final var third = bytes.getInt(8);
    // An IPv4 address inside an IPv6 address: ::ffff:0:0/96, 64:ff9b::/96 and 2002::/16.
    final var mapped = first == 0 && second == 0 && third == 0xFFFF;
    final var translated = first == 0x0064FF9B && second == 0 && third == 0;
    if (mapped || translated) return special(bytes.getInt(12));
    if (RELAY.holds(first)) return special(bytes.getInt(2));
    return !GLOBAL.holds(first) || IPV6.stream().anyMatch(range -> range.holds(first));
  }

  private static boolean special(final int address) {
    return IPV4.stream().anyMatch(range -> range.holds(address));
  }
}
