# SAFE C Backend

This document describes the C code-generation backend (`compiler/c/`). It lowers a SAFE program to a single,
self-contained C source file and — via the host C compiler — to a native executable.

> **CLI invocation.** Examples use a short `safe <subcommand>` form for readability. The actual command is
> `java -jar target/safe-lang-1.0.0-cli.jar <subcommand>`; alias `safe` to that in your shell if you want the
> short form to work literally.

## Commands

| Command                   | Input       | Output          | Description                                         |
|---------------------------|-------------|-----------------|-----------------------------------------------------|
| `safe compile file.safe`  | Source code | `file.c`        | Emit self-contained C source                        |
| `safe build file.safe`    | Source code | native binary   | Emit C, then invoke the host C compiler             |
| `safe test --native tests/` | Test files | stdout         | Run the SAFE test suite through the C backend       |

```bash
# Emit C source only
safe compile examples/fibonacci.safe          # writes fibonacci.c

# Emit C and compile to a native binary
safe build examples/fibonacci.safe
./fibonacci

# Run the native test suite through the C backend
safe test --native tests/
```

`build` writes the `.c` file, places the runtime headers beside it (see below), and compiles. The generated C
`#include`s `safe_runtime.h`, which the compiler resolves relative to the source file's directory.

---

## Pipeline

```
Source (.safe) → Lexer → Parser → AST
                                    │
                                    ▼
                            CCodeGenerator         (AST → self-contained C source)
                                    │
                                    ▼
                              .c source file        (#include "safe_runtime.h")
                                    │
                                    ▼
                             CBuildDriver           (spawns gcc/clang)
                                    │
                                    ▼
                            Native executable
```

CLI wiring: `SafeMain` (`compile`/`build`) → `SafeRuntime.compile` / `SafeRuntime.build` → `CCompiler` (codegen) and
`CBuildDriver` (native build).

---

## Design

### One self-contained C file

`CCodeGenerator` (`ASTVisitor<String>`) emits the whole program — all user functions, every reached module function,
type and enum definitions, globals, and `main` — into a **single** `.c` file. Imported module declarations are flattened
into that one translation unit at compile time; there are no separate compilation units. The only external dependency is
the header-only runtime, `safe_runtime.h` and the headers it includes, which `SafeMain.extractRuntime` writes next to the
generated source.

### The C runtime: a tagged `SAFEValue` model

Heap values carry an 8-byte `SAFEHeader` (reference count, kind, size class, and a `meta` word used for element kind or a
heap-field bitmap). SAFE types map onto C types as follows:

| SAFE type      | C type                                  |
|----------------|-----------------------------------------|
| `int`          | `int64_t`                               |
| `uint`         | `uint64_t`                              |
| `float`        | `double`                                |
| `string`       | `char*`                                 |
| `boolean`      | `bool`                                  |
| `list<T>`      | `SAFEList*`                             |
| `map<K,V>`     | `SAFEMap*`                              |
| `set<T>`       | `SAFESet*`                              |
| tuple          | `SAFETuple` (stack value)               |
| `fn(...)`      | `SAFEClosure*` (heap-boxed for capture) |
| union `T\|U`   | `SAFEGeneric` (type description plus slot, like `?T`) |

`SAFEList`/`SAFEMap`/`SAFESet` are runtime structs; maps preserve insertion order. The type mapping is done by
`CTypeMapper`; element/return types are inferred by `CTypeInferer`.

### Reference counting, not GC

The runtime (`safe_refcount.h`) uses deterministic reference counting: a fresh allocation starts at `refs = 1`;
typed containers hold a reference to each heap element and release it on disposal. When a count reaches zero, `safe_dispose`
releases children and frees the block. A small collector reclaims cycles.

### Strings

A string is a `char*` to the characters of a block: length, room, `SAFEHeader`, characters, zero byte. C functions such as `strlen` can read
it, and `safe_string_len` returns the length without a search. Strings are counted and shared like lists, also as keys and values of maps. A
literal is a static block that needs no counting, and equal literals share one. A plain C literal has no header, so it must never be used as a
value of the program.

A string that is shared never changes. `s = s + x` extends the text in place if nothing else refers to it and `x` does not mention `s`. The
room grows by half, so building a text takes time in proportion to its length.

### Ownership and copy on write

`COwnership` applies one rule: every place that keeps a value (a variable, field, element, argument, capture or result)
holds its own reference to each block the value names. A block can therefore be written to in place exactly when its count
is 1. Before a write, `safe_own` returns the block itself in that case and a shallow copy otherwise. A nested write such as
`a[i][j] = v` does this for each level from the root down.

- A call passes one reference per argument, and the callee releases its parameters at every exit.
- Loop variables, pattern variables, lambda parameters and unpacked captures borrow. If the body writes to one, it
  takes a reference first and drops it when the scope ends.
