package io.safelang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.safelang.compiler.c.CBuildDriver;
import io.safelang.runtime.Capabilities;
import io.safelang.runtime.HostPolicy;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.BindException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Which hosts an HTTP client may contact, in Java and in C. Both read the same files of cases. The
 * only server that is contacted is the one that the test starts on 127.0.0.1.
 */
class NetworkTests {

  private static final Path CASES = Path.of("src/test/resources/network");

  @TempDir Path directory;

  private final AtomicInteger requests = new AtomicInteger();
  private HttpServer server;

  @BeforeEach
  void setup() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requests.incrementAndGet();
          final var body = ("served " + exchange.getRequestURI()).getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void teardown() {
    server.stop(0);
  }

  private static List<String> lines(final String name) throws IOException {
    return Files.readAllLines(CASES.resolve(name)).stream()
        .filter(line -> !line.startsWith("#"))
        .toList();
  }

  private static String execute(
      final Path binary, final Map<String, String> environment, final String... arguments)
      throws Exception {
    final var builder = new ProcessBuilder(binary.toAbsolutePath().toString());
    builder.command().addAll(List.of(arguments));
    builder.environment().putAll(environment);
    final var process = builder.redirectErrorStream(true).start();
    final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    process.waitFor();
    return output.stripTrailing();
  }

  private Path compile(final String name) throws Exception {
    SafeMain.extractRuntime(directory);
    final var source = directory.resolve(name + ".c");
    Files.copy(Path.of("src/test/c", name + ".c"), source);
    final var binary = directory.resolve(name);
    CBuildDriver.build(source, binary);
    return binary;
  }

  private static void require(final String... command) throws Exception {
    if ("true".equals(System.getenv("SAFE_REQUIRE_TARGETS"))) return;
    try {
      final var process = new ProcessBuilder(command).redirectErrorStream(true).start();
      process.getInputStream().readAllBytes();
      Assumptions.assumeTrue(process.waitFor() == 0, command[0] + " not available");
    } catch (final IOException exception) {
      Assumptions.abort(command[0] + " not available");
    }
  }

  private static void requireCurl() throws Exception {
    require(CBuildDriver.resolveCompiler(), "--version");
    require("curl-config", "--version");
  }

  @Test
  void testAddressesJava() throws Exception {
    final var policy = HostPolicy.trusted();
    for (final var line : lines("addresses.txt")) {
      final var parts = line.split(" ");
      final var host = parts[0].contains(":") ? "[" + parts[0] + "]" : parts[0];
      assertEquals("allowed".equals(parts[1]), policy.egressAllowed("http://" + host + "/"), line);
    }
  }

  @Test
  void testAddressesC() throws Exception {
    require(CBuildDriver.resolveCompiler(), "--version");
    final var file = CASES.resolve("addresses.txt").toAbsolutePath().toString();
    final var count = lines("addresses.txt").size();
    assertEquals("checked " + count, execute(compile("addresses"), Map.of(), file));
  }

  private static boolean allows(final String rule, final String host) {
    final var policy = HostPolicy.sandbox().toBuilder().netAllow(List.of(rule)).build();
    return policy.egressAllowed("http://" + host + "/");
  }

  @Test
  void testRulesForAddresses() {
    assertTrue(allows("127.0.0.0/8", "127.0.0.1"));
    assertFalse(allows("127.0.0.0/8", "10.0.0.1"));
    assertFalse(allows("7f00:1::/32", "127.0.0.1"));
    assertFalse(allows("7f00:1::/16", "[7f00:1::1]"));
    assertTrue(allows("::1", "[::1]"));
    assertTrue(allows("2001:DB8::1", "[2001:db8::1]"));
    assertFalse(allows("::1", "[::2]"));
  }

