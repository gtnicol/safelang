package io.safelang.compiler.c;

import io.safelang.ast.ASTNode;
import io.safelang.ast.LiteralNode;
import java.util.List;
import java.util.stream.Collectors;

/**
 * C code emission for SAFE builtin functions.
 *
 * <p>Dispatches on the builtin name (~70 cases) and emits the equivalent call into the C runtime
 * exposed by {@code safe_runtime.h}. Many builtins are type-aware (collection element boxing,
 * key-type-keyed map ops) and delegate type inference back to the surrounding visitor through
 * {@link CBuiltinContext}.
 *
 * <p>Stateless apart from the injected context.
 */
final class CBuiltinResolver {

  private final CBuiltinContext context;

  CBuiltinResolver(final CBuiltinContext context) {
    this.context = context;
  }

  /** Generate the C expression for a builtin call, or {@code null} if {@code name} is unknown. */
  String resolve(final String name, final List<ASTNode> arguments) {
    switch (name) {
      case "println":
        return print(arguments, "\\n");
      case "print":
        return print(arguments, "");
      case "len":
        {
          if (!arguments.isEmpty()) {
            final var arg = context.emit(arguments.getFirst());
            final var type = context.infer(arguments.getFirst());
            if ("string".equals(type)) return "safe_string_count(" + arg + ")";
            if ("bytes".equals(type)) return "safe_bytes_len(" + arg + ")";
            if (CTypes.is("map", type)) return "safe_map_len(" + arg + ")";
            if (CTypes.is("set", type)) return "safe_set_len(" + arg + ")";
            return "safe_list_len(" + arg + ")";
          }
          return null;
        }
      case "str":
        {
          if (!arguments.isEmpty()) {
            return context.render(arguments.getFirst());
          }
          return null;
        }
      case "int":
      case "integer":
        {
          if (!arguments.isEmpty()) {
            final var arg = context.emit(arguments.getFirst());
            final var type = context.infer(arguments.getFirst());
            if ("float".equals(type)) return "safe_whole(" + arg + ")";
            if ("int".equals(type) || "uint".equals(type)) return arg;
            if ("boolean".equals(type)) return "(int64_t)(" + arg + ")";
            return "safe_int_val(" + arg + ", \"int\")";
          }
          return null;
        }
      case "decimal":
        {
          if (!arguments.isEmpty()) {
            final var arg = context.emit(arguments.getFirst());
            final var type = context.infer(arguments.getFirst());
            if (List.of("int", "uint", "boolean").contains(type)) return "(double)(" + arg + ")";
            if ("float".equals(type)) return arg;
            return "safe_float_val(" + arg + ")";
          }
          return null;
        }
      case "range":
        {
          if (arguments.size() >= 3) {
            final var start = context.emit(arguments.getFirst());
            final var end = context.emit(arguments.get(1));
            final var step = context.emit(arguments.get(2));
            return "safe_range(" + start + ", " + end + ", " + step + ")";
          } else if (arguments.size() == 2) {
            final var start = context.emit(arguments.getFirst());
            final var end = context.emit(arguments.get(1));
            return "safe_range(" + start + ", " + end + ", 1)";
          } else if (arguments.size() == 1) {
            final var end = context.emit(arguments.getFirst());
            return "safe_range(0, " + end + ", 1)";
          }
          return null;
        }
      case "sqrt":
        return "sqrt(" + context.emit(arguments.getFirst()) + ")";
      case "pow":
        return "safe_pow("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "abs":
      case "min":
      case "max":
        {
          final var whole = arguments.stream().map(context::infer).allMatch("int"::equals);
          return "safe_"
              + name
              + (whole ? "_int(" : "_float(")
              + arguments.stream().map(context::emit).collect(Collectors.joining(", "))
              + ")";
        }
      case "floor":
        return "safe_floor(" + context.emit(arguments.getFirst()) + ")";
      case "ceil":
        return "safe_ceil(" + context.emit(arguments.getFirst()) + ")";
      case "round":
        return "safe_round(" + context.emit(arguments.getFirst()) + ")";
      case "log":
        return "safe_log(" + context.emit(arguments.getFirst()) + ")";
      case "sin":
        return "safe_sin(" + context.emit(arguments.getFirst()) + ")";
      case "cos":
        return "safe_cos(" + context.emit(arguments.getFirst()) + ")";
      case "tan":
        return "safe_tan(" + context.emit(arguments.getFirst()) + ")";
      case "asin":
        return "safe_asin(" + context.emit(arguments.getFirst()) + ")";
      case "acos":
        return "safe_acos(" + context.emit(arguments.getFirst()) + ")";
      case "atan":
        return "safe_atan(" + context.emit(arguments.getFirst()) + ")";
      case "atan2":
        return "safe_atan2("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "exp":
        return "safe_exp(" + context.emit(arguments.getFirst()) + ")";
      case "log10":
        return "safe_log10(" + context.emit(arguments.getFirst()) + ")";
      case "rand":
        return "safe_rand()";
      case "randint":
        {
          return "safe_randint("
              + context.emit(arguments.getFirst())
              + ", "
              + context.emit(arguments.get(1))
              + ")";
        }
      case "seed":
        return "safe_random_seed(" + context.emit(arguments.getFirst()) + ")";
      case "matches":
        return "safe_regex_matches("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "findall":
        return "safe_regex_all("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "replaceall":
        return "safe_regex_replace("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ", "
            + context.emit(arguments.get(2))
            + ")";
      case "listdir":
        return "safe_listdir(" + context.emit(arguments.getFirst()) + ")";
      case "mkdir":
        return "safe_mkdir(" + context.emit(arguments.getFirst()) + ")";
      case "rmdir":
        return "safe_rmdir(" + context.emit(arguments.getFirst()) + ")";
      case "isdir":
        return "safe_isdir(" + context.emit(arguments.getFirst()) + ")";
      case "substring":
        return "safe_substring("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ", "
            + context.emit(arguments.get(2))
            + ")";
      case "indexOf":
        return "safe_indexof("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "charAt":
        return "safe_charat("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "trim":
        return "safe_trim(" + context.emit(arguments.getFirst()) + ")";
      case "upper":
        return "safe_upper(" + context.emit(arguments.getFirst()) + ")";
      case "lower":
        return "safe_lower(" + context.emit(arguments.getFirst()) + ")";
      case "replace":
        return "safe_replace("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ", "
            + context.emit(arguments.get(2))
            + ")";
      case "starts":
        return "safe_starts("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "ends":
        return "safe_ends("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "float":
        return "(double)" + context.emit(arguments.getFirst());
      case "chars":
        {
          if (!arguments.isEmpty()) {
            final var arg = context.emit(arguments.getFirst());
            return "safe_string_chars(" + arg + ")";
          }
          return null;
        }
      case "split":
        {
          if (arguments.size() >= 2) {
            return "safe_string_split("
                + context.emit(arguments.getFirst())
                + ", "
                + context.emit(arguments.get(1))
                + ")";
          }
          return null;
        }
      case "join":
        {
          if (arguments.size() >= 2) {
            return "safe_string_join("
                + context.emit(arguments.getFirst())
                + ", "
                + context.emit(arguments.get(1))
                + ")";
          }
          return null;
        }
      case "size":
        {
          if (!arguments.isEmpty()) {
            final var arg = context.emit(arguments.getFirst());
            final var type = context.infer(arguments.getFirst());
            if (CTypes.is("map", type)) return "safe_map_len(" + arg + ")";
            if (CTypes.is("set", type)) return "safe_set_len(" + arg + ")";
            if ("string".equals(type)) return "safe_string_count(" + arg + ")";
            return "safe_list_len(" + arg + ")";
          }
          return null;
        }
      case "add":
        {
          if (arguments.size() >= 2) {
            final var first = context.infer(arguments.getFirst());
            if (CTypes.is("set", first)) {
              final var target = context.emit(arguments.getFirst());
              final var value = context.own(arguments.get(1));
              final var type = context.infer(arguments.get(1));
              return "safe_set_add("
                  + target
                  + ", "
                  + context.wrap(value, type)
                  + ", "
                  + context.kind(type)
                  + ", "
                  + CCollectionEmitter.tag(type)
                  + ")";
            }
          }
          return null;
        }
      case "keys":
        {
          if (!arguments.isEmpty()) {
            final var type = context.infer(arguments.getFirst());
            if (CTypes.is("map", type)) {
              return "safe_map_keys(" + context.emit(arguments.getFirst()) + ")";
            }
          }
          return null;
        }
      case "values":
        {
          if (!arguments.isEmpty()) {
            final var type = context.infer(arguments.getFirst());
            if (CTypes.is("map", type)) {
              final var arg = context.emit(arguments.getFirst());
              final var stored = context.valued(type);
              if ("string".equals(stored) || context.isCompound(stored)) {
                return "safe_map_values_ptr(" + arg + ")";
              }
              return switch (stored) {
                case "float" -> "safe_map_values_float(" + arg + ")";
                case "boolean" -> "safe_map_values_bool(" + arg + ")";
                default -> "safe_map_values_int(" + arg + ")";
              };
            }
          }
          return null;
        }
      case "contains":
        {
          if (arguments.size() >= 2) {
            final var first = context.infer(arguments.getFirst());
            if (first != null && first.startsWith("list<")) {
              final var target = context.emit(arguments.getFirst());
              final var value = context.emit(arguments.get(1));
              final var kind = context.infer(arguments.get(1));
              if ("float".equals(kind)) {
                return "safe_list_contains_float(" + target + ", " + value + ")";
              } else if ("string".equals(kind)) {
                return "safe_list_contains_str(" + target + ", " + value + ")";
              }
              return "safe_list_contains_int(" + target + ", " + value + ")";
            }
            if (CTypes.is("set", first)) {
              final var target = context.emit(arguments.getFirst());
              final var value = context.emit(arguments.get(1));
              final var kind = context.infer(arguments.get(1));
              return "safe_set_contains(" + target + ", " + context.wrap(value, kind) + ")";
            }
            if (CTypes.is("map", first)) {
              final var target = context.emit(arguments.getFirst());
              final var element = context.emit(arguments.get(1));
              final var key = context.keyed(first);
              if (context.isIntegerKeyed(key)) {
                return "safe_map_contains_ikey(" + target + ", " + element + ")";
              }
              if (context.isFloatKeyed(key)) {
                return "safe_map_contains_fkey(" + target + ", " + element + ")";
              }
              return "safe_map_contains(" + target + ", " + element + ")";
            }
          }
          return null;
        }
      case "remove":
        {
          if (arguments.size() >= 2) {
            final var first = context.infer(arguments.getFirst());
            if (CTypes.is("map", first)) {
              final var target = context.emit(arguments.getFirst());
              final var element = context.emit(arguments.get(1));
              final var key = context.keyed(first);
              if (context.isIntegerKeyed(key)) {
                return "safe_map_ikey_remove(" + target + ", " + element + ")";
              }
              if (context.isFloatKeyed(key)) {
                return "safe_map_fkey_remove(" + target + ", " + element + ")";
              }
              return "safe_map_remove(" + target + ", " + element + ")";
            }
            if (first != null && first.startsWith("list<")) {
              final var target = context.emit(arguments.getFirst());
              final var index = context.emit(arguments.get(1));
              return "safe_list_remove_at(" + target + ", " + index + ")";
            }
          }
          return null;
        }
      case "slice":
        {
          if (arguments.size() >= 3) {
            final var target = context.emit(arguments.getFirst());
            final var start = context.emit(arguments.get(1));
            final var end = context.emit(arguments.get(2));
            final var type = context.infer(arguments.getFirst());
            if ("bytes".equals(type)) {
              return "safe_bytes_slice(" + target + ", " + start + ", " + end + ")";
            }
            return "safe_list_slice(" + target + ", " + start + ", " + end + ")";
          }
          return null;
        }
      case "reverse":
        {
          if (!arguments.isEmpty()) {
            final var arg = context.emit(arguments.getFirst());
            final var type = context.infer(arguments.getFirst());
            if ("string".equals(type)) {
              return "safe_string_reverse(" + arg + ")";
            }
            return "safe_list_reverse(" + arg + ")";
          }
          return null;
        }
      case "union":
        {
          if (arguments.size() >= 2) {
            final var first = CTypes.filled(context.infer(arguments.getFirst()));
            if (CTypes.is("set", first)) {
              return "safe_set_union("
                  + context.emit(arguments.getFirst())
                  + ", "
                  + context.emit(arguments.get(1))
                  + ")";
            }
          }
          return null;
        }
      case "intersect":
        {
          if (arguments.size() >= 2) {
            final var first = CTypes.filled(context.infer(arguments.getFirst()));
            if (CTypes.is("set", first)) {
              return "safe_set_intersect("
                  + context.emit(arguments.getFirst())
                  + ", "
                  + context.emit(arguments.get(1))
                  + ")";
            }
          }
          return null;
        }
      case "difference":
        {
          if (arguments.size() >= 2) {
            final var first = CTypes.filled(context.infer(arguments.getFirst()));
            if (CTypes.is("set", first)) {
              return "safe_set_difference("
                  + context.emit(arguments.getFirst())
                  + ", "
                  + context.emit(arguments.get(1))
                  + ")";
            }
          }
          return null;
        }
      case "time":
        return "safe_time()";
      case "exit":
        return "exit((int)" + context.emit(arguments.getFirst()) + ")";
      case "input":
        return "safe_input(" + context.emit(arguments.getFirst()) + ")";
      case "args":
        return "safe_args()";
        // Binary bytes builtins
      case "balloc":
        return "safe_bytes_new(" + context.emit(arguments.getFirst()) + ")";
      case "bget":
        return "safe_bytes_get("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "bset":
        return "safe_bytes_set("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ", "
            + context.emit(arguments.get(2))
            + ")";
      case "bslice":
        return "safe_bytes_slice("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ", "
            + context.emit(arguments.get(2))
            + ")";
      case "bconcat":
        return "safe_bytes_concat("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "bencode":
        return "safe_bytes_encode(" + context.emit(arguments.getFirst()) + ")";
      case "bdecode":
        return "safe_bytes_decode(" + context.emit(arguments.getFirst()) + ")";
      case "bpack":
        return "safe_bytes_pack("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "bunpack":
        return "safe_bytes_unpack("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ", "
            + context.emit(arguments.get(2))
            + ")";
      case "bpatch":
        return "safe_bytes_patch("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ", "
            + context.emit(arguments.get(2))
            + ")";
      case "bcompare":
        return "safe_bytes_compare("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "bhex":
        return "safe_bytes_hex(" + context.emit(arguments.getFirst()) + ")";
        // Binary file I/O builtins
      case "bopen":
        return "safe_bopen("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "bclose":
        return "safe_bclose(" + context.emit(arguments.getFirst()) + ")";
      case "bread":
        return "safe_bread("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "bwrite":
        return "safe_bwrite("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "bseek":
        return "safe_bseek("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "bsize":
        return "safe_bsize(" + context.emit(arguments.getFirst()) + ")";
      case "bflush":
        return "safe_bflush(" + context.emit(arguments.getFirst()) + ")";
        // Hash builtins
      case "fnv":
        return "safe_hash_fnv(" + context.emit(arguments.getFirst()) + ")";
      case "crc":
        return "safe_hash_crc(" + context.emit(arguments.getFirst()) + ")";
      case "murmur":
        return "safe_hash_murmur(" + context.emit(arguments.getFirst()) + ")";
        // Collection builtins
      case "append":
        return context.append(arguments);
      case "sort":
        {
          final var kind = listKind(context.infer(arguments.getFirst()));
          return "safe_list_sort(" + context.emit(arguments.getFirst()) + ", " + kind + ")";
        }
        // File builtins
      case "read":
        {
          if (arguments.size() == 1)
            return "safe_rawread(" + context.emit(arguments.getFirst()) + ")";
          return null; // binary:read(handle, size) handled elsewhere
        }
      case "write":
        // binary:write(handle, bytes) is "bwrite"
        if (arguments.size() != 2) return null;
        return "safe_rawwrite("
            + context.emit(arguments.getFirst())
            + ", "
            + context.emit(arguments.get(1))
            + ")";
      case "appendfile":
        {
          final var path = context.emit(arguments.getFirst());
          final var content = context.emit(arguments.get(1));
          return "safe_append(" + path + ", " + content + ")";
        }
      case "lines":
        {
          // file:lines(string path) — path-based line reader.
          if (arguments.size() == 1) {
            return "safe_pathlines(" + context.emit(arguments.getFirst()) + ")";
          }
          return null;
        }
      case "delete":
        return "safe_delete(" + context.emit(arguments.getFirst()) + ")";
      case "exists":
        return "safe_exists(" + context.emit(arguments.getFirst()) + ")";
      case "getenv":
        return "safe_getenv(" + context.emit(arguments.getFirst()) + ")";
      case "fileopen":
        return opened("OpenResult", "File", "safe_fopen", arguments);
      case "fileclose":
        return "safe_fclose(" + context.emit(arguments.getFirst()) + ")";
      case "fileread":
        return found(
            "ReadResult", "Ok", "char*", "safe_fread(" + context.emit(arguments.getFirst()) + ")");
      case "filewrite":
        return done(
            "safe_fwrite("
                + context.emit(arguments.getFirst())
                + ", "
                + context.emit(arguments.get(1))
                + ")");
      case "fileload":
        return found(
            "ReadResult", "Ok", "char*", "safe_load(" + context.emit(arguments.getFirst()) + ")");
      case "filesave":
        return done(
            "safe_save("
                + context.emit(arguments.getFirst())
                + ", "
                + context.emit(arguments.get(1))
                + ")");
      case "filereadlines":
        return found(
            "LinesResult",
            "Ok",
            "SAFEList*",
            "safe_flines(" + context.emit(arguments.getFirst()) + ")");
      case "filevalid":
        return "safe_fvalid(" + context.emit(arguments.getFirst()) + ")";
      case "system_exec":
        {
          final var command = context.emit(arguments.getFirst());
          // Output fields are positional (exit, stdout, stderr) to dodge the <stdio.h>
          // stdout/stderr macros, which would expand inside a designated initializer.
          return "({ SafeExecResult __e__ = safe_sys_exec("
              + command
              + "); __e__.ok ? RunResult_Ok_new((Output){__e__.status, __e__.out, __e__.err})"
              + " : RunResult_Err_new(__e__.error); })";
        }
      case "http_get":
        return httpResult(
            "safe_http_request(SAFE_TEXT(\"GET\"), "
                + context.emit(arguments.getFirst())
                + ", NULL, NULL)");
      case "http_post":
        return httpResult(
            "safe_http_request(SAFE_TEXT(\"POST\"), "
                + context.emit(arguments.getFirst())
                + ", NULL, "
                + context.emit(arguments.get(1))
                + ")");
      case "http_request":
        return httpResult(
            "safe_http_request("
                + context.emit(arguments.getFirst())
                + ", "
                + context.emit(arguments.get(1))
                + ", "
                + context.emit(arguments.get(2))
                + ", "
                + context.emit(arguments.get(3))
                + ")");
      case "http_serve":
      case "http_serve_tls":
        return httpServe(arguments);
      case "sopen":
        return opened("StreamResult", "Stream", "safe_sopen", arguments);
      case "sclose":
        return "safe_sclose((" + context.emit(arguments.getFirst()) + ").id)";
      case "sline":
        return "({ char* __l__ = NULL; int __rc__ = safe_sline(("
            + context.emit(arguments.getFirst())
            + ").id, &__l__); __rc__ > 0 ? LineResult_Line_new(__l__) : __rc__ == 0"
            + " ? LineResult_End_new() : LineResult_Err_new(safe_problem); })";
      case "sread":
        return found(
            "ReadResult",
            "Ok",
            "char*",
            "safe_sread(("
                + context.emit(arguments.getFirst())
                + ").id, "
                + context.emit(arguments.get(1))
                + ")");
      case "swrite":
        return done(
            "safe_swrite(("
                + context.emit(arguments.getFirst())
                + ").id, "
                + context.emit(arguments.get(1))
                + ")");
      case "sflush":
        return done("safe_sflush((" + context.emit(arguments.getFirst()) + ").id)");
      default:
        return null;
    }
  }

