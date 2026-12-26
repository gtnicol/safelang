# SAFE WebAssembly Backend

This document describes the WebAssembly backend (`compiler/wasm/`). It compiles a SAFE program to one or more `.wasm`
modules that run on a WASI runtime such as [wasmtime](https://wasmtime.dev/), linked at load time against a committed C
runtime module.

> **CLI invocation.** Examples use a short `safe <subcommand>` form for readability. The actual command is
> `java -jar target/safe-lang-1.0.0-cli.jar <subcommand>`; alias `safe` to that in your shell if you want the
> short form to work literally.

## Commands

| Command                   | Input       | Output             | Description                                       |
|---------------------------|-------------|--------------------|---------------------------------------------------|
| `safe wasm file.safe`     | Source code | `file.wasm` + deps | Compile to WebAssembly modules                    |
| `safe test --wasm tests/` | Test files  | stdout             | Run the SAFE test suite through the WASM backend  |

```bash
# Compile to WebAssembly
safe wasm examples/fibonacci.safe
# Emits: fibonacci.wasm, safe_wasm_builtins.wasm, and one fibonacci.<module>.wasm per imported module.
# Prints the exact wasmtime command to run it, e.g.:
#   wasmtime run --preload builtins=.../safe_wasm_builtins.wasm \
#                --preload io=.../fibonacci.io.wasm --dir /tmp --dir . fibonacci.wasm

# Run the test suite through the WASM backend
safe test --wasm tests/
```

`safe wasm` prints the precise `wasmtime` command to run the result — built through the same code path the test runner
uses, so the displayed command matches the actual invocation.

---

## Pipeline

```
Source (.safe) → Lexer → Parser → AST
                                    │
                                    ▼
                             WasmPipeline           (per-module compile + link plan)
                                    │
                                    ▼
                             WasmCompiler            (AST → one .wasm module)
                                    │
                                    ▼
                  WasmModule / WasmBinaryWriter      (serialize .wasm bytes)
                                    │
                                    ▼
        file.wasm + file.<module>.wasm + safe_wasm_builtins.wasm + __closures
                                    │
                                    ▼
              wasmtime run --preload ... (links modules at load time)
```

CLI wiring: `SafeMain` (`wasm` command) → `SafeRuntime.wasm` → `WebAssemblyCompilerService` → `WasmPipeline` →
`WasmCompiler`.

---

## Design

### Multi-module, linked at load time

Unlike the C and JVM backends (single output), the WASM backend emits **several** modules and links them with wasmtime
`--preload`:

- `file.wasm` — the main program; exports `_start`.
- one `file.<module>.wasm` per imported module (e.g. `file.io.wasm`); exports its public functions. Each program has its own, because a module
  only contains what its program uses.
- `safe_wasm_builtins.wasm` — the C runtime (see below); every module imports its memory and functions.
- a shared `file.__closures.wasm` module — exports the funcref `__table` with the functions of all closures, so that every module can call them.

All modules share one linear memory (imported from the builtins module), which is how values flow between them.

### Value representation: tagged `i64`

Every SAFE value is an `i64`, whose last four bits tell what it is (`WasmRuntime`, and the same rules in `safe_wasm_builtins.c`):

| Last bits     | Value                                                                                    |
|---------------|------------------------------------------------------------------------------------------|
| 0             | an `int` of 60 bits, in the other bits                                                   |
| 13            | a `uint` of 60 bits                                                                      |
| 3, 4, 11, 12  | a `float`, whose bits are rotated left by four: all sizes from 2^-255 up to 2^257        |
| 1             | the address of a counted block with any other number, or `void` if there is no address  |
| 2             | a `boolean`                                                                              |
| the others    | the address of a string, list, map, set, enum value, struct, closure or `bytes`          |

Numbers are therefore exact, with 64 bits, and only unusual ones need memory. A number that fits into a value is never a block, so
two ints with different bits are different. An address points to a block with the same `SAFEHeader` as on the C target.

### Ownership and copy on write

A variable, field, element or capture holds its own reference to its value, and a block is written to in place only when
its count is 1. `safe_own` copies it otherwise, and `safe_own_at` does the same for each level of a nested write.

- A parameter is borrowed from the caller, unless the function writes to it (also in a default value) or it has a default value. Such a parameter is
  handed over, and the callee releases it (`WasmCompiler.takes`).
- An expression leaves a reference for its user to release, unless it reads a local variable or a field of one
  (`WasmCompiler.borrows`).
- Loop variables own their value. Pattern variables, lambda parameters and captures borrow, and take a reference for the
  scope if the body writes to them.
- `x = append(x, v)` and `x = f(x)` take the value out of `x` first, so an unshared list grows in place (`Handover`).

### Generated WASM calls into a C runtime

Memory, strings, collections, numbers that do not fit into a value, printing and files are the work of
**`safe_wasm_builtins.wasm`**, which is compiled from `src/main/resources/safe_wasm_builtins.c`. `WasmHostBuiltins` lists its functions,
and a module imports those that it uses. They take and return values.

Most of this code is shared with the C target, so that both give the same results: `safe_builtins.h`, `safe_text.h`, `safe_regex.h`,
`safe_math.h`, `safe_unicode.h`, `safe_policy.h`, `safe_refcount.h`, `safe_collector.h` and `safe_common.h`.

`WasmBinaryEmitter` emits instructions for operators on numbers whose type is known, with a call for results that do not fit. For all
others it calls `safe_operate`, which follows the rules of `SAFEValue`.

### WASI for the outside world

I/O and platform services go through WASI (`wasi_snapshot_preview1`): `fd_write`/`fd_read` for stdout/stderr/stdin,
`proc_exit` for termination, plus `clock_time_get`, `random_get`, `args_get`, and `environ_get`. The displayed run
command mounts `/tmp` and the current directory (`--dir`) so file I/O works.

---

## The committed runtime: `safe_wasm_builtins.wasm`

The compiled runtime module is **committed to the repository** at `src/main/resources/safe_wasm_builtins.wasm`, so a
normal `mvn compile` / `mvn test` / `mvn package` does **not** require clang or a WASI sysroot. It is bundled in the jar
and extracted next to the output modules (`SafeMain.extractWasmBuiltins`) at compile time.

Recompile it when changing `safe_wasm_builtins.c` or a header that it includes:

```bash
mvn compile -Dbuild.wasm=true     # activates the build-wasm-builtins profile
```

That profile runs `scripts/compile_builtins.sh`, which locates a WASI sysroot and a `wasm32`-capable clang and invokes
clang with `--target=wasm32-wasip1`, no startfiles/default libs, and explicit memory/stack/global-base linker settings,
producing the `.wasm` runtime.

---

## Components

| File                        | Responsibility                                                                       |
|-----------------------------|--------------------------------------------------------------------------------------|
| `WasmPipeline`              | Per-module compilation + multi-module link plan; builds the wasmtime command; runs it. |
| `WasmCompiler`              | The compiler: walks the AST and emits one WASM module (two-pass: register, then emit). |
| `WasmModule` / `WasmBinaryWriter` | Assemble and serialize a complete `.wasm` module (types, imports, funcs, memory, …). |
| `WasmRuntime`               | How values and memory look.                                                           |
| `WasmCompilationState` / `WasmEmit` | The state of one compilation; short sequences of instructions.                |
| `WasmHostBuiltins`          | The functions of `safe_wasm_builtins.wasm`, and which one a builtin calls.            |
| `TypeRegistry`              | The numbers of structs, enums and variants, and their names for printing.             |
| `WasmBinaryEmitter`         | Lower binary expressions (short-circuit, string concat/eq, membership, numeric/bitwise). |
| `WasmObjectCompiler` / `WasmCaseCompiler` | Structs and access to fields; pattern matching.                         |
| `WasmLambdaCompiler` / `WasmLambdaPlanner` | Compile lambda bodies and plan closure capture.                       |
| `safe_wasm_builtins.c` / `.wasm` | C runtime source and the committed compiled module.                              |

---

## Modules and builtins

Each imported module compiles to its own `.wasm`, exporting its public functions; the main program imports them and
wasmtime links everything via `--preload`. `BuiltinRegistry` remains the single source of truth for builtins; the WASM
backend calls their C implementations in `safe_wasm_builtins.wasm`.

A closure is called through the table in the shared `__closures` module, with any number of parameters.

Module functions that the program cannot reach are left out before code generation (`analyzer/Reach`), so a build needs
permission only for the builtins that remain.

---

## Default values

The caller passes void for a missing argument, and the callee replaces it by the default value. It does so before the parameter gets its name in the
scope, so a default value sees only the parameters before its own. The call has been counted by then (`WasmCompiler.descend`), as on all targets.

---

## Contracts and `decreases`

Contracts are enforced in `WasmCompiler.emitFunctionBody` and trap on violation (a trap is terminal):

- `requires` is evaluated before the body; if false, it calls the runtime trap with a descriptive message.
- `ensures` binds the return value to a `result` local and is evaluated after the body, in a scope with the parameters only.
- `decreases(expr)` uses a per-function mutable global holding the in-flight measure. On entry it saves the parent's
  measure, evaluates the new measure, rejects negatives, and — if a parent call is active — requires a strict decrease;
  on return it restores the parent's measure. A sentinel of `-1` marks "no parent call" (distinct from a valid measure of
  `0`). This matches the interpreter, VM, and JVM backends.

---

## Limitations

- `OS` and `PLATFORM` are `wasi`, `ARCH` is `wasm32` and `OS_VERSION` is `preview1` (`Host.WASI`), because a module cannot ask for its machine.
- `std:exit` works with a status up to 125. wasmtime refuses higher ones and ends with 1.
- `http` and `system` are not available, because WASI has neither. A program that reaches them does not compile.