  @Test
  void testURLsJava() throws Exception {
    final var policy =
        HostPolicy.sandbox().toBuilder().netAllow(List.of("allowed.example")).build();
    for (final var line : lines("urls.txt")) {
      final var url = line.substring(line.indexOf(' ') + 1);
      assertEquals(line.startsWith("allowed"), policy.egressAllowed(url), line);
    }
  }

  @Test
  void testURLsC() throws Exception {
    requireCurl();
    final var file = CASES.resolve("urls.txt").toAbsolutePath().toString();
    final var count = lines("urls.txt").size();
    final var allow = Map.of("SAFE_NET_ALLOW", "allowed.example");
    assertEquals("checked " + count, execute(compile("urls"), allow, file));
  }

  /** Requests the URL that is the first argument of the program. */
  private Path client() {
    final var source =
        """
        program client;
        import io;
        import std;
        import http { get, HttpResult };
        io:println(case http:get(std:args()[0]) of {
            Ok(response): response.body;
            Err(message): `Err ${message}`;
        });
        """;
    final var file = directory.resolve("client.safe").toString();
    return SafeRuntime.build(source, file, false, List.of(), Capabilities.all());
  }

  private String address(final String host) {
    return "http://" + host + ":" + server.getAddress().getPort();
  }

  private static void assertRefused(final String output) {
    assertTrue(output.startsWith("Err host not allowed by egress policy: http://"), output);
  }

  @Test
  void testRequestsC() throws Exception {
    requireCurl();
    final var client = client();
    final var local = Map.of("SAFE_NET_ALLOW", "127.0.0.1");
    final var other = Map.of("SAFE_NET_ALLOW", "allowed.example");

    assertEquals("served /a?b=1", execute(client, local, address("127.0.0.1") + "/a?b=1"));
    assertEquals(1, requests.getAndSet(0));

    assertRefused(execute(client, other, address("127.0.0.1") + "#@allowed.example"));
    assertRefused(execute(client, Map.of(), address("127.0.0.1") + "/"));
    assertRefused(execute(client, Map.of(), address("[::ffff:127.0.0.1]") + "/"));
    assertRefused(execute(client, Map.of(), address("localhost") + "/"));
    assertEquals(0, requests.get());
  }

  /** The host is unknown, so only a request to the proxy could succeed. */
  @Test
  void testProxyC() throws Exception {
    requireCurl();
    final var environment =
        Map.of(
            "SAFE_NET_ALLOW", "unknown.invalid",
            "http_proxy", address("127.0.0.1"),
            "ALL_PROXY", address("127.0.0.1"));
    final var output = execute(client(), environment, "http://unknown.invalid/");
    assertTrue(output.startsWith("Err "), output);
    assertEquals(0, requests.get());
  }

  /** A list that is set but empty permits nothing. This only asks, and contacts nobody. */
  @Test
  void testEmptyListC() throws Exception {
    requireCurl();
    final var file = Files.writeString(directory.resolve("empty.txt"), "refused http://8.8.8.8/\n");
    final var environment = Map.of("SAFE_NET_ALLOW", "");
    assertEquals("checked 1", execute(compile("urls"), environment, file.toString()));
  }

  @Test
  void testEmptyListJava() {
    final var policy = HostPolicy.trusted().toBuilder().netAllow(List.of("")).build();
    assertFalse(policy.egressAllowed("http://8.8.8.8/"));
  }

  @Test
  void testClientLimitsC() throws Exception {
    requireCurl();
    server.createContext(
        "/slow",
        exchange -> {
          try {
            Thread.sleep(3000);
          } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
          exchange.close();
        });
    final var client = client();
    final var url = address("127.0.0.1");
    final var allow = "127.0.0.1";
    final var exact = Map.of("SAFE_NET_ALLOW", allow, "SAFE_LIMITS", "httpResponse=9");
    assertEquals("served /a", execute(client, exact, url + "/a"));
    assertTrue(execute(client, exact, url + "/ab").startsWith("Err "));
    final var hurry = Map.of("SAFE_NET_ALLOW", allow, "SAFE_LIMITS", "httpTimeout=1");
    final var start = System.nanoTime();
    assertEquals("Err request timed out: " + url + "/slow", execute(client, hurry, url + "/slow"));
    assertTrue(System.nanoTime() - start < 2_900_000_000L);
  }

