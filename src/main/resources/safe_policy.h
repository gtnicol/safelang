/*
 * What a program may use and how it stops, for the runtimes for C and WebAssembly.
 */
#ifndef SAFE_POLICY_H
#define SAFE_POLICY_H

#ifdef SAFE_RESCUE
#include <setjmp.h>
/* Where the program goes on after an error, or NULL if it stops: see SafeRescue. */
static jmp_buf* safe_rescue = NULL;
#endif

/* Before and after the message that stops the program, which follows everything that it printed. */
static inline void safe_fail_start(void) {
    fflush(stdout);
#ifdef SAFE_RESCUE
    if (safe_rescue) fputs("http:serve handler error: ", stderr);
#endif
}

_Noreturn static inline void safe_fail_end(void) {
    fputc('\n', stderr);
#ifdef SAFE_RESCUE
    if (safe_rescue) longjmp(*safe_rescue, 1);
#endif
    exit(1);
}

/* Stop the program with a message. A string of the program needs safe_fail_text. */
__attribute__((format(printf, 1, 2)))
_Noreturn static inline void safe_fail(const char* format, ...) {
    safe_fail_start();
    va_list arguments;
    va_start(arguments, format);
    vfprintf(stderr, format, arguments);
    va_end(arguments);
    safe_fail_end();
}

/* ===== Deploy-time host policy (env vars, mirrors JvmRuntime.policyFromEnv) =====
 *
 * A native binary built with permission for host access (the trusted default) is confined at deploy
 * time by the environment variables SAFE_FS_ROOT, SAFE_NET_ALLOW, SAFE_EXEC_ALLOW, SAFE_SERVE_BIND
 * and SAFE_LIMITS, which set `safe_policy`, exactly as the JVM jar is (see runtime/HostPolicy + JvmRuntime.policyFromEnv).
 * Each unset var means "no restriction" for that axis. Enforcement lives at the file/binary/exec
 * /http builtins below. The runtime is single-threaded, so the resolver uses static buffers. */

/* How much the program can use, changed by SAFE_LIMITS. Names, defaults and ranges match
 * runtime/Limits. Timeouts are in seconds. */
typedef struct {
    int size, list, depth, steps, file;
    int execTimeout, execOutput, httpTimeout, httpResponse;
    int serverTimeout, serverBody, serverHeaders, serverHeaderSize, serverLine;
} SAFELimits;

/* The names that are permitted. Without a list (NULL), all are. */
typedef struct {
    char** items;
    int count;
} SAFENames;

/* What the program may do, like runtime/HostPolicy. The environment sets it when main starts. The
 * capabilities are not here, because the compiler refuses a builtin that needs a missing one. */
typedef struct {
    SAFELimits limits;
    const char* root;  /* the canonical directory that holds all files, or NULL for any */
    SAFENames net;     /* hosts for the HTTP client; without a list, all public ones */
    SAFENames exec;    /* commands */
    const char* bind;  /* the address of the HTTP server, or NULL for 127.0.0.1 */
} SAFEPolicy;

static SAFEPolicy safe_policy = {
    .limits = {
        .size = 64 * 1024 * 1024,
        .list = 10000000,
        .depth = 1000,
        .steps = 10000000,
        .file = 64 * 1024 * 1024,
        .execTimeout = 30,
        .execOutput = 16 * 1024 * 1024,
        .httpTimeout = 30,
        .httpResponse = 32 * 1024 * 1024,
        .serverTimeout = 3,
        .serverBody = 8 * 1024 * 1024,
        .serverHeaders = 100,
        .serverHeaderSize = 64 * 1024,
        .serverLine = 16 * 1024,
    },
};

/* No program can have more calls inside each other, whatever the limit is. */
#define SAFE_MAX_DEPTH 5000

static inline void safe_size_check(const char* kind, uint64_t size) { /* size_t has 32 bits on Wasm */
    if (size > (uint64_t)safe_policy.limits.size) {
        safe_fail("%s size exceeds maximum of %d bytes", kind, safe_policy.limits.size);
    }
}

