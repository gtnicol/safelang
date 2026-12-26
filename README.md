# SAFE

[![CI](https://github.com/gtnicol/safelang/actions/workflows/ci.yml/badge.svg)](https://github.com/gtnicol/safelang/actions/workflows/ci.yml)
[![License: BSD-3-Clause](https://img.shields.io/badge/License-BSD%203--Clause-blue.svg)](LICENSE)
[![Java 21+](https://img.shields.io/badge/Java-21%2B-orange.svg)](https://adoptium.net/)

**SAFE** (Simple Atomic Finite Expressions) is a small programming language designed to be practical for everyday
tasks while being amenable to formal verification and **guaranteed to terminate**. Every program SAFE accepts either
finishes or traps at runtime — it never silently loops.

SAFE ships with a complete toolchain: lexer, parser, tree-walking interpreter, bytecode compiler and stack-based VM,
C code generator (native binaries via `gcc`), a WebAssembly backend, assembler, and decompiler.

```safe
program hello;
import io;

io:println("Hello, World!");
```

## Why SAFE?

SAFE is not Turing-complete by design. Recursion and iteration are constrained so that termination is either proven
at compile time or enforced at runtime. This makes SAFE a good fit for:

- configuration logic and policy engines
- data transformations and ETL
- verified computations and sandboxed user scripts
- anywhere you need confidence that code always produces a result

### Termination model

SAFE uses a **two-tier** system:

1. **Static** — the `TerminationChecker` proves termination for recursion on parts of recursive enums and for functions
   that count down an `int`/`uint` parameter. The parameter must shrink on **every** recursive call, and a test that holds
   for all small values (such as `n <= 0`) must run before the call. Programs that pass have no runtime overhead. The rules
   are in [docs/introduction.md](docs/introduction.md#termination-guarantees).
2. **Runtime** — for functions the static checker cannot prove terminating, the user declares an explicit
   `decreases(expr)` clause. Every call evaluates the measure; the runtime traps if it does not strictly decrease.
   All five targets (interpreter, VM, JVM, C, WebAssembly) enforce `decreases` identically.

A `while` loop (`while (cond) bound (n) { ... }`) needs a bound, which is calculated once when the loop starts, and `for ... in`
loops iterate over finite collections or ranges. There is no unbounded `while(true)`. The one exception to termination is
`http:serve`, which answers requests until it is stopped. `http:serve_until` ends when its stop function says so.

## Build

Requires Java 21+ and Maven.

```bash
mvn clean package -DskipTests
```

The build produces two artifacts in `target/`:

- `safe-lang-1.0.0.jar` — the thin library jar (declares ANTLR as a dependency), for embedding the
  JSR-223 `ScriptEngine` in another project.
- `safe-lang-1.0.0-cli.jar` — a self-contained executable (`java -jar … <subcommand>`); this is the
  one the examples below use.

## Running programs

```bash
# Interpret
java -jar target/safe-lang-1.0.0-cli.jar run examples/hello.safe

# Bytecode pipeline
java -jar target/safe-lang-1.0.0-cli.jar bytecode examples/fibonacci.safe
java -jar target/safe-lang-1.0.0-cli.jar vm examples/fibonacci.safeb

# Native build via C
java -jar target/safe-lang-1.0.0-cli.jar build examples/fibonacci.safe
./examples/fibonacci

# Compile to WebAssembly
java -jar target/safe-lang-1.0.0-cli.jar wasm examples/fibonacci.safe
wasmtime examples/fibonacci.wasm          # or any WASI-capable runtime

# Assembly round-trip
java -jar target/safe-lang-1.0.0-cli.jar disassemble examples/fibonacci.safeb
java -jar target/safe-lang-1.0.0-cli.jar assemble file.safea

# Debugging aids
java -jar target/safe-lang-1.0.0-cli.jar tokens examples/hello.safe
java -jar target/safe-lang-1.0.0-cli.jar ast examples/hello.safe

# SAFE-native test runner
java -jar target/safe-lang-1.0.0-cli.jar test tests/
java -jar target/safe-lang-1.0.0-cli.jar test --native tests/
```

Useful flags: `--strict` / `--deterministic` (rejects programs that can use non-deterministic builtins
such as `time`, `rand`, file I/O, and the `http` / `system:exec` network/process builtins; also works with `vm`),
`--allow` / `--deny` (host capabilities — see below), and `--bytecode` / `--jvm` / `--native` /
`--wasm` (select the backend for the test runner).

### Capabilities (host-access sandboxing)

Dangerous builtins are gated by a **host capability policy** — `FILESYSTEM`, `NETWORK`, `PROCESS`,
`ENVIRONMENT`, `STDIN`. This is the *host-access* axis, orthogonal to `--strict`'s *determinism*
axis; a fully sandboxed embedding denies the relevant capabilities **and** runs strict.

- **Embedding is deny-by-default.** The JSR-223 `ScriptEngine` *and the entire programmatic
  `SafeRuntime` API* run untrusted code with **no** host capabilities — an embedder who forgets to
  pass a policy gets a sandbox, not the host. Give permissions explicitly:
  `engine.put("safe.capabilities", "filesystem,network")` (or `SafeRuntime.run(..., HostPolicy)`).
- **The command line permits everything by default** (a trusted local dev tool, via an explicit policy). Restrict with
  `--allow fs,net` (exactly those) or `--deny net,proc` (everything except those):
  `java -jar … run --deny net,proc app.safe`.
- **`.safeb` files from other people:** `vm` checks a file completely before it runs, and refuses one that is damaged or breaks a rule. Every loop
  ends, but a valid file can still run for a very long time. Files have format 6; compile programs again that have an older format. See
  [Checks](docs/assembler.md#checks).
- **Enforcement is at runtime** for the interpreter, bytecode VM, and JVM — so it protects the
  `.safeb` bytecode path that source-level `--strict` cannot — and at **compile time** for the
  self-executing AOT artifacts (native C `build`, JVM `jvm` jar, and **WASM**): a `jvm --deny net`
  jar / `wasm --deny fs` module physically cannot call the denied builtin. A denied call fails with
  a clear "capability denied" / "host not allowed" error.
- **Only reachable code needs permission.** A build for C, WASM or the JVM asks for a capability only if the
  program can reach a builtin that needs it. All functions of the program itself count as reachable. A function
  of a module counts if reachable code names it. On C and WASM the error names that function:
  `builtin 'exists' requires capability FILESYSTEM, used by 'csv:load'`.
- **SSRF guard:** the HTTP client permits only `http` and `https`. Without an allowlist it refuses every
  address that is not a public server: loopback, private, link-local and cloud metadata, reserved and
  documentation ranges, also inside an IPv6 address. An explicit `--net-allow` entry permits a trusted internal
  target. Native programs also check the address at the moment they connect. On the interpreter, the VM and the
  JVM, a DNS answer that changes between the check and the connection is not detected.
- **Deployed-artifact policy:** the JVM jar and the native binary read `SAFE_FS_ROOT`/`SAFE_NET_ALLOW`/
  `SAFE_EXEC_ALLOW`/`SAFE_SERVE_BIND` and [`SAFE_LIMITS`](#limits) from the environment, so an operator can confine a program without
  recompiling. `SAFE_NET_ALLOW` and `SAFE_EXEC_ALLOW` that are set but empty permit nothing. Native programs
  compare whole host names, without `*.suffix` and CIDRs.
- **WASM** reads `SAFE_FS_ROOT` and `SAFE_LIMITS`, if wasmtime gets them with `--env`.
- **No proxy in native programs:** they ignore `http_proxy` and similar variables.

#### Policy refinements (within a granted capability)

Capabilities are coarse on/off; an embedder can further constrain a *granted* capability:

| Refinement | CLI flag | Engine binding | Effect |
|------------|----------|----------------|--------|
| Filesystem root jail | `--fs-root <dir>` | `safe.fs.root` | All `file`/`binary` paths are confined under the root (`../`, absolute, and symlink escapes rejected). |
| HTTP egress allowlist | `--net-allow <hosts>` | `safe.net.allow` | The client may only reach the listed hosts / `*.suffix` / IPv4 CIDRs that contain all addresses of the host; others return `Err`. |
| Exec command allowlist | `--exec-allow <cmds>` | `safe.exec.allow` | `system:exec` may only run a listed `argv[0]`. |
| Env scrub | — | `safe.env.scrub` | Clear the child process environment before `exec`. |
| Server bind address | — | `safe.serve.bind` | `http:serve` bind address (default `127.0.0.1`, loopback-only). |

With no refinement set, a granted capability is unrestricted (so the trusted CLI is unchanged). The
`http:serve` default is **loopback-only** — a guest server is not exposed to the network unless the
embedder opens it up. The egress/jail/exec refinements are enforced on the interpreter/VM/JVM run
paths. A jar or native binary takes them from the environment variables above when it starts.

### WebAssembly backend

The compiled WASM runtime `src/main/resources/safe_wasm_builtins.wasm` is committed, so normal builds do **not**
require clang or a WASI sysroot. Recompile it only when modifying `src/main/resources/safe_wasm_builtins.c`:

```bash
mvn compile -Dbuild.wasm=true     # activates the build-wasm-builtins profile
```

The profile invokes `scripts/compile_builtins.sh`, which expects clang and a WASI sysroot (e.g.
`/opt/homebrew/share/wasi-sysroot` from Homebrew's `llvm` on macOS). Emitted `.wasm` modules target WASI and run
under any compliant runtime (`wasmtime`, `wasmer`, Node with `--experimental-wasi-unstable-preview1`, etc.).

## Testing

```bash
mvn test                         # full Java test suite
mvn test -Dtest=BuiltinTests     # a single class
```

The Java suite covers the lexer, parser, interpreter, bytecode compiler and VM, semantic analysis, builtins,
language and stdlib extensions, the JSR 223 scripting engine, binary/hash/bytes, on-disk key-value stores, and the
test runner.

The `tests/` directory holds SAFE-native tests written against the `test` stdlib module; they run through all three
execution backends.

## Repository layout

```
src/main/java/io/safelang/ Compiler and runtime (Java 21)
  parser/                  ANTLR grammar wrapper, AST builder
  ast/                     AST nodes (sealed interface, records)
  interpreter/             Tree-walking interpreter
  compiler/                C code generator and WebAssembly backend
  bytecode/                Bytecode compiler, VM, writer/reader, assembler, decompiler
  runtime/                 SAFEValue, Environment, BuiltinRegistry, file handles
  analyzer/                Semantic analysis, type resolver, purity, termination
  scripting/               JSR 223 (javax.script) integration

src/main/resources/        ANTLR grammar, WASM runtime sources, embedded C runtime
src/test/java/             JUnit test classes

stdlib/                    Standard library modules written in SAFE
examples/                  Example .safe programs (compiled artefacts are git-ignored; build on demand)
tests/                     SAFE-native test files using the test module
docs/                      Language introduction, opcode reference, assembler and backend docs (JVM, C, WASM)
scripts/                   Build helpers (e.g. WASM builtin compilation)
benchmarks/                Micro-benchmarks
```

## Language tour

Core types: `int`, `float`, `uint`, `string`, `boolean`, `void`, `bytes`, `list<T>`, `map<K,V>`, `set<T>`, tuples
`(int, string)`, union types `int|float`, generic type variables `?T`.

Highlights:

- Structs (`type`) and enums with associated data
- Pattern matching with `case ... of` and guard conditions
- Higher-order functions and lambdas (`fn(x) -> x + 1`)
- Bitwise operators, ranges with `step`, tuple destructuring
- String interpolation `` `Hello, ${name}!` ``
- `requires` / `ensures` contracts, `assert` statements, explicit `decreases` clauses
- Modules with `program` / `module` headers and selective imports

### A few flavours

**Iterative Fibonacci** (`examples/fibonacci.safe`):

```safe
program fibonacci;
import io;
import std;

int fib(int n) {
    int a = 0;
    int b = 1;
    int result = 0;
    for i in std:range(n) {
        result = a;
        int temp = a + b;
        a = b;
        b = temp;
    }
    return result;
}

for i in std:range(15) {
    io:println(fib(i));
}
```

**Contracts and assertions** (`examples/contracts.safe`):

```safe
int abs(int x)
    requires x > -100
{
    int result = if (x >= 0) then x else 0 - x;
    return result;
}

int clamp(int x, int lo, int hi)
    requires lo <= hi
{
    return if (x < lo) then lo
           else if (x > hi) then hi
           else x;
}

assert 1 + 1 == 2;
```

**Enums with associated data** (from `examples/tour.safe`):

```safe
enum Shape {
    Circle(float),
    Rect(float, float),
    Dot
}

string describe(Shape s) {
    return case s of {
        Circle(r):  `circle r=${r}`;
        Rect(w, h): `rectangle ${w}x${h}`;
        Dot:        "a dot";
    };
}
```

**Runtime termination via `decreases`** (`examples/decreases.safe`):

```safe
int gcd(int a, int b)
decreases(b) {
    return if (b == 0) then a else gcd(b, a % b);
}

int power(int base, int exp)
decreases(exp) {
    return if (exp <= 0) then 1 else base * power(base, exp - 1);
}
```

The measure must be a non-negative `int`/`uint` that strictly decreases on every recursive call — every backend
traps if it doesn't.

More samples live in [`examples/`](examples/): `tour.safe` (language overview), `file_io.safe`, `json_demo.safe`,
`xml_demo.safe`, `csv_demo.safe`, `interpolation.safe`, `maps.safe`, `visibility.safe`, and more.

## Documentation

- [`docs/introduction.md`](docs/introduction.md) — full language walkthrough, from hello-world through modules,
  contracts, and the termination model
- [`docs/assembler.md`](docs/assembler.md) — `.safea` assembly syntax, `.safeb` binary format, assembler and
  decompiler usage
- [`docs/opcodes.md`](docs/opcodes.md) — complete reference for every SAFE VM instruction
- [`docs/jvm-backend.md`](docs/jvm-backend.md) — the JVM bytecode backend: design, the `jvm` command, and the
  self-contained executable jar
- [`docs/c-backend.md`](docs/c-backend.md) — the C backend: design, the `compile`/`build` commands, and the
  self-contained C runtime
- [`docs/wasm-backend.md`](docs/wasm-backend.md) — the WebAssembly backend: design, the `wasm` command, multi-module
  linking, and the committed WASI runtime

## Standard library

Modules in `stdlib/` cover I/O, strings, collections, math, functional helpers, sorting, trees, stacks and queues,
files and paths, binary/bytes, hashing, JSON / XML / CSV, date-time, UUIDs, base64, environment variables, and
on-disk key-value stores (`btree`, `lsm`, `dbm`). The `test` module powers SAFE-native test files.

The `http` module provides an HTTP client (`get`, `post`, `request`) and a server (`serve`, `serve_until`,
`serve_tls`, `serve_until_tls` — the `*_until` forms take a `fn(int) -> boolean` stop predicate). The `system` module
runs child processes with `system:exec(["cmd", "arg"])` (argument list, no shell). These network/process builtins are
non-deterministic and **rejected under `--strict`**; they run on the interpreter, bytecode VM, JVM, and native C
backends (native HTTP needs libcurl 7.63 or newer; native TLS server needs OpenSSL), but not WASM.
A server with TLS also needs the `filesystem` permission, because it reads the files of the certificate and the key.

These builtins enforce resource limits, the same on every backend, that [can be changed](#limits): `system:exec` is bounded to 30 s
and 16 MiB of captured output per stream (a command that exceeds a limit is killed with its children). The call returns
when the command itself ends, even if a background child still runs. The command gets empty input, a command that does not
exist gives `Err`, and one that is ended by signal `n` has the exit code `128 + n`. The HTTP client has a 30 s deadline
and 32 MiB response cap and returns `Err` on a forbidden request header; the HTTP server caps request bodies (8 MiB →
`413`), headers (64 KiB / 100 → `431`), and per-connection read time (3 s, slowloris). An error in a handler, or a response header with a control character, gives the
client a `500`, a malformed request is dropped, and the server goes on. `http:serve` is single-threaded (its handler runs on the calling thread) and is
intended for **embedded/trusted** use, not a public DoS-hardened endpoint.

The JSR-223 engine wraps any `Error` that escapes as a `ScriptException`. The on-disk databases have a transparent block
cache for each handle.

### Limits

`Limits` says how much a program can use. All targets have the same limits, unless the table names an exception.

| Name | Limits | Default | Range |
|------|--------|---------|-------|
| `size` | bytes of a string (in UTF-8) or a `bytes` value | 64 MiB | 1024 to 1000000000 |
| `list` | elements of a list or a range | 10000000 | 1000 to 100000000 |
| `depth` | calls inside each other, also of lambdas and in default values | 256 | 1 to 5000 |
| `steps` | steps of one call that uses a regular expression | 10000000 | 1 to 1000000000 |
| `file` | bytes of a file that is read at once, or written before the file is closed (Java) | 64 MiB | 1 to 1000000000 |
| `execTimeout` | seconds for a command | 30 | 1 to 86400 |
| `execOutput` | bytes of each output stream of a command | 16 MiB | 1 to 1000000000 |
| `httpTimeout` | seconds for a request of the HTTP client | 30 | 1 to 86400 |
| `httpResponse` | bytes of a response to the HTTP client | 32 MiB | 1 to 1000000000 |
| `serverTimeout` | seconds that the HTTP server waits for a client to send more | 3 | 1 to 86400 |
| `serverBody` | bytes of the body of a request | 8 MiB | 1 to 1000000000 |
| `serverHeaders` | header lines of a request | 100 | 1 to 1000000000 |
| `serverHeaderSize` | bytes of all header lines | 64 KiB | 1 to 1000000000 |
| `serverLine` | bytes of one line of a request | 16 KiB | 1 to 1000000000 |

The environment variable `SAFE_LIMITS` changes them for the interpreter, the VM, a jar, a native program and WASM. A wrong
entry stops the program when it starts:

```bash
SAFE_LIMITS=size=200000000,execTimeout=60 java -jar app.jar
wasmtime --env SAFE_LIMITS=size=200000000 app.wasm
```

In Java, each program can have its own limits, also at the same time on different threads. They win over the variable:

```java
final var limits = Limits.defaults().toBuilder().size(200_000_000).execTimeout(Duration.ofSeconds(60)).build();
final var policy = HostPolicy.sandbox().toBuilder().limits(limits).build();
SafeRuntime.run(source, "program.safe", List.of(), false, List.of(), policy);

engine.put("safe.limits", limits);          // script engine
engine.put("safe.limits", "size=200000000"); // the same as text
limits.run(() -> call());                    // anything else on this thread, such as a class of the JVM target
```

- `file` also applies to pipes and devices, which have no size: reading stops at the limit. On WASM,
  wasmtime does not wait for the writer of a pipe, so its text can be empty.
- Text from a file, a command or a response is a string, so a larger `file`, `execOutput` or `httpResponse` can need a larger `size`.
- `file:sread` counts characters, but `file` counts bytes: text that needs more bytes gives `Err`.
- An `lsm` store reads at most 1024 bytes, one key or one value at once, so it needs a `file` of at least 1024 and of its largest key or value.
  `btree` and `dbm` read whole pages and need a `size` and a `file` of at least 4096.
- `depth` also needs a large enough stack. The command line and jars provide one. Java code that runs programs itself should do so on a
  thread with a stack of several megabytes: the normal one is enough for the default, but not for a much larger `depth`. If it ends, the program stops with an error.

## File extensions

| Extension | Contents                              |
|-----------|---------------------------------------|
| `.safe`   | SAFE source                           |
| `.safeb`  | Compiled bytecode (binary)            |
| `.safea`  | Bytecode assembly (human-readable)    |
| `.wasm`   | WebAssembly module                    |

## Entry point

`io.safelang.SafeMain` dispatches CLI subcommands to the appropriate pipeline stage.

## License

BSD 3-Clause — see [LICENSE](LICENSE) for the full text.