  /** Answers of {@link #answers}, one for each path. */
  private static final Map<String, String> ANSWERS =
      Map.of(
          "/plain", "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nh\u00e9!",
          "/names",
              "HTTP/1.1 201 Created\r\nX-B: 2\r\nx-a:  1 \r\nX-b: 3\r\nX-C: \u00e9\r\nContent-Length: 0\r\n\r\n",
          "/moved", "HTTP/1.1 302 Found\r\nLocation: /plain\r\nContent-Length: 0\r\n\r\n",
          "/denied", "HTTP/1.1 401 Unauthorized\r\nContent-Length: 2\r\n\r\nno",
          "/broken", "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\n\r\n",
          "/large", "HTTP/1.1 200 OK\r\nContent-Length: 101\r\n\r\n" + "x".repeat(101),
          "/short", "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc",
          "/nothing", "",
          "/chunks",
              "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nab\r\n1\r\nc\r\n0\r\n\r\n");

  private static int length(final CharSequence headers) {
    final var matcher = Pattern.compile("(?i)content-length: *(\\d+)").matcher(headers);
    return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
  }

  /**
   * Answers the requests to {@code socket} until it is closed, and adds them to {@code requests}
   * with their headers in the order of the names. The path {@code /late} never gets its body.
   */
  private static void answers(final ServerSocket socket, final List<String> requests) {
    while (true) {
      try (var connection = socket.accept()) {
        connection.setSoTimeout(300);
        final var input = connection.getInputStream();
        final var text = new StringBuilder();
        try {
          int rest = -1;
          while (rest != 0) {
            final var next = input.read();
            if (next < 0) break;
            text.append((char) next);
            rest--;
            if (rest < 0 && text.toString().endsWith("\r\n\r\n")) rest = length(text);
          }
        } catch (final SocketTimeoutException encrypted) {
          // These bytes have no end that this server knows.
        }
        final var parts = text.toString().split("\r\n\r\n", 2);
        final var lines = List.of(parts[0].split("\r\n"));
        final var fields =
            lines.stream().skip(1).map(line -> line.replaceFirst(": *", ": ")).sorted().toList();
        requests.add(lines.getFirst() + " " + fields + " " + parts[parts.length - 1].length());
        final var path = lines.getFirst().split(" ")[1];
        final var head = "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\na";
        final var answer =
            path.equals("/late") ? head : ANSWERS.getOrDefault(path, ANSWERS.get("/moved"));
        final var body =
            lines.getFirst().startsWith("HEAD") ? answer.split("(?<=\r\n\r\n)")[0] : answer;
        connection.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
        connection.getOutputStream().flush();
        if (path.equals("/late")) Thread.sleep(2500);
      } catch (final IOException | InterruptedException closed) {
        if (socket.isClosed()) return;
      }
    }
  }