/* Reads changes like "size=200000000,execTimeout=60". */
static void safe_read_limits(const char* text) {
    static const struct { const char* name; int* value; int least, most; } table[] = {
        {"size", &safe_policy.limits.size, 1024, 1000000000},
        {"list", &safe_policy.limits.list, 1000, 100000000},
        {"depth", &safe_policy.limits.depth, 1, 5000},
        {"steps", &safe_policy.limits.steps, 1, 1000000000},
        {"file", &safe_policy.limits.file, 1, 1000000000},
        {"execTimeout", &safe_policy.limits.execTimeout, 1, 86400},
        {"execOutput", &safe_policy.limits.execOutput, 1, 1000000000},
        {"httpTimeout", &safe_policy.limits.httpTimeout, 1, 86400},
        {"httpResponse", &safe_policy.limits.httpResponse, 1, 1000000000},
        {"serverTimeout", &safe_policy.limits.serverTimeout, 1, 86400},
        {"serverBody", &safe_policy.limits.serverBody, 1, 1000000000},
        {"serverHeaders", &safe_policy.limits.serverHeaders, 1, 1000000000},
        {"serverHeaderSize", &safe_policy.limits.serverHeaderSize, 1, 1000000000},
        {"serverLine", &safe_policy.limits.serverLine, 1, 1000000000},
    };
    const int count = sizeof table / sizeof table[0];
    char message[160];
    while (*text) {
        const int length = (int)strcspn(text, "=,");
        int i = 0;
        while (i < count && !(strncmp(table[i].name, text, length) == 0 && !table[i].name[length])) i++;
        if (i == count) {
            snprintf(message, sizeof message, "SAFE_LIMITS: '%.*s' is not a limit", length < 80 ? length : 80, text);
            safe_fail("%s", message);
        }
        text += length;
        long long value = 0;
        int digits = 0;
        if (*text == '=') {
            text++;
            while (digits <= 10 && text[digits] >= '0' && text[digits] <= '9') value = value * 10 + (text[digits++] - '0');
        }
        text += digits;
        if (digits > 10 || (*text && *text != ',') || value < table[i].least || value > table[i].most) {
            snprintf(message, sizeof message, "SAFE_LIMITS: %s must be a number from %d to %d", table[i].name,
                     table[i].least, table[i].most);
            safe_fail("%s", message);
        }
        *table[i].value = (int)value;
        if (*text == ',' && !*++text) {
            snprintf(message, sizeof message, "SAFE_LIMITS: '' is not a limit");
            safe_fail("%s", message);
        }
    }
}

static inline char** safe_split_csv(const char* s, int* count) {
    int n = 1;
    for (const char* p = s; *p; p++) if (*p == ',') n++;
    char** arr = (char**)malloc(sizeof(char*) * (size_t)n);
    int idx = 0;
    const char* start = s;
    for (const char* p = s;; p++) {
        if (*p == ',' || *p == '\0') {
            size_t len = (size_t)(p - start);
            char* item = (char*)malloc(len + 1);
            memcpy(item, start, len);
            item[len] = '\0';
            arr[idx++] = item;
            if (!*p) break;
            start = p + 1;
        }
    }
    *count = idx;
    return arr;
}

#ifdef __wasm__
/* Sets the root to a directory that the engine opened. */
static void safe_open_root(const char* path);
#endif

/* A list that is set but empty permits nothing. */
static inline void safe_init_policy_from_env(void) {
    const char* limits = getenv("SAFE_LIMITS");
    if (limits) safe_read_limits(limits);
    const char* root = getenv("SAFE_FS_ROOT");
    if (root && root[0]) {
#ifdef __wasm__
        safe_open_root(root);
#else
        char resolved[PATH_MAX];
        safe_policy.root = realpath(root, resolved) ? strdup(resolved) : strdup(root);
#endif
    }
    const char* net = getenv("SAFE_NET_ALLOW");
    if (net) safe_policy.net.items = safe_split_csv(net, &safe_policy.net.count);
    const char* exec = getenv("SAFE_EXEC_ALLOW");
    if (exec) safe_policy.exec.items = safe_split_csv(exec, &safe_policy.exec.count);
    const char* bind = getenv("SAFE_SERVE_BIND");
    if (bind && bind[0]) safe_policy.bind = strdup(bind);
}

/* Why a path is refused, or empty if errno tells what is wrong. */
static char safe_escape[2 * PATH_MAX + 64];

static inline const char* safe_path_escapes(const char* path, const char* link) {
    snprintf(safe_escape, sizeof(safe_escape), "path escapes the sandbox root%s: %s", link, path);
    return NULL;
}

static inline const char* safe_path_long(const char* path) {
    snprintf(safe_escape, sizeof(safe_escape), "%.*s: File name too long", PATH_MAX, path);
    return NULL;
}

/* Lexically normalize an absolute path (collapse ".", "..", duplicate slashes) in place. Mirrors
 * java.nio Path.normalize for an absolute path (a leading ".." at the root is dropped). */
static inline void safe_lexnorm(char* path) {
    char* w = path;
    const char* p = path;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        const char* start = p;
        while (*p && *p != '/') p++;
        size_t len = (size_t)(p - start);
        if (len == 1 && start[0] == '.') continue;
        if (len == 2 && start[0] == '.' && start[1] == '.') {
            while (w > path && *--w != '/') {}
            continue;
        }
        *w++ = '/';
        memmove(w, start, len);
        w += len;
    }
    if (w == path) *w++ = '/';
    *w = '\0';
}