  /** An enum value from a call that returns NULL and sets {@code safe_problem} if it fails. */
  private static String found(
      final String result, final String variant, final String type, final String call) {
    return "({ "
        + type
        + " __r__ = "
        + call
        + "; __r__ ? "
        + result
        + "_"
        + variant
        + "_new(__r__) : "
        + result
        + "_Err_new(safe_problem); })";
  }

  private static String done(final String call) {
    return "(" + call + " ? WriteResult_Done_new() : WriteResult_Err_new(safe_problem))";
  }

  private String opened(
      final String result,
      final String type,
      final String function,
      final List<ASTNode> arguments) {
    return "({ char* __p__ = NULL; int64_t __h__ = "
        + function
        + "("
        + context.emit(arguments.getFirst())
        + ", "
        + context.emit(arguments.get(1))
        + ", &__p__); __h__ >= 0 ? "
        + result
        + "_Ok_new(("
        + type
        + "){.id = __h__, .path = __p__}) : "
        + result
        + "_Err_new(safe_problem); })";
  }

  /** Wrap a {@code safe_http_request(...)} call into a lowered {@code HttpResult} enum value. */
  private String httpResult(final String call) {
    return "({ SafeHttpResult __r__ = "
        + call
        + "; __r__.ok ? HttpResult_Ok_new((Response){__r__.status, __r__.body, __r__.headers})"
        + " : HttpResult_Err_new(__r__.error); })";
  }