  /** The client in Java and the one in C send the same requests and report the same results. */
  @Test
  void testSameClient() throws Exception {
    requireCurl();
    final var source =
        """
        program client;
        import io;
        import http;
        void show(HttpResult result) {
            io:println(case result of { Ok(response): `${response}`; Err(message): `Err ${message}`; });
        }
        const string URL = "http://127.0.0.1:%d";
        for path in ["/plain", "/names", "/moved", "/denied", "/broken", "/large", "/short", "/nothing",
            "/chunks", "/late", "/a%%20b/../c?d=[1]#e", "?q=1", "/\\u00e9"] {
            show(http:get(URL + path));
        }
        for method in ["GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "odd", "CONNECT", "", "A B",
            "GET / HTTP/1.1\\r\\nX: y\\r\\n\\r\\n", "G\\u0000"] {
            show(http:request(method, URL + "/plain", {}, ""));
            show(http:request(method, URL + "/plain", {}, "b\\u0000\\u00e9"));
        }
        for name in ["X-One", "accept", "Content-Type", "user-agent", "Host", "content-length", "Expect", "",
            "A B", "A:", "X\\r\\nY", "\\u00e9"] {
            show(http:request("POST", URL + "/plain", {name: "v w"}, "b"));
        }
        for value in ["", " ", " a ", "a\\r\\nB: c", "\\u0000", "\\u00e9", "a\\tb"] {
            show(http:request("GET", URL + "/plain", {"X-Two": value}, ""));
        }
        show(http:request("HEAD", URL + "/large", {}, ""));
        show(http:post(URL + "/plain", ""));
        show(http:post(URL + "/plain", "x"));
        show(http:get("http://user:word@127.0.0.1:%d/plain"));
        show(http:get("https://127.0.0.1:%d/plain"));
        show(http:get("http://127.0.0.1:1/"));
        show(http:get("http://unknown.invalid/"));
        show(http:get("http://other.example/"));
        """;
    final var environment =
        Map.of(
            "SAFE_NET_ALLOW", "127.0.0.1,unknown.invalid",
            "SAFE_LIMITS", "httpResponse=100,httpTimeout=2");
    try (var executor = Executors.newFixedThreadPool(2)) {
      final var java = executor.submit(() -> exchange(Target.JVM, environment, source));
      final var other = executor.submit(() -> exchange(Target.C, environment, source));
      assertEquals(java.get(), other.get());
      assertTrue(java.get().contains("Err request timed out: http://127.0.0.1:PORT/late"));
    }
  }

  /** The output of a client, and then the requests that the server received from it. */
  private String exchange(
      final Target target, final Map<String, String> environment, final String source)
      throws Exception {
    final var requests = Collections.synchronizedList(new ArrayList<String>());
    try (var socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
      final var server = new Thread(() -> answers(socket, requests));
      server.setDaemon(true);
      server.start();
      final var port = socket.getLocalPort();
      final var place = Files.createDirectory(directory.resolve(target.name()));
      final var output = target.run(place, environment, source.formatted(port, port, port));
      // An attempt to use TLS reaches the server as bytes that differ each time, and the client in
      // Java can repeat a GET that got no answer.
      final var sent =
          requests.stream()
              .filter(request -> request.contains("HTTP/1.1") && !request.contains("/nothing"))
              .toList();
      return (output + "\n" + String.join("\n", sent)).replace(":" + port, ":PORT");
    }
  }

  /**
   * A free port for a server. It is below the ports that the system gives to clients, because a
   * client that gets the port of the server cannot connect to it. Call this before another thread
   * starts a process, which would keep the port open for a moment.
   */
  private static int port() throws IOException {
    while (true) {
      try (var socket = new ServerSocket(ThreadLocalRandom.current().nextInt(10000, 30000))) {
        return socket.getLocalPort();
      } catch (final BindException used) {
        // Try another one.
      }
    }
  }

  /** Everything that a server answers, or "reset". The first request waits until it has started. */
  private static String ask(final int port, final String request) throws Exception {
    try (var socket = connect(port)) {
      socket.setSoTimeout(5000);
      socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
      return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    } catch (final SocketException reset) {
      return "reset";
    }
  }

  private static Socket connect(final int port) throws Exception {
    for (int attempt = 0; attempt < 400; attempt++) {
      try {
        return new Socket("127.0.0.1", port);
      } catch (final ConnectException starting) {
        Thread.sleep(50);
      }
    }
    throw new IllegalStateException("no server on port " + port);
  }