static inline int safe_under_root(const char* p, size_t rootlen) {
    if (rootlen == 1) return 1; /* the root of the file system */
    return strncmp(p, safe_policy.root, rootlen) == 0
        && (p[rootlen] == '\0' || p[rootlen] == '/');
}

static inline int64_t safe_string_len(const char* s);
static inline void* safe_xmalloc(size_t size);

/* False for a string with a zero byte, which would end it for the operating system. */
static inline bool safe_string_whole(const char* text) {
    return strlen(text) == (size_t)safe_string_len(text);
}

/* Resolve a caller-supplied path against the filesystem jail (mirrors HostPolicy.resolve): with
 * no root, return path unchanged; otherwise confine under the root and return the canonical,
 * symlink-collapsed path, in a static buffer. Returns NULL if the path leaves the root. */
static inline const char* safe_resolve(const char* path) {
    safe_escape[0] = '\0';
    if (!safe_string_whole(path)) {
        snprintf(safe_escape, sizeof(safe_escape), "path contains a zero byte");
        return NULL;
    }
    if (!safe_policy.root) return path;
    static char norm[PATH_MAX];
    static char result[2 * PATH_MAX];
    size_t rootlen = strlen(safe_policy.root);
    const size_t size = rootlen + strlen(path) + 3;
    char* candidate = (char*)safe_xmalloc(size);
    snprintf(candidate, size, "/%s/%s", path[0] == '/' ? "" : safe_policy.root, path);
    safe_lexnorm(candidate);
    const size_t length = strlen(candidate);
    if (length < sizeof(norm)) memcpy(norm, candidate, length + 1);
    const bool inside = safe_under_root(candidate, rootlen);
    if (inside && length >= sizeof(norm)) safe_path_long(candidate);
    free(candidate);
    if (!inside) return safe_path_escapes(path, "");
    if (length >= sizeof(norm)) return NULL;
#ifdef __wasm__
    /* The engine follows links, but never out of the root. */
    struct stat target;
    strcpy(result, norm);
    if (stat(result, &target) != 0 && errno == EPERM) return safe_path_escapes(path, " via symlink");
    return result;
#else
    /* realpath the deepest existing ancestor, then reattach the not-yet-existing tail. */
    char probe[PATH_MAX];
    snprintf(probe, sizeof(probe), "%s", norm);
    struct stat link;
    /* lstat: a dangling symlink counts as existing, so realpath rejects it below. */
    while (lstat(probe, &link) != 0) {
        char* slash = strrchr(probe, '/');
        if (!slash || slash == probe) { probe[0] = '/'; probe[1] = '\0'; break; }
        *slash = '\0';
    }
    char real[PATH_MAX];
    if (!realpath(probe, real)) {
        snprintf(safe_escape, sizeof(safe_escape), "%s", probe);
        return NULL;
    }
    size_t plen = strlen(probe);
    const char* tail = (plen <= 1) ? norm : (norm + plen);
    snprintf(result, sizeof(result), "%s%s", real, tail);
    safe_lexnorm(result);
    if (strlen(result) >= PATH_MAX) return safe_path_long(result);
    if (!safe_under_root(result, rootlen)) return safe_path_escapes(path, " via symlink");
    return result;
#endif
}

/* The path for a function that has no other way to report a refused one. */
static inline const char* safe_check_path(const char* path) {
    const char* result = safe_resolve(path);
    if (!result) safe_fail("safe: %s", safe_escape);
    return result;
}

/* ===== Checked arithmetic, like SAFEValue ===== */

static inline int64_t safe_int_add(int64_t a, int64_t b) {
    int64_t result;
    if (__builtin_add_overflow(a, b, &result)) safe_fail("Integer overflow");
    return result;
}

static inline int64_t safe_int_sub(int64_t a, int64_t b) {
    int64_t result;
    if (__builtin_sub_overflow(a, b, &result)) safe_fail("Integer overflow");
    return result;
}

static inline int64_t safe_int_mul(int64_t a, int64_t b) {
    int64_t result;
    if (__builtin_mul_overflow(a, b, &result)) safe_fail("Integer overflow");
    return result;
}

static inline int64_t safe_int_div(int64_t a, int64_t b) {
    if (b == 0) safe_fail("Division by zero");
    if (a == INT64_MIN && b == -1) safe_fail("Integer overflow: INT64_MIN / -1");
    return a / b;
}

