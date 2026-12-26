# Changelog

## 1.0.0 (2026-12-26)

First tagged release. The entries describe what has changed since the source of 1 July 2026 (`bc2bc3b`).

### Upgrading

- **Compile `.safeb` files again.** The bytecode format is now 6, and older files are refused. `.safea` text needs `.version 6`, and
  `match_enum` names the enum and the variant.
- **`lsm` stores have a new table format.** Tables of earlier versions are refused. `lsm:create` fails if the directory already holds tables:
  use `lsm:open`.
- **Binary files written by Wasm builds cannot be read.** `binary:pack` and `binary:unpack` are now big-endian there too.
- **Values are never shared.** A write through an argument, a second variable or a captured variable does not change the original. Return
  the new value instead. A lambda starts from its captured values on every call.
- **The termination checker is stricter.** For an `int`, the test must hold for all small values: write `n <= 0`, not `n == 0`. Other functions need a
  `decreases` clause.
- **More errors instead of wrong results.** These stop the program: overflow of `int` and `uint` (a `uint` has 63 bits), a missing map key, NaN as an
  argument, and a `case` whose value is needed but that matches no branch. These do not compile: `%` with a float, `<` on strings, a statement after
  `return`, and a type that is unknown or private.
- **Characters are Unicode code points**, and regular expressions follow RE2. `strings:matches` searches in the text.
- **The Java API denies host access** unless it gets a policy. `SAFEValue` has no public setters.
- **Deployed programs:** `SAFE_NET_ALLOW` and `SAFE_EXEC_ALLOW` that are set but empty permit nothing. Native programs ignore proxy variables
  and need libcurl 7.63 for the HTTP client. Commands get empty input. A TLS server also needs the `filesystem` permission.
- **At most 256 calls inside each other** by default, instead of 1000. Set `SAFE_LIMITS=depth=1000` for programs that need more. `json` and `xml` accept
  64 levels of nesting.
- `base64:ordinal` and `base64:charcode` are gone.

### Added

- One set of limits for all targets: `Limits` in Java, `SAFE_LIMITS` in the environment. It covers sizes, call depth, files, commands and HTTP.
- `SAFE_FS_ROOT` works on Wasm.
- `lsm:has`. `lsm:scan` returns the entries of all tables in order, and `lsm:compact` merges all tables into one.
- `vm --strict` checks bytecode files.
- `vm`, `disassemble` and `assemble` check bytecode completely and refuse what is damaged or invalid.
- Generic values, unions, type aliases, type parameters and functions as values work on every target.
- Programs can import modules that declare types with the same name, such as `json` and `xml`.
- `xml` reads `<!DOCTYPE ...>` with its entities and default attributes, and names outside ASCII.

### Changed

- All five targets give the same results and errors. Numbers on Wasm are exact, and the math functions give the same bits everywhere.
- A program needs permission only for the builtins that it can reach. Errors name the function that uses a refused builtin.
- `--strict` looks at all code that a program can reach, and names the cause.
- `json:parse` and `xml:parse` accept only what their standards permit, and return `Err` for input that is nested too deeply.
- `btree` and `dbm` refuse an entry that is too large before they change anything: 4056 bytes for a key with its value, and 4048 for the key of a
  `btree`.
- Native programs free strings, collections and closures when nothing refers to them any more. Maps, sets and text that grows step by step are
  much faster on C.

### Fixed

- `lsm` could overwrite tables or read them in the wrong order, and lost empty values.
- `btree` and `dbm` failed with large entries, long chains and many pages.
- C and Wasm: use of freed memory, access outside of lists, and values that changed while an expression still used them.
- VM: a tail call could avoid the `decreases` check, so a program could run forever. `ensures` could read a wrong value.
- C: `collections:sort` put numbers in the wrong order. JVM: functions with more than 255 local variables gave wrong results.
- On Linux, the stack of the interpreter and of jars could end before the call depth was reached.
- `sorting:quicksort` no longer recurses once for each element of a sorted list.
- HTTP server on C: an error in a handler, a malformed request or a client that disconnects no longer ends it.
- `system:exec` returns when the command ends, and a timeout also stops its children.

### Security

- Paths could leave the filesystem root through `binary:size` and through symbolic links without a target.
- Native programs could be led past `SAFE_NET_ALLOW` by a URL such as `http://127.0.0.1#@allowed.example`.
- The HTTP client refuses all special addresses, also inside IPv6 addresses, and accepts only `http` and `https`.
- Modules could read host values such as `OS` without permission.
- Regular expressions run in linear time and have a limit.