  private static final List<String> REQUESTS =
      List.of(
          "GET / HTTP/1.1\r\nHost: h\r\n\r\n",
          "POST /a?b=%20 HTTP/1.1\r\nHost: h\r\nContent-Length: 3\r\n\r\na\u00c3\u00a9",
          "HEAD / HTTP/1.1\r\n\r\n",
          "GET / HTTP/1.0\n\n",
          "GET / HTTP/1.1\r\nx-a:1\r\nX-A: 2\r\nx-a: 3\r\nnone\r\n: v\r\n\r\n",
          "GET /\u00ff HTTP/1.1\r\nA: \u00e9\r\n\r\n",
          "GET /zero HTTP/1.1\r\n\r\n",
          "GET /type HTTP/1.1\r\n\r\n",
          "GET /odd HTTP/1.1\r\n\r\n",
          "POST / HTTP/1.1\r\nContent-Length: abc\r\n\r\n",
          "POST / HTTP/1.1\r\nContent-Length: 2x\r\n\r\nab",
          "POST / HTTP/1.1\r\n Content-Length : +2 \t\r\n\r\nab",
          "POST / HTTP/1.1\r\nContent-Length: 99999999999999999999\r\n\r\n",
          "POST / HTTP/1.1\r\nContent-Length: -1\r\n\r\nabc",
          "GARBAGE\r\n\r\n",
          "GET  / HTTP/1.1\r\n\r\n",
          "\r\n\r\n",
          "GET /\u0000x HTTP/1.1\r\n\r\n",
          "GET / HTTP/1.1\r\nA: b\u0000c\r\n\r\n",
          "GET /split HTTP/1.1\r\n\r\n",
          "GET /key HTTP/1.1\r\n\r\n");

  /**
   * A server gives the same answers on every target. An error in its handler ends only the request,
   * also if the handler has called more functions by then than the limit permits in total.
   */
  @Test
  void testSameServer() throws Exception {
    require(CBuildDriver.resolveCompiler(), "--version");
    final var source =
        """
        program server;
        import io;
        import std;
        import http;
        int need(int n) { assert n > 3; return n; }
        int down(int n) decreases(n) { return if (n <= 0) then 0 else down(need(n) - 1) + 1; }
        Response act(Request r) {
            return case r.path of {
                "/zero": http:response(200, "a\\u0000b");
                "/type": http:response_with(404, "\\u00e9", {"Content-Type": "text/html", "X-Z": "1"});
                "/odd": http:response(299, "");
                "/split": http:response_with(200, "x", {"A": "b\\r\\nC: d"});
                "/key": http:response(200, r.headers["none"]);
                "/deep": http:response(200, `${down(9)}`);
                _: http:response(200, `${r.method} ${r.path} ${r.headers} ${r.body}`);
            };
        }
        const int end = std:time() + 60000;
        int total = 0;
        for port in [%d, %d] {
            http:serve_until(port, act, fn(n) -> n >= %d || std:time() > end);
            total = total + 1;
        }
        io:println(total);
        http:serve_until(%d, act, fn(n) -> std:time() > end);
        io:println("not reached");
        """;
    final var requests = new ArrayList<>(REQUESTS);
    for (int i = 0; i < 9; i++) requests.add("GET /deep HTTP/1.1\r\n\r\n");
    requests.add(REQUESTS.getFirst());
    final var targets = List.of(Target.INTERPRETER, Target.VM, Target.JVM, Target.C);
    final var ports = new ArrayList<Integer>();
    for (int i = 0; i < 2 * targets.size(); i++) ports.add(port());
    try (var executor = Executors.newFixedThreadPool(2 * targets.size());
        var taken = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      final var results = new ArrayList<Future<String>>();
      for (final var target : targets) {
        final var first = ports.removeLast();
        final var second = ports.removeLast();
        final var place = Files.createDirectory(directory.resolve(target.name()));
        final var program = source.formatted(first, second, requests.size(), taken.getLocalPort());
        final var output = executor.submit(() -> target.run(place, "depth=20", program));
        results.add(
            executor.submit(
                () -> {
                  final var answers = new StringBuilder();
                  for (final var port : List.of(first, second)) {
                    for (final var request : requests) {
                      answers.append(ask(port, request)).append("\n--\n");
                    }
                  }
                  return answers + TRACE.matcher(output.get()).replaceAll("");
                }));
      }
      final var expected = results.getFirst().get();
      assertTrue(expected.contains("\n2\n"), expected);
      assertTrue(
          expected.endsWith("http:serve failed: cannot listen on port " + taken.getLocalPort()),
          expected);
      for (int i = 1; i < targets.size(); i++) {
        assertEquals(expected, results.get(i).get(), targets.get(i).name());
      }
    }
  }

