package io.safelang.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The host-access policy an embedder imposes on a SAFE program. It carries the coarse {@link
 * Capabilities} (on/off per category) plus finer refinements that apply <em>within</em> a granted
 * capability: a filesystem root jail, an HTTP egress allowlist, an exec command/env policy, and the
 * server bind address. It also carries the {@link Limits}.
 *
 * <p>Immutable. The trusted CLI uses {@link #trusted()} (everything granted, no restrictions); an
 * embedder running untrusted code uses {@link #sandbox()} (nothing granted) and opts in.
 */
public final class HostPolicy {

  private final Capabilities capabilities;
  private final Path fsRoot; // null ⇒ no jail
  private final Set<String> netAllow; // null ⇒ any host
  private final Set<String> execAllow; // null ⇒ any command
  private final boolean scrubEnv;
  private final String serveBind;
  private final Limits limits; // null ⇒ those of the thread or the environment

  private HostPolicy(
      final Capabilities capabilities,
      final Path fsRoot,
      final Set<String> netAllow,
      final Set<String> execAllow,
      final boolean scrubEnv,
      final String serveBind,
      final Limits limits) {
    this.capabilities = capabilities != null ? capabilities : Capabilities.none();
    this.fsRoot = fsRoot;
    this.netAllow = netAllow;
    this.execAllow = execAllow;
    this.scrubEnv = scrubEnv;
    this.serveBind = serveBind != null ? serveBind : "127.0.0.1";
    this.limits = limits;
  }

  /**
   * Everything granted, no path/host/command restrictions — the trusted local CLI / AOT default.
   */
  public static HostPolicy trusted() {
    return new HostPolicy(Capabilities.all(), null, null, null, false, "127.0.0.1", null);
  }

  /** Nothing granted — the deny-by-default for embedded/untrusted code. */
  public static HostPolicy sandbox() {
    return new HostPolicy(Capabilities.none(), null, null, null, false, "127.0.0.1", null);
  }

  /** A policy granting exactly {@code capabilities}, with no finer restrictions. */
  public static HostPolicy of(final Capabilities capabilities) {
    return new HostPolicy(capabilities, null, null, null, false, "127.0.0.1", null);
  }

  public Builder toBuilder() {
    return new Builder(this);
  }

  public Capabilities capabilities() {
    return capabilities;
  }

  public boolean scrubEnv() {
    return scrubEnv;
  }

  public String serveBind() {
    return serveBind;
  }

  /** The limits that were set, or else {@link Limits#current()}. */
  public Limits limits() {
    return limits != null ? limits : Limits.current();
  }

  /** True when {@code argv0} is permitted by the exec command allowlist (no list ⇒ any command). */
  public boolean execAllowed(final String argv0) {
    return execAllow == null || execAllow.contains(argv0);
  }

  /** True when {@code host} is permitted by the egress allowlist (no list ⇒ any host). */
  public boolean hostAllowed(final String host) {
    if (netAllow == null) {
      return true;
    }
    for (final var rule : netAllow) {
      if (rule.equalsIgnoreCase(host) || NetMatch.matches(rule, host)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Egress policy for an HTTP client request, resolving the URL host to its IP(s) so a name cannot
   * smuggle a request to an internal address (SSRF). When an allowlist is configured, only listed
   * hosts are reachable (a listed host may be internal — the embedder trusts it deliberately).
   * Otherwise (open egress) any host is reachable <em>except</em> one resolving to an address in
   * {@link SpecialAddresses}. Only {@code http} and {@code https} are permitted. (DNS may rebind
   * between this check and the JDK client's own resolution at connect time; this is best-effort.)
   */
  public boolean egressAllowed(final String url) {
    return egress(url).isEmpty();
  }

  /** Why a request to {@code url} is refused, or nothing if it is allowed. */
  public Optional<String> egress(final String url) {
    final var refused = Optional.of("host not allowed by egress policy: " + url);
    if (url.chars().anyMatch(character -> character <= ' ' || character > '~')) return refused;
    final String host;
    final String scheme;
    final int port;
    try {
      final var uri = java.net.URI.create(url);
      host = uri.getHost();
      scheme = uri.getScheme();
      port = uri.getPort();
    } catch (final IllegalArgumentException malformed) {
      return refused;
    }
    if (host == null
        || port > 65535
        || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
      return refused;
    }
    if (netAllow != null) {
      // An IPv6 address is in brackets in the URL and without them in the list.
      final var name = host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
      return hostAllowed(name) ? Optional.empty() : refused;
    }
    try {
      for (final var address : java.net.InetAddress.getAllByName(host)) {
        if (SpecialAddresses.contains(address)) {
          return refused;
        }
      }
    } catch (final java.net.UnknownHostException unresolved) {
      return Optional.of("cannot resolve host: " + url);
    }
    return Optional.empty();
  }

  /**
   * Resolve a caller-supplied path against the filesystem jail. With no root configured the path is
   * returned as-is; otherwise the path is confined under the root (escapes throw) and returned in
   * canonical, symlink-collapsed form.
   *
   * <p>The deepest existing ancestor is realpath'd (resolving any symlinks in the existing prefix)
   * and the not-yet-existing tail re-attached, so the builtin operates on the canonical path rather
   * than the lexical one — a symlinked existing component is resolved here and a later swap of it
   * is not silently followed, narrowing the TOCTOU window. The JDK cannot open with {@code
   * O_NOFOLLOW} atomically, so a component created/swapped strictly between this call and the file
   * operation is a residual window; the jail is hardened-best-effort against a co-located attacker.
   */
  public Path resolve(final String path) throws IOException {
    if (path.indexOf('\0') >= 0) throw new IOException("path contains a zero byte");
    if (fsRoot == null) {
      return Path.of(path);
    }
    final var root = fsRoot.toRealPath();
    final var candidate = root.resolve(path).normalize();
    if (!candidate.startsWith(root)) {
      throw new IOException("path escapes the sandbox root: " + path);
    }
    var ancestor = candidate;
    // NOFOLLOW_LINKS: a dangling symlink counts as existing, so toRealPath rejects it below instead
    // of its name being treated as a new file that a later write would create outside the root.
    while (ancestor != null && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
      ancestor = ancestor.getParent();
    }
    if (ancestor == null) {
      return candidate;
    }
    final var resolved = ancestor.toRealPath().resolve(ancestor.relativize(candidate)).normalize();
    if (!resolved.startsWith(root)) {
      throw new IOException("path escapes the sandbox root via symlink: " + path);
    }
    return resolved;
  }

  /** Mutable builder for assembling a policy from CLI flags / engine bindings. */
  public static final class Builder {
    private Capabilities capabilities;
    private Path fsRoot;
    private Set<String> netAllow;
    private Set<String> execAllow;
    private boolean scrubEnv;
    private String serveBind;
    private Limits limits;

    private Builder(final HostPolicy base) {
      this.capabilities = base.capabilities;
      this.fsRoot = base.fsRoot;
      this.netAllow = base.netAllow;
      this.execAllow = base.execAllow;
      this.scrubEnv = base.scrubEnv;
      this.serveBind = base.serveBind;
      this.limits = base.limits;
    }

    public Builder capabilities(final Capabilities value) {
      this.capabilities = value;
      return this;
    }

    public Builder fsRoot(final Path value) {
      this.fsRoot = value;
      return this;
    }

    public Builder netAllow(final List<String> hosts) {
      this.netAllow = hosts == null ? null : Set.copyOf(hosts);
      return this;
    }

    public Builder execAllow(final List<String> commands) {
      this.execAllow = commands == null ? null : Set.copyOf(commands);
      return this;
    }

    public Builder scrubEnv(final boolean value) {
      this.scrubEnv = value;
      return this;
    }

    public Builder serveBind(final String value) {
      this.serveBind = value;
      return this;
    }

    public Builder limits(final Limits value) {
      this.limits = value;
      return this;
    }

    public HostPolicy build() {
      return new HostPolicy(capabilities, fsRoot, netAllow, execAllow, scrubEnv, serveBind, limits);
    }
  }
}