  /**
   * Emit the {@code http:serve} accept loop inline as a statement-expression. The handler and stop
   * closures are invoked through the same inline function-pointer cast the C backend uses for any
   * call-through-value, so no per-program thunk function is needed. {@code Request}/{@code
   * Response} are built positionally from the raw request/response the runtime exposes.
   */
  private String httpServe(final List<ASTNode> arguments) {
    final var port = context.emit(arguments.getFirst());
    final var handler = context.emit(arguments.get(1));
    final var stop = context.emit(arguments.get(2));
    final var secure = arguments.size() > 3;
    final var cert = secure ? context.emit(arguments.get(3)) : "NULL";
    final var key = secure ? context.emit(arguments.get(4)) : "NULL";
    return "({ int __srv__ = safe_http_listen((int)("
        + port
        + "), "
        + cert
        + ", "
        + key
        + "); SAFEClosure* __h__ = "
        + handler
        + "; SAFEClosure* __stop__ = "
        + stop
        + "; int64_t __n__ = 0; while (__srv__ >= 0) {"
        + " SafeHttpReq __raw__; int __rc__ = safe_http_accept(__srv__, &__raw__);"
        // -2: accept poll tick, no connection — re-check the stop predicate without counting.
        + " if (__rc__ == -2) { if (((bool(*)(int64_t, void*))__stop__->fn)(__n__, __stop__->context)) break; else continue; }"
        // 1: parsed — run the handler and write its response (a 0 rc already answered with a 4xx).
        + " if (__rc__ == 1) {"
        + " SafeRescue __rescue__; safe_rescue_start(&__rescue__); if (setjmp(__rescue__.place) == 0) {"
        + " Request __req__ = (Request){__raw__.method, __raw__.path, __raw__.headers, __raw__.body};"
        + " Response __resp__ = ((Response(*)(Request, void*))__h__->fn)(__req__, __h__->context);"
        + " safe_http_respond(&__raw__, __resp__.status, __resp__.body, __resp__.headers);"
        + " safe_rescue_end(&__rescue__); "
        + context.release("__resp__", "Response")
        + "} else safe_rescue_answer(&__rescue__, &__raw__); safe_http_drop(&__raw__); }"
        + " __n__++;"
        + " if (((bool(*)(int64_t, void*))__stop__->fn)(__n__, __stop__->context)) break; }"
        + " safe_http_close(__srv__); (void)0; })";
  }