  /** The calls of a request that fails do not count for the next one, also if they are lambdas. */
  @Test
  void testDepthAfterErrors() throws Exception {
    require(CBuildDriver.resolveCompiler(), "--version");
    final var source =
        """
        program server;
        import io;
        import std;
        import http;
        const int end = std:time() + 60000;
        int need(int n) { assert n > 3; return n; }
        fn(int) -> int check = fn(int n) -> need(n);
        fn(Request) -> Response act = fn(Request r) -> http:response(200, `${check(std:len(r.path))}`);
        http:serve_until(%d, act, fn(int n) -> n >= 10 || std:time() > end);
        io:println("stopped");
        """;
    for (final var target : List.of(Target.INTERPRETER, Target.VM, Target.JVM, Target.C)) {
      final var port = port();
      final var place = Files.createDirectory(directory.resolve(target.name()));
      try (var executor = Executors.newSingleThreadExecutor()) {
        final var output =
            executor.submit(() -> target.run(place, "depth=9", source.formatted(port)));
        for (int i = 0; i < 9; i++) {
          assertTrue(ask(port, "GET / HTTP/1.1\r\n\r\n").contains(" 500 "), target.name());
        }
        assertTrue(ask(port, "GET /abc HTTP/1.1\r\n\r\n").contains(" 200 "), target.name());
        assertTrue(output.get().endsWith("stopped"), target.name());
      }
    }
  }

  /** A handler that calls {@code exit} ends the program, compared to one with an error. */
  @Test
  void testExitInHandler() throws Exception {
    require(CBuildDriver.resolveCompiler(), "--version");
    final var source =
        """
        program server;
        import io;
        import std;
        import http;
        const int end = std:time() + 60000;
        Response act(Request r) { io:println("bye"); std:exit(0); return http:response(200, r.path); }
        http:serve_until(%d, act, fn(n) -> n >= 1 || std:time() > end);
        io:println("not reached");
        """;
    for (final var target : List.of(Target.INTERPRETER, Target.VM, Target.JVM, Target.C)) {
      final var port = port();
      final var place = Files.createDirectory(directory.resolve(target.name()));
      try (var executor = Executors.newSingleThreadExecutor()) {
        final var output =
            executor.submit(() -> target.run(place, "depth=20", source.formatted(port)));
        ask(port, REQUESTS.getFirst());
        assertEquals("bye", output.get(), target.name());
      }
    }
  }

  /** A client that resets the connection before it has read the answer does not end the server. */
  @Test
  void testLostClient() throws Exception {
    require(CBuildDriver.resolveCompiler(), "--version");
    final var source =
        """
        program server;
        import io;
        import std;
        import http;
        const int end = std:time() + 60000;
        const string BODY = large();
        string large() { string s = "x"; for i in 1..22 { s = s + s; } return s; }
        int rest(int until) { while (std:time() < until) bound (1000000000) { std:time(); } return 0; }
        Response act(Request r) {
          rest(std:time() + 300);
          return http:response(200, BODY + r.path);
        }
        http:serve_until(%d, act, fn(n) -> n >= 2 || std:time() > end);
        io:println("stopped");
        """;
    for (final var target : List.of(Target.INTERPRETER, Target.C)) {
      final var port = port();
      final var place = Files.createDirectory(directory.resolve(target.name()));
      try (var executor = Executors.newSingleThreadExecutor()) {
        final var output =
            executor.submit(() -> target.run(place, "depth=20", source.formatted(port)));
        try (var socket = connect(port)) {
          socket.getOutputStream().write(REQUESTS.getFirst().getBytes(StandardCharsets.UTF_8));
          Thread.sleep(100);
          socket.setSoLinger(true, 0); // Closing resets the connection.
        }
        assertEquals((1 << 22) + 1, ask(port, REQUESTS.getFirst()).split("\r\n\r\n")[1].length());
        assertEquals("stopped", output.get(), target.name());
      }
    }
  }