- `x = append(x, v)` and `x = f(x)` hand over the reference `x` holds, so an unshared list grows in place.
- A temporary that is only read is released after the read: an operand, an argument of a builtin, the subject of a `case`, the
  source of an index or field access, or a call used as a statement.
- A closure stores the captures that are counted first, and its header holds their number.
- The variables at the top level of the program are not released when it ends.

### Host-compiler resolution and flags

`CBuildDriver` is the single source of truth for native builds. It resolves the compiler as `safe.cc` system property →
`SAFE_CC` environment variable → `gcc`, so you can point it at `clang`, `cc`, or a cross-compiler. The invocation is:

```
<compiler> -O2 -o <binary> <source.c> -lm
```

stdout and stderr are merged and captured; a non-zero exit raises an error that includes the compiler output. Both
`safe build` and the `--native` test runner route through this one method so their behavior cannot drift.

---

## Components

| File                  | Responsibility                                                                         |
|-----------------------|----------------------------------------------------------------------------------------|
| `CCodeGenerator`      | The compiler: `ASTVisitor<String>` lowering the whole program to one C file.            |
| `CCompiler`           | `SafeCompiler` adapter: drives codegen, writes the `.c` file, extracts runtime headers. |
| `CBuildDriver`        | Resolves the host compiler and invokes it; single source of truth for native builds.    |
| `CTypeMapper`         | Maps SAFE types to C types.                                                             |
| `CTypeInferer`        | Infers expression/return types for code generation.                                    |
| `CEnumGenerator`      | Emits enum tag/union types and per-variant constructors.                                |
| `CBuiltinResolver`    | Translates builtins to runtime calls (`print`, `len`, `str`, string/collection/math, file I/O). |
| `CFormatResolver`     | Chooses `printf` format specifiers from inferred types.                                  |
| `CCollectionEmitter`  | Emits list/map/set literal construction with element boxing.                            |
| `CForCompiler` / `CCaseCompiler` / `CIndexCompiler` / `CCallCompiler` / `CLambdaCompiler` | Lower for-loops, case expressions, indexing, calls, and lambdas. |
| `COwnership`          | Decides who holds each reference, and emits retains, releases and hand-overs.            |
| `CTypes`              | Reads and compares types by name; finds type variables in them.                         |
| `CGenerics`           | Converts values into and out of type variables, and emits the type descriptions.        |
| `CBoxing`             | Boxes/unboxes scalars for storage in generic containers.                                |
| `CNameMangler`        | Mangles module + function names into C identifiers.                                     |
| `safe_runtime.h`      | Header-only C runtime. Most of the headers that it includes are shared with the WASM target. |

---

## Modules and builtins

Imported modules are flattened into the single output file. Module functions are forward-declared and emitted on demand
when referenced; module types, enums, and constants are compiled in as needed. Selective imports filter which symbols are
pulled in. Names are mangled (module + symbol) by `CNameMangler` to avoid collisions.

Module functions that the program cannot reach are left out before code generation (`analyzer/Reach`), so a build needs
permission only for the builtins that remain.

### Host access of a native program

A native program reads `SAFE_FS_ROOT`, `SAFE_NET_ALLOW`, `SAFE_EXEC_ALLOW` and `SAFE_SERVE_BIND` when it starts. A list that is set
but empty permits nothing. `SAFE_LIMITS` changes the limits of the program, for example
`SAFE_LIMITS=size=200000000,execTimeout=60`. The struct `safe_policy` in `safe_runtime.h` holds all of this, like `HostPolicy` in Java. The
compiler has already checked the capabilities, so they are not in it. `SAFE_NET_ALLOW` compares whole host names. The HTTP client needs libcurl 7.63 or newer. It reads a URL with
curl's own parser, permits only `http` and `https`, checks the address when curl connects, and ignores proxy variables. An error in a handler of `http:serve` ends only that request:
`safe_fail` jumps back to the server (`SafeRescue`), which answers `500`. What the handler held then is not released.

### Collection element storage

List elements live in a `void*` slot, so value-typed elements are boxed. `CCollectionEmitter` heap-copies structs
(`SAFE_KIND_OBJECT`), non-recursive enums (`SAFE_KIND_ENUM`), and tuples (`SAFE_KIND_TUPLE`) into a pointer; recursive
enums are already pointers and stored directly; scalars are stored in the slot itself; strings, lists, maps, sets, and
closures are stored as their pointer. The readers — `CIndexCompiler` (indexing and assignment) and `CForCompiler`
(iteration) — mirror that layout, so `list<Point>`, `list<(int, string)>`, `list<Shape>`, and nested
`list<list<Point>>` construct, index, iterate, assign, and print correctly.