  /** Print a value, followed by {@code end}. */
  private String print(final List<ASTNode> args, final String end) {
    if (args.isEmpty()) return "printf(\"" + end + "\")";
    final var arg = args.getFirst();
    if (arg instanceof LiteralNode.StringLiteral lit && lit.value().indexOf('\0') < 0) {
      return "printf(\"%s" + end + "\", \"" + context.escape(lit.value()) + "\")";
    }
    // Boolean values should print as "true"/"false" not "1"/"0"
    if (context.isBooleanExpression(arg)) {
      return "printf(\"%s" + end + "\", safe_string_val_bool(" + context.emit(arg) + "))";
    }
    final var type = context.infer(arg);
    if ("string".equals(type) && !context.isTemporary(arg)) {
      return "safe_print_text(" + context.emit(arg) + ", \"" + end + "\")";
    }
    if ("int".equals(type)) {
      // A literal has the type int in C, which is smaller than what the format reads.
      return "printf(\""
          + context.format(arg)
          + end
          + "\", (long long)("
          + context.emit(arg)
          + "))";
    }
    return "safe_print_take(" + context.render(arg) + ", \"" + end + "\")";
  }

  /**
   * Element kind for {@code safe_list_to_string} when {@code type} is a list of a scalar element
   * (0=int, 1=float, 2=string, 3=bool, 4=uint), or {@code -1} when the type is not a scalar list —
   * lists of objects, enums, tuples, maps, or nested lists are not stringifiable in the C backend.
   */
  private static int listKind(final String type) {
    if (type == null || !type.startsWith("list<") || !type.endsWith(">")) {
      return -1;
    }
    return switch (type.substring(5, type.length() - 1)) {
      case "int" -> 0;
      case "float" -> 1;
      case "string" -> 2;
      case "boolean" -> 3;
      case "uint" -> 4;
      default -> -1;
    };
  }
}