  /** What a target adds to an error: its name, or the trace of Java. */
  private static final Pattern TRACE =
      Pattern.compile(
          "Interpreter Error: |Bytecode Error: |Exception in thread \\S+ \\S+: |\n\t?(at|Caused by|\\.\\.\\.).*");

  /** The first line of the answer to a request, or "closed". */
  private static String answer(final int port, final String request) throws Exception {
    for (int attempt = 0; ; attempt++) {
      try (var socket = new Socket("127.0.0.1", port)) {
        socket.setSoTimeout(5000);
        socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
        final var reader =
            new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        final var line = reader.readLine();
        return line == null ? "closed" : line;
      } catch (final ConnectException starting) {
        if (attempt == 100) throw starting;
        Thread.sleep(50);
      }
    }
  }

  /** The same requests get the same answers from a server in Java and in C. */
  @ParameterizedTest
  @EnumSource(names = {"INTERPRETER", "C"})
  void testServerLimits(final Target target) throws Exception {
    require(CBuildDriver.resolveCompiler(), "--version");
    final var port = port();
    final var source =
        """
        program server;
        import http { serve_until, response, Request, Response };
        http:serve_until(%d,
            fn(request) -> http:response(200, "ok"),
            fn(count) -> count >= 9);
        """
            .formatted(port);
    final var limits =
        "serverBody=10,serverHeaders=3,serverHeaderSize=60,serverLine=40,serverTimeout=1";
    final var output = new AtomicReference<String>();
    final var runner =
        new Thread(
            () -> {
              try {
                output.set(target.run(directory, limits, source));
              } catch (final Exception exception) {
                output.set(exception.toString());
              }
            });
    runner.setDaemon(true);
    runner.start();
    if (target == Target.C) {
      final var binary = directory.resolve("program");
      for (int i = 0; i < 400 && !Files.exists(binary); i++) Thread.sleep(50);
    }
    final var good = "HTTP/1.1 200 OK";
    final var large = "HTTP/1.1 413 Payload Too Large";
    final var headers = "HTTP/1.1 431 Request Header Fields Too Large";
    final var first = "POST / HTTP/1.1\r\n";
    assertEquals(good, answer(port, first + "Content-Length: 10\r\n\r\n0123456789"));
    assertEquals(large, answer(port, first + "Content-Length: 11\r\n\r\n"));
    assertEquals(good, answer(port, first + "A: 1\r\nB: 1\r\nC: 1\r\n\r\n"));
    assertEquals(headers, answer(port, first + "A: 1\r\nB: 1\r\nC: 1\r\nD: 1\r\n\r\n"));
    final var text = "x".repeat(30);
    assertEquals(headers, answer(port, first + ("A: " + text + "\r\n").repeat(2) + "\r\n"));
    assertEquals(good, answer(port, first + "A: " + "x".repeat(36) + "\r\n\r\n"));
    assertEquals(headers, answer(port, first + "A: " + "x".repeat(38) + "\r\n\r\n"));
    // A client that stops in the headers or in the body gets no answer.
    for (final var part : List.of(first, first + "Content-Length: 5\r\n\r\n123")) {
      final var start = System.nanoTime();
      assertEquals("closed", answer(port, part));
      assertTrue(System.nanoTime() - start < 2_800_000_000L);
    }
    runner.join(5000);
    assertEquals("", output.get());
  }
}