static inline int64_t safe_int_mod(int64_t a, int64_t b) {
    if (b == 0) safe_fail("Division by zero");
    return b == -1 ? 0 : a % b;
}

static inline int safe_shift(int64_t amount) {
    if (amount < 0 || amount > 63) safe_fail("Shift amount must be 0-63, got %lld", (long long)amount);
    return (int)amount;
}

static inline int64_t safe_int_shl(int64_t a, int64_t amount) {
    return (int64_t)((uint64_t)a << safe_shift(amount));
}

static inline int64_t safe_int_shr(int64_t a, int64_t amount) {
    return a >> safe_shift(amount);
}

/* A uint has 63 bits, so that it is also an int. The bitwise operators drop the highest bit. */

static inline uint64_t safe_uint_check(int64_t v) {
    if (v < 0) safe_fail("Cannot convert negative int to uint: %lld", (long long)v);
    return (uint64_t)v;
}

static inline uint64_t safe_uint_add(uint64_t a, uint64_t b) {
    if (a > INT64_MAX - b) safe_fail("Unsigned integer overflow");
    return a + b;
}

static inline uint64_t safe_uint_sub(uint64_t a, uint64_t b) {
    if (b > a) safe_fail("Unsigned integer underflow");
    return a - b;
}

static inline uint64_t safe_uint_mul(uint64_t a, uint64_t b) {
    uint64_t result;
    if (__builtin_mul_overflow(a, b, &result) || result > INT64_MAX) safe_fail("Unsigned integer overflow");
    return result;
}

static inline uint64_t safe_uint_div(uint64_t a, uint64_t b) {
    if (b == 0) safe_fail("Division by zero");
    return a / b;
}

static inline uint64_t safe_uint_mod(uint64_t a, uint64_t b) {
    if (b == 0) safe_fail("Division by zero");
    return a % b;
}

static inline uint64_t safe_uint_negate(uint64_t a) {
    if (a != 0) safe_fail("Cannot negate unsigned integer (would be negative)");
    return a;
}

static inline uint64_t safe_uint_shl(uint64_t a, int64_t amount) {
    return (a << safe_shift(amount)) & INT64_MAX;
}

static inline uint64_t safe_uint_shr(uint64_t a, int64_t amount) {
    return a >> safe_shift(amount);
}

/* The number of elements from `start` to `end`, which is included, like runtime/RangeSemantics. */
static inline int64_t safe_range_size(int64_t start, int64_t end, int64_t step) {
    if (step == 0) safe_fail("Range step cannot be zero");
    if (step > 0 ? start > end : start < end) return 0;
    const uint64_t span = step > 0 ? (uint64_t)end - (uint64_t)start : (uint64_t)start - (uint64_t)end;
    const uint64_t stride = step > 0 ? (uint64_t)step : 0 - (uint64_t)step;
    if (span > INT64_MAX || span / stride >= (uint64_t)safe_policy.limits.list) {
        safe_fail("range size exceeds maximum of %d", safe_policy.limits.list);
    }
    return (int64_t)(span / stride) + 1;
}

/* The number of elements of the builtin `range`, which does not include `end`. */
static inline int64_t safe_range_count(int64_t start, int64_t end, int64_t step) {
    if (step == 0) safe_fail("range step cannot be zero");
    if (step > 0 ? start >= end : start <= end) return 0;
    const uint64_t span = step > 0 ? (uint64_t)end - (uint64_t)start : (uint64_t)start - (uint64_t)end;
    const uint64_t stride = step > 0 ? (uint64_t)step : 0 - (uint64_t)step;
    if (span > INT64_MAX) safe_fail("range size exceeds maximum of %d", safe_policy.limits.list);
    const int64_t size = (int64_t)(span / stride + (span % stride != 0));
    if (size > safe_policy.limits.list) {
        safe_fail("range size %lld exceeds maximum of %d", (long long)size, safe_policy.limits.list);
    }
    return size;
}

static inline double safe_float_div(double a, double b) {
    if (b == 0.0) safe_fail("Division by zero");
    return a / b;
}

/* Equality of elements and keys, where NaN is equal to NaN. */
static inline bool safe_float_same(double a, double b) {
    return a == b || (isnan(a) && isnan(b));
}

/* The order of numbers: NaN equals NaN and is above all others. */
static inline int safe_float_order(double a, double b) {
    if (a < b) return -1;
    if (a > b) return 1;
    return isnan(a) - isnan(b);
}

/* The order of numbers in a sorted list, like Double.compare: -0.0 is before 0.0. */
static inline int safe_float_rank(double a, double b) {
    return a == b ? (signbit(b) != 0) - (signbit(a) != 0) : safe_float_order(a, b);
}

#endif