Builtins are translated to direct runtime calls by `CBuiltinResolver` — for example `print`/`println` become `printf`
with a format specifier chosen by `CFormatResolver`; `len`, `str`, `range`, the string and collection operations, the
math functions, and file I/O each map to a `safe_*` runtime function.

### Values of unknown type

A value of type `?T` is a `SAFEGeneric`: a pointer to a description of its type, and the value itself in the same form as in a list
slot. The generator writes one constant description (`safe_type__N`) for each type that the program moves into a type variable. It names
the type, its elements and, for structs and enums, the functions for text and equality.

- **Conversion** happens where a value moves between a known type and a type variable: arguments, results, fields, payloads and
  function values. `COwnership.own(node, type)` asks `CGenerics` for it. A function value gets an adapter (`__adapter_N`).
- **Collections** point to the description of their elements. A `list<int>` is passed as `list<?T>` without a copy. A
  collection holds boxed `SAFEGeneric` elements only if they have different types.
- **Operators** on generic values run in the runtime (`safe_generic_operate`, `safe_generic_equals`, `safe_generic_compare`) and follow
  `SAFEValue`, including its error messages. `src/test/c/generic.c` compares them with the interpreter.
- **Wrong types:** a value that leaves a type variable as another type than declared stops the program, for example with
  `Expected string but got int`. The other targets continue with the wrong value.

### Value stringification

`print`, `println`, `str`, and string interpolation render every value exactly as the interpreter's
`SAFEValue.asString` does. Scalars use `safe_string_val*` (floats via `safe_double_to_string`, which reproduces Java's
`Double.toString` — shortest round-tripping decimal, always with a fractional digit, scientific form outside
`[1e-3, 1e7)`). Scalar lists and ranges go through `safe_list_to_string`. Compound values — structs, enums, tuples,
maps, and nested lists — are rendered by **recursive stringifier functions generated on demand**: the code generator
emits one `safe_str__<type>` per compound type (the runtime cannot recover struct/enum layouts itself), each recursing
through its element/field types and joining the pieces with `safe_join`/`safe_concat`. Output matches the interpreter:
`Point { x: 3, y: 4 }`, `Shape.Circle(2.5)`, `(1, a)`, `{a: 1, b: 2}`, `[[1, 2], [3, 4]]`.

---

## Default values

For each number of arguments that a call can give, the generator emits a function that calculates the default values of the others and calls the real
one (`CCodeGenerator.partials`). For `int f(int m, int k = m)` this is

```c
static inline int64_t __default1_safe_user_f(int64_t m) {
    {
    int64_t k = m;
    return safe_user_f(m, k);
    }
}
```

A default value is therefore evaluated outside the caller, whose variables it cannot see or change. The function takes over its arguments and passes
them on. It counts as a call only while it calculates the default values, because the real function counts
itself. The check for NaN is in the real function too.

An initial value that reads an outer variable of the same name (`int n = n + 1`) is calculated into a temporary variable first, because C would
already see the new one.

---

## Contracts and `decreases`

Contracts compile to inline checks that abort the process on violation (a SAFE trap is terminal):

- `requires` is emitted after argument binding, before the body: `if (!(cond)) { fprintf(stderr, "Requires contract failed for function: ...\n"); exit(1); }`.
- The body is a block of its own, and a `return` is always its last statement. It stores the value in `__result__`. `ensures` is emitted after this
  block, so it sees the parameters and `result`, but not the variables of the body.
- `decreases(expr)` evaluates the measure into an `int64_t`, checks it is non-negative and **strictly less** than the
  previous measure on a per-function decreases stack, and pushes it; the entry is popped on every return path. This
  mirrors the interpreter, VM, and JVM backends.

A recursion guard (`safe_check_recursion`) additionally protects against native stack overflow.

---

## Known limitations

These are inherent to the C backend:

- **C keyword conflicts:** SAFE function names that match C keywords (e.g. `double`) cause C compilation errors.
- **Termination checker modulo rule:** a bare `n % k` is rejected as a decreasing argument, though
  `(decreasing_expr) % k` is accepted.

---

## Tests

- **`src/test/java/io/safelang/CCodeGenTests.java`** generates C, compiles it with the host compiler (guarded by a
  `gcc`-availability check), runs the binary, and asserts the output matches the interpreter byte-for-byte — covering
  hello-world, loops, arithmetic, pattern matching, while loops, collections, multi-module imports, and contracts.
- `ConformanceTests` runs the programs in `src/test/resources/conformance/` on all five targets and requires identical
  output. `CostTests` checks that sharing copies nothing, that writes and appends scale, and that memory stays steady.
- The full SAFE native suite (`tests/`) runs through this backend with `safe test --native tests/`; `TestRunner.runNative`
  generates the C, extracts the headers, builds via `CBuildDriver`, runs the binary, and parses its `[PASS]`/`[FAIL]`
  output.
