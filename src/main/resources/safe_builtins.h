/*
 * Builtins for the runtimes for C and WebAssembly, on values with a known type. The file that includes this has lists
 * of strings: SAFEList with `length`, safe_list_new_typed, safe_list_push, safe_list_text and safe_list_sort.
 */
#ifndef SAFE_BUILTINS_H
#define SAFE_BUILTINS_H

static inline void safe_sort(void* items, size_t count, size_t size, int (*compare)(const void*, const void*)) {
    char* room = (char*)safe_xmalloc(count * size + 1);
    safe_sort_part((char*)items, room, count, size, compare);
    free(room);
}

/* Print a string, and then `end`. */
static inline void safe_print_text(const char* s, const char* end) {
    fwrite(s, 1, (size_t)safe_string_len(s), stdout);
    fputs(end, stdout);
}
/* As safe_print_text, with a string that the caller hands over. */
static inline void safe_print_take(char* s, const char* end) { safe_print_text(s, end); safe_release(s); }

/* ===== String Functions ===== */

static inline char* safe_string_concat(const char* a, const char* b) {
    const size_t la = (size_t)safe_string_len(a), lb = (size_t)safe_string_len(b);
    char* result = safe_string_alloc(la + lb);
    if (la) memcpy(result, a, la);
    if (lb) memcpy(result + la, b, lb);
    if (a && b && safe_string_block(a)->header.meta == 1 && safe_string_block(b)->header.meta == 1) {
        safe_string_block(result)->header.meta = 1;
    }
    return result;
}

static inline char* safe_substring(const char* s, int64_t start, int64_t end) {
    const int64_t count = safe_string_count(s);
    if (start < 0 || end < start || end > count) {
        safe_fail("substring: index out of bounds (start=%lld, end=%lld, length=%lld)",
                (long long)start, (long long)end, (long long)count);
    }
    const int64_t first = safe_string_offset(s, start);
    return safe_string_part(s + first, (size_t)(safe_string_offset(s, end) - first));
}

static inline int64_t safe_indexof(const char* s, const char* target) {
    const int64_t found = safe_string_find(s, target, 0);
    return found < 0 || safe_string_plain(s) ? found : safe_utf8_count(s, (int)found);
}

/* The character at a valid index. */
static inline char* safe_string_character(const char* s, int64_t index) {
    const char* start = s + safe_string_offset(s, index);
    return safe_string_part(start, (size_t)safe_utf8_size(*start));
}

static inline char* safe_charat(const char* s, int64_t index) {
    const int64_t count = safe_string_count(s);
    if (index < 0 || index >= count) {
        safe_fail("charAt: index out of bounds (%lld, length=%lld)", (long long)index, (long long)count);
    }
    return safe_string_character(s, index);
}

/* `s[index]` */
static inline char* safe_string_at(const char* s, int64_t index) {
    if (index < 0 || index >= safe_string_count(s)) safe_fail("String index out of bounds: %lld", (long long)index);
    return safe_string_character(s, index);
}

static inline char* safe_trim(const char* s) {
    int start, end;
    safe_text_trim(s, (int)safe_string_len(s), &start, &end);
    return safe_string_part(s + start, (size_t)(end - start));
}

static inline char* safe_string_case(const char* s, bool upper) {
    const int length = (int)safe_string_len(s);
    char* result = safe_string_alloc((size_t)safe_text_case(s, length, upper, NULL));
    safe_text_case(s, length, upper, result);
    return result;
}

static inline char* safe_upper(const char* s) { return safe_string_case(s, true); }
static inline char* safe_lower(const char* s) { return safe_string_case(s, false); }

static inline char* safe_string_reverse(const char* s) {
    const size_t length = (size_t)safe_string_len(s);
    char* result = safe_string_alloc(length);
    for (size_t i = 0; i < length; i++) {
        result[i] = s[length - 1 - i];
    }
    return result;
}

static inline char* safe_replace(const char* s, const char* target, const char* replacement) {
    const size_t length = (size_t)safe_string_len(s);
    const size_t size = (size_t)safe_string_len(target), more = (size_t)safe_string_len(replacement);
    size_t count = 0;
    if (size == 0) {
        count = (size_t)safe_string_count(s) + 1; /* before every character and at the end */
    } else {
        for (int64_t at = 0; (at = safe_string_find(s, target, at)) >= 0; at += (int64_t)size) count++;
    }
    safe_size_check("string", (uint64_t)(length - count * size) + (uint64_t)count * more);
    char* result = safe_string_alloc(length - count * size + count * more);
    char* out = result;
    int64_t from = 0;
    for (size_t i = 0; i < count; i++) {
        int64_t at = size ? safe_string_find(s, target, from) : i == 0 ? 0 : from + safe_utf8_size(s[from]);
        memcpy(out, s + from, (size_t)(at - from));
        out += at - from;
        memcpy(out, replacement, more);
        out += more;
        from = at + (int64_t)size;
    }
    memcpy(out, s + from, length - (size_t)from);
    return result;
}

static inline bool safe_starts(const char* s, const char* prefix) {
    const int64_t size = safe_string_len(prefix);
    return size <= safe_string_len(s) && memcmp(s, prefix, (size_t)size) == 0;
}

static inline bool safe_ends(const char* s, const char* suffix) {
    const int64_t size = safe_string_len(suffix), start = safe_string_len(s) - size;
    return start >= 0 && memcmp(s + start, suffix, (size_t)size) == 0;
}

static inline SAFEList* safe_string_chars(const char* s) {
    SAFEList* list = safe_list_new_typed(SAFE_KIND_STRING);
    const int64_t length = safe_string_len(s);
    for (int64_t i = 0, size; i < length; i += size) {
        size = safe_utf8_size(s[i]);
        list = safe_list_push(list, safe_string_part(s + i, (size_t)size));
    }
    return list;
}

static inline SAFEList* safe_string_split(const char* s, const char* delim) {
    const int64_t size = safe_string_len(delim);
    if (size == 0) { /* every character, and the empty text after the last one */
        SAFEList* list = safe_string_chars(s);
        list = safe_list_push(list, SAFE_TEXT(""));
        return list;
    }
    SAFEList* list = safe_list_new_typed(SAFE_KIND_STRING);
    int64_t start = 0;
    for (int64_t found; (found = safe_string_find(s, delim, start)) >= 0; start = found + size) {
        list = safe_list_push(list, safe_string_part(s + start, (size_t)(found - start)));
    }
    list = safe_list_push(list, safe_string_part(s + start, (size_t)(safe_string_len(s) - start)));
    return list;
}

static inline char* safe_string_join(SAFEList* list, const char* sep) {
    if (!list || list->length == 0) return SAFE_TEXT("");
    size_t total = 0;
    size_t seplen = (size_t)safe_string_len(sep);
    for (int64_t i = 0; i < list->length; i++) {
        total += (size_t)safe_string_len(safe_list_text(list, i));
        if (i > 0) total += seplen;
        safe_string_check(total); /* Measuring all of them can take hours. */
    }
    char* result = safe_string_alloc(total);
    size_t offset = 0;
    for (int64_t i = 0; i < list->length; i++) {
        if (i > 0 && sep) { memcpy(result + offset, sep, seplen); offset += seplen; }
        size_t len = (size_t)safe_string_len(safe_list_text(list, i));
        memcpy(result + offset, safe_list_text(list, i), len);
        offset += len;
    }
    result[offset] = '\0';
    return result;
}

/* ===== Conversion Functions ===== */

static inline char* safe_string_val(int64_t num) {
    char text[24];
    return safe_string_part(text, (size_t)snprintf(text, sizeof(text), "%lld", (long long)num));
}

static inline char* safe_string_val_float(double num) {
    char text[SAFE_FLOAT_TEXT];
    return safe_string_part(text, (size_t)safe_float_text(num, text));
}

static inline char* safe_string_val_bool(bool b) {
    return b ? SAFE_TEXT("true") : SAFE_TEXT("false");
}

/* Stop with a message that has a string of the program in it, which can contain zero bytes. */
__attribute__((format(printf, 3, 4)))
_Noreturn static inline void safe_fail_text(const char* before, const char* text, const char* after, ...) {
    safe_fail_start();
    fputs(before, stderr);
    fwrite(text, 1, (size_t)safe_string_len(text), stderr);
    va_list arguments;
    va_start(arguments, after);
    vfprintf(stderr, after, arguments);
    va_end(arguments);
    safe_fail_end();
}

static void safe_unreadable(const char* text, const char* type) {
    safe_fail_text("Cannot convert string '", text, "' to %s", type);
}

/* `type` is the type that an error message names. */
static inline int64_t safe_int_val(const char* str, const char* type) {
    int64_t result = 0;
    if (!safe_parse_int(str, (int)safe_string_len(str), &result)) safe_unreadable(str, type);
    return result;
}

static inline double safe_float_val(const char* str) {
    double result = 0.0;
    if (!safe_parse_float(str, (int)safe_string_len(str), &result)) safe_unreadable(str, "float");
    return result;
}

static inline char* safe_string_val_uint(uint64_t num) {
    char text[24];
    return safe_string_part(text, (size_t)snprintf(text, sizeof(text), "%llu", (unsigned long long)num));
}

/* ===== Math Functions ===== */

/* As Math.min and Math.max: NaN if an operand is NaN, and -0.0 is below 0.0. */
static inline double safe_min_float(double a, double b) {
    if (isnan(a) || isnan(b)) return NAN;
    return a < b || (a == b && signbit(a)) ? a : b;
}
static inline double safe_max_float(double a, double b) {
    if (isnan(a) || isnan(b)) return NAN;
    return a > b || (a == b && !signbit(a)) ? a : b;
}
static inline double safe_abs_float(double a) { return fabs(a); }
static inline int64_t safe_min_int(int64_t a, int64_t b) { return a < b ? a : b; }
static inline int64_t safe_max_int(int64_t a, int64_t b) { return a > b ? a : b; }
static inline int64_t safe_abs_int(int64_t a) {
    if (a == INT64_MIN) {
        safe_fail("Integer overflow: abs(%lld) is not representable", (long long)a);
    }
    return a < 0 ? -a : a;
}

/* ===== Time Function ===== */

static inline int64_t safe_time(void) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    return (int64_t)ts.tv_sec * 1000 + (int64_t)ts.tv_nsec / 1000000;
}

/* ===== Regular expressions ===== */

static inline void* safe_room(void* old, size_t used, size_t size) {
    (void)used;
    return safe_xrealloc(old, size);
}

static inline void safe_room_free(void* room) { free(room); }

_Noreturn static inline void safe_regex_stop(const char* text, int length) {
    safe_fail_start();
    fwrite(text, 1, (size_t)length, stderr);
    safe_fail_end();
}

#include "safe_regex.h"

static inline SAFESearch safe_regex_search(const char* s, const char* pattern, bool captures) {
    return safe_regex_open(s, (int)safe_string_len(s), pattern, (int)safe_string_len(pattern), captures,
        safe_policy.limits.steps);
}

static inline bool safe_regex_matches(const char* s, const char* pattern) {
    SAFESearch search = safe_regex_search(s, pattern, false);
    const bool found = safe_regex_find(&search, 0);
    safe_regex_close(&search);
    return found;
}

static inline SAFEList* safe_regex_all(const char* s, const char* pattern) {
    SAFEList* list = safe_list_new_typed(SAFE_KIND_STRING);
    SAFESearch search = safe_regex_search(s, pattern, false);
    while (safe_regex_step(&search)) {
        const int start = search.found[0];
        list = safe_list_push(list, safe_string_part(s + start, (size_t)(search.found[1] - start)));
    }
    safe_regex_close(&search);
    return list;
}

/* Text that is being built. */
typedef struct {
    char* text;
    size_t length, room;
} SAFEDraft;

static inline void safe_draft_add(SAFEDraft* draft, const char* part, size_t length) {
    size_t needed = draft->length + length;
    safe_string_check(needed);
    if (needed > draft->room) {
        draft->room = needed * 2;
        draft->text = (char*)safe_xrealloc(draft->text, draft->room);
    }
    if (length > 0) memcpy(draft->text + draft->length, part, length);
    draft->length = needed;
}

static inline char* safe_regex_replace(const char* s, const char* pattern, const char* replacement) {
    SAFESearch search = safe_regex_search(s, pattern, true);
    SAFEDraft draft = {(char*)safe_xmalloc(16), 0, 16};
    const int length = (int)safe_string_len(replacement);
    int end = 0;
    while (safe_regex_step(&search)) {
        safe_draft_add(&draft, s + end, (size_t)(search.found[0] - end));
        for (int at = 0; at < length;) {
            const char* piece;
            int size;
            at = safe_regex_expand(&search, replacement, length, at, &piece, &size);
            safe_draft_add(&draft, piece, (size_t)size);
        }
        end = search.found[1];
    }
    safe_draft_add(&draft, s + end, (size_t)(search.length - end));
    safe_regex_close(&search);
    char* text = safe_string_part(draft.text, draft.length);
    free(draft.text);
    return text;
}

// ======================== Input ========================

/* One line, which ends like the lines of a file, or "" at the end. */
static inline char* safe_input(const char* prompt) {
    static bool more; /* the last line ended with \r, so that a \n belongs to it */
    safe_print_text(prompt, "");
    fflush(stdout);
    char* line = SAFE_TEXT("");
    int next = getchar();
    if (more && next == '\n') next = getchar();
    more = false;
    for (; next != EOF && next != '\n' && !more; next = more ? next : getchar()) {
        const char letter = (char)next;
        if (letter == '\r') more = true;
        else line = safe_string_extend(line, &letter, 1);
    }
    char* result = safe_string_outside(line, (size_t)safe_string_len(line));
    safe_release(line);
    return result;
}

/* ===== Bytes Support ===== */

typedef struct {
    uint8_t* data;
    int64_t length;
} SAFEBytes;

static inline SAFEBytes* safe_bytes_new(int64_t length) {
    if (length < 0) {
        safe_fail("balloc: invalid size %lld", (long long)length);
    }
    safe_size_check("bytes", (uint64_t)length);
    SAFEBytes* b = (SAFEBytes*)safe_alloc(sizeof(SAFEBytes) + (size_t)length, SAFE_KIND_BYTES, 0);
    b->length = length;
    b->data = (uint8_t*)(b + 1); /* in the same block */
    memset(b->data, 0, (size_t)length);
    return b;
}

static inline int64_t safe_bytes_get(SAFEBytes* b, int64_t index) {
    if (index < 0 || index >= b->length) {
        safe_fail("bget: index out of bounds %lld (length %lld)", (long long)index, (long long)b->length);
    }
    return b->data[index];
}

static inline SAFEBytes* safe_bytes_set(SAFEBytes* b, int64_t index, int64_t value) {
    if (index < 0 || index >= b->length) {
        safe_fail("bset: index out of bounds %lld", (long long)index);
    }
    if (value < 0 || value > 255) safe_fail("bset: value must be 0-255, got %lld", (long long)value);
    SAFEBytes* result = safe_bytes_new(b->length);
    memcpy(result->data, b->data, b->length);
    result->data[index] = (uint8_t)value;
    return result;
}

static inline SAFEBytes* safe_bytes_slice(SAFEBytes* b, int64_t start, int64_t end) {
    if (start < 0 || end < start || end > b->length) {
        safe_fail("bslice: invalid range [%lld, %lld) for length %lld", (long long)start, (long long)end, (long long)b->length);
    }
    int64_t len = end - start;
    SAFEBytes* result = safe_bytes_new(len);
    memcpy(result->data, b->data + start, len);
    return result;
}

static inline SAFEBytes* safe_bytes_concat(SAFEBytes* a, SAFEBytes* b) {
    SAFEBytes* result = safe_bytes_new(a->length + b->length);
    memcpy(result->data, a->data, a->length);
    memcpy(result->data + a->length, b->data, b->length);
    return result;
}

static inline int64_t safe_bytes_len(SAFEBytes* b) {
    return b ? b->length : 0;
}

static inline SAFEBytes* safe_bytes_encode(const char* s) {
    const int64_t len = safe_string_len(s);
    SAFEBytes* b = safe_bytes_new(len);
    memcpy(b->data, s, len);
    return b;
}

static inline char* safe_bytes_decode(SAFEBytes* b) {
    return safe_string_outside((const char*)b->data, (size_t)b->length);
}

static inline void safe_width_check(const char* name, int64_t width) {
    if (width != 1 && width != 2 && width != 4 && width != 8) {
        safe_fail("%s: width must be 1, 2, 4, or 8, got %lld", name, (long long)width);
    }
}

static inline SAFEBytes* safe_bytes_pack(int64_t value, int64_t width) {
    safe_width_check("bpack", width);
    SAFEBytes* b = safe_bytes_new(width);
    for (int64_t i = width - 1; i >= 0; i--) {
        b->data[i] = (uint8_t)(value >> ((width - 1 - i) * 8));
    }
    return b;
}

static inline int64_t safe_bytes_unpack(SAFEBytes* b, int64_t offset, int64_t width) {
    safe_width_check("bunpack", width);
    if (offset < 0 || width < 0 || width > b->length || offset > b->length - width) {
        safe_fail("bunpack: out of bounds at offset %lld width %lld", (long long)offset, (long long)width);
    }
    uint64_t result = 0;
    for (int64_t i = 0; i < width; i++) {
        result = (result << 8) | b->data[offset + i];
    }
    return (int64_t)result;
}

static inline SAFEBytes* safe_bytes_patch(SAFEBytes* b, int64_t offset, SAFEBytes* patch) {
    if (offset < 0 || offset > b->length - patch->length) {
        safe_fail("bpatch: patch at %lld length %lld exceeds buffer length %lld", (long long)offset, (long long)patch->length, (long long)b->length);
    }
    SAFEBytes* result = safe_bytes_new(b->length);
    memcpy(result->data, b->data, b->length);
    memcpy(result->data + offset, patch->data, patch->length);
    return result;
}

static inline int64_t safe_bytes_compare(SAFEBytes* a, SAFEBytes* b) {
    int64_t min = a->length < b->length ? a->length : b->length;
    for (int64_t i = 0; i < min; i++) {
        if (a->data[i] != b->data[i]) return a->data[i] < b->data[i] ? -1 : 1;
    }
    if (a->length != b->length) return a->length < b->length ? -1 : 1;
    return 0;
}

static inline char* safe_bytes_hex(SAFEBytes* b) {
    char* hex = safe_string_alloc((size_t)b->length * 2);
    for (int64_t i = 0; i < b->length; i++) {
        sprintf(hex + i * 2, "%02x", b->data[i]);
    }
    return hex;
}

/* ===== Hash Functions ===== */

static inline int64_t safe_hash_fnv(SAFEBytes* b) {
    uint64_t hash = 0xcbf29ce484222325ULL;
    for (int64_t i = 0; i < b->length; i++) {
        hash ^= b->data[i];
        hash *= 0x100000001b3ULL;
    }
    return (int64_t)hash;
}

static inline int64_t safe_hash_crc(SAFEBytes* b) {
    uint32_t crc = 0xFFFFFFFF;
    for (int64_t i = 0; i < b->length; i++) {
        crc ^= b->data[i];
        for (int j = 0; j < 8; j++) {
            crc = (crc >> 1) ^ (0xEDB88320 & -(crc & 1));
        }
    }
    return (int64_t)(crc ^ 0xFFFFFFFF);
}

static inline int64_t safe_hash_murmur(SAFEBytes* b) {
    const uint64_t c1 = 0x87c37b91114253d5ULL;
    const uint64_t c2 = 0x4cf5ad432745937fULL;
    int64_t length = b->length;
    uint64_t h1 = 0;
    int blocks = length / 8;
    for (int i = 0; i < blocks; i++) {
        uint64_t k1 = 0;
        for (int j = 7; j >= 0; j--) {
            k1 = (k1 << 8) | b->data[i * 8 + j];
        }
        k1 *= c1;
        k1 = (k1 << 31) | (k1 >> 33);
        k1 *= c2;
        h1 ^= k1;
        h1 = (h1 << 27) | (h1 >> 37);
        h1 = h1 * 5 + 0x52dce729;
    }
    uint64_t k1 = 0;
    int tail = blocks * 8;
    switch (length - tail) {
        case 7: k1 ^= (uint64_t)b->data[tail + 6] << 48; /* fall through */
        case 6: k1 ^= (uint64_t)b->data[tail + 5] << 40; /* fall through */
        case 5: k1 ^= (uint64_t)b->data[tail + 4] << 32; /* fall through */
        case 4: k1 ^= (uint64_t)b->data[tail + 3] << 24; /* fall through */
        case 3: k1 ^= (uint64_t)b->data[tail + 2] << 16; /* fall through */
        case 2: k1 ^= (uint64_t)b->data[tail + 1] << 8;  /* fall through */
        case 1:
            k1 ^= b->data[tail];
            k1 *= c1;
            k1 = (k1 << 31) | (k1 >> 33);
            k1 *= c2;
            h1 ^= k1;
    }
    h1 ^= length;
    h1 ^= h1 >> 33;
    h1 *= 0xff51afd7ed558ccdULL;
    h1 ^= h1 >> 33;
    h1 *= 0xc4ceb9fe1a85ec53ULL;
    h1 ^= h1 >> 33;
    return (int64_t)h1;
}

static inline char* safe_getenv(const char* name) {
    const char* value = safe_string_whole(name) ? getenv(name) : NULL;
    return value ? safe_string_new(value) : SAFE_TEXT("");
}

/* ===== Files =====
 * Like the Java targets: a file handle reads the whole file when it is opened and writes when it is
 * closed, a stream and a binary handle work on the open file. All share one sequence of numbers. */

/* Why the last function failed: a string that the caller owns. */
static char* safe_problem;

typedef struct {
    char kind; /* 'f' file, 's' stream, 'b' binary, or 0 if this place is free */
    char mode; /* 'r', 'w' or 'a'; '+' for reading and writing */
    char last; /* 'r' or 'w': what a binary handle did last */
    int64_t id;
    char* path;
    char* text;
    FILE* file;
} SAFEHandle;

static SAFEHandle* safe_handles;
static int safe_handle_places;
static int64_t safe_handle_next;

/* The reason in errno, in the words of Java. */
static inline const char* safe_reason(const char* path) {
    static char text[PATH_MAX + 128];
    if (safe_escape[0]) return safe_escape;
    if (errno == ENOENT || errno == EACCES || errno == ENOTEMPTY) return path;
    snprintf(text, sizeof(text), "%s: %s", path, strerror(errno));
    return text;
}

static inline void* safe_refuse(const char* format, ...) {
    char text[2 * PATH_MAX];
    va_list arguments;
    va_start(arguments, format);
    vsnprintf(text, sizeof(text), format, arguments);
    va_end(arguments);
    safe_problem = safe_string_new(text);
    return NULL;
}

/* Functions with a path see what binary handles have written so far. */
static inline const char* safe_path(const char* path) {
    for (int i = 0; i < safe_handle_places; i++) {
        if (safe_handles[i].kind == 'b' && safe_handles[i].last == 'w') fflush(safe_handles[i].file);
    }
    return safe_resolve(path);
}

static inline bool safe_is_directory(const char* path) {
    struct stat info;
    return stat(path, &info) == 0 && S_ISDIR(info.st_mode);
}

/* The text of a file, or NULL. `action` starts the error text. */
static inline char* safe_slurp(const char* path, const char* action) {
    const char* target = safe_path(path);
    FILE* f = target ? fopen(target, "r") : NULL;
    if (!f) return (char*)safe_refuse("%s: %s", action, safe_reason(target));
    struct stat info;
    const bool known = fstat(fileno(f), &info) == 0;
    if (known && S_ISDIR(info.st_mode)) {
        fclose(f);
        return (char*)safe_refuse("%s: Is a directory", action);
    }
    if (known && S_ISREG(info.st_mode) && info.st_size > safe_policy.limits.file) {
        fclose(f);
        return (char*)safe_refuse("File exceeds the %d-byte read limit: %s", safe_policy.limits.file, path);
    }
    const size_t size = known && S_ISREG(info.st_mode) ? (size_t)info.st_size : 0;
    char* text = safe_string_alloc(size);
    const size_t length = fread(text, 1, size, f);
    safe_string_block(text)->length = (uint32_t)length;
    text[length] = '\0';
    char more[4096]; /* pipes and devices have no size */
    for (size_t read; (read = fread(more, 1, sizeof(more), f)) > 0;) {
        if (safe_string_len(text) + (int64_t)read > safe_policy.limits.file) {
            fclose(f);
            safe_release(text);
            return (char*)safe_refuse("File exceeds the %d-byte read limit: %s", safe_policy.limits.file, path);
        }
        text = safe_string_extend(text, more, read);
    }
    const int problem = ferror(f) ? errno : 0;
    fclose(f);
    if (problem) {
        safe_release(text);
        return (char*)safe_refuse("%s: %s", action, strerror(problem));
    }
    if (safe_utf8_valid(text, (int)safe_string_len(text))) return text;
    safe_release(text);
    return (char*)safe_refuse("%s: not valid UTF-8 text", action);
}

/* Writes a file whose path is resolved. */
static inline bool safe_spill(const char* target, const char* text, const char* mode) {
    FILE* f = target ? fopen(target, mode) : NULL;
    if (!f) return false;
    const size_t length = (size_t)safe_string_len(text);
    const bool written = fwrite(text, 1, length, f) == length;
    return fclose(f) == 0 && written;
}

/* --- Functions with a path --- */

static inline char* safe_load(const char* path) { return safe_slurp(path, "Cannot read file"); }

static inline char* safe_rawread(const char* path) {
    char* text = safe_load(path);
    if (!text) safe_fail("%s", safe_problem);
    return text;
}

static inline bool safe_save(const char* path, const char* content) {
    const char* target = safe_path(path);
    if (safe_spill(target, content, "w")) return true;
    safe_refuse("Cannot write file: %s", safe_reason(target));
    return false;
}

static inline void safe_rawwrite(const char* path, const char* content) {
    if (!safe_save(path, content)) safe_fail("%s", safe_problem);
}

static inline void safe_append(const char* path, const char* content) {
    const char* target = safe_path(path);
    if (!safe_spill(target, content, "a")) safe_fail("Cannot append to file: %s", safe_reason(target));
}

static inline SAFEList* safe_pathlines(const char* path) {
    char* text = safe_rawread(path);
    SAFEList* list = safe_list_new_typed(SAFE_KIND_STRING);
    for (const char *line = text, *end = text + safe_string_len(text); line < end; line++) {
        const char* start = line;
        while (line < end && *line != '\r' && *line != '\n') line++;
        list = safe_list_push(list, safe_string_part(start, (size_t)(line - start)));
        if (line[0] == '\r' && line[1] == '\n') line++;
    }
    safe_release(text);
    return list;
}

static inline int safe_exists(const char* path) {
    const char* target = safe_path(path);
    return target && access(target, F_OK) == 0;
}

static inline int safe_delete(const char* path) {
    const char* target = safe_path(path);
    if (target && remove(target) == 0) return 1;
    if (target && errno == ENOENT) return 0;
    safe_fail("Cannot delete file: %s", safe_reason(target));
}

static inline SAFEList* safe_listdir(const char* path) {
    const char* target = safe_path(path);
    DIR* directory = target ? opendir(target) : NULL;
    if (!directory) {
        safe_fail_text("Cannot list directory '", path, "': %s", target && errno == ENOTDIR ? target : safe_reason(target));
    }
    SAFEList* list = safe_list_new_typed(SAFE_KIND_STRING);
    for (struct dirent* entry; (entry = readdir(directory)) != NULL;) {
        if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0) continue;
        list = safe_list_push(list, safe_string_new(entry->d_name));
    }
    closedir(directory);
    SAFEList* sorted = safe_list_sort(list, 2);
    safe_release(list);
    return sorted;
}

/* Also makes the directories above it. */
static inline bool safe_mkdir(const char* path) {
    const char* target = safe_path(path);
    char part[PATH_MAX];
    if (!target || strlen(target) >= sizeof(part)) return false;
    strcpy(part, target);
    for (char* end = part; *end; end++) {
        if (*end != '/' || end == part) continue;
        *end = '\0';
        mkdir(part, 0777);
        *end = '/';
    }
    return mkdir(part, 0777) == 0 || safe_is_directory(part);
}

static inline bool safe_rmdir(const char* path) {
    const char* target = safe_path(path);
    return target && safe_is_directory(target) && remove(target) == 0;
}

static inline bool safe_isdir(const char* path) {
    const char* target = safe_path(path);
    return target && safe_is_directory(target);
}

/* --- Handles --- */

static inline SAFEHandle* safe_handle(int64_t id, char kind) {
    for (int i = 0; i < safe_handle_places; i++) {
        if (safe_handles[i].kind == kind && safe_handles[i].id == id) return &safe_handles[i];
    }
    return NULL;
}

/* Closes a handle. Returns false, with errno, if its text cannot be written. */
static inline bool safe_handle_close(SAFEHandle* handle) {
    safe_escape[0] = '\0';
    bool written = true;
    if (handle->file) written = fclose(handle->file) == 0;
    else if (handle->mode != 'r') written = safe_spill(handle->path, handle->text, handle->mode == 'w' ? "w" : "a");
    const int problem = errno;
    safe_release(handle->path);
    safe_release(handle->text);
    memset(handle, 0, sizeof(*handle));
    errno = problem;
    return written;
}

static void safe_handles_close(void) {
    for (int i = 0; i < safe_handle_places; i++) if (safe_handles[i].kind) safe_handle_close(&safe_handles[i]);
}

static inline int64_t safe_handle_new(char kind, char mode, const char* path, char* text, FILE* file) {
    int place = 0;
    while (place < safe_handle_places && safe_handles[place].kind) place++;
    if (place == safe_handle_places) {
        if (!safe_handles) atexit(safe_handles_close);
        safe_handle_places = place ? place * 2 : 8;
        safe_handles = (SAFEHandle*)safe_xrealloc(safe_handles, (size_t)safe_handle_places * sizeof(SAFEHandle));
        memset(safe_handles + place, 0, (size_t)(safe_handle_places - place) * sizeof(SAFEHandle));
    }
    safe_handles[place] = (SAFEHandle){kind, mode, 'r', safe_handle_next, safe_string_new(path), text, file};
    return safe_handle_next++;
}

/* Is `mode` one of the letters r, w and a? If not, `problem` is the start of the message. */
static inline bool safe_mode(const char* mode, const char* problem) {
    if (safe_string_len(mode) == 1 && (mode[0] == 'r' || mode[0] == 'w' || mode[0] == 'a')) return true;
    const char* end = ". Use r, w, or a";
    char* text = safe_string_extend(safe_string_new(problem), mode, (size_t)safe_string_len(mode));
    safe_problem = safe_string_extend(text, end, strlen(end));
    return false;
}

static inline int64_t safe_fopen(const char* path, const char* mode, char** name) {
    if (!safe_mode(mode, "Invalid mode: ")) {
        return -1;
    }
    char* text = mode[0] == 'r' ? safe_slurp(path, "Cannot open file") : SAFE_TEXT("");
    if (!text) return -1;
    const char* target = safe_path(path);
    if (!target) {
        safe_refuse("Cannot open file: %s", safe_escape);
        return -1;
    }
    *name = safe_string_new(path);
    return safe_handle_new('f', mode[0], target, text, NULL);
}

static inline void safe_fclose(int64_t id) {
    SAFEHandle* handle = safe_handle(id, 'f');
    if (!handle) return;
    char path[PATH_MAX];
    snprintf(path, sizeof(path), "%s", handle->path);
    if (!safe_handle_close(handle)) safe_fail("Cannot write file on close: %s", safe_reason(path));
}

/* The handle of an open file, or NULL. */
static inline SAFEHandle* safe_reading(int64_t id, const char* what) {
    SAFEHandle* handle = safe_handle(id, 'f');
    if (!handle) return (SAFEHandle*)safe_refuse("Invalid or closed file handle");
    if (handle->mode != 'r') return (SAFEHandle*)safe_refuse("Cannot read %sfrom a write-mode handle", what);
    return handle;
}

static inline char* safe_fread(int64_t id) {
    SAFEHandle* handle = safe_reading(id, "");
    return handle ? (char*)safe_retain(handle->text) : NULL;
}

static inline SAFEList* safe_flines(int64_t id) {
    SAFEHandle* handle = safe_reading(id, "lines ");
    return handle ? safe_string_split(handle->text, SAFE_TEXT("\n")) : NULL;
}

static inline bool safe_fwrite(int64_t id, const char* content) {
    SAFEHandle* handle = safe_handle(id, 'f');
    if (!handle) return safe_refuse("Invalid or closed file handle");
    if (handle->mode == 'r') return safe_refuse("Cannot write to a read-mode handle");
    const int64_t length = safe_string_len(content);
    if (safe_string_len(handle->text) + length > safe_policy.limits.file) {
        return safe_refuse("Buffered write exceeds the %d-byte limit", safe_policy.limits.file);
    }
    handle->text = safe_string_extend(handle->text, content, (size_t)length);
    return true;
}

static inline bool safe_fvalid(int64_t id) { return safe_handle(id, 'f') != NULL; }

/* --- Streams --- */

static inline int64_t safe_sopen(const char* path, const char* mode, char** name) {
    const char* target = safe_path(path);
    if (target && !safe_mode(mode, "Cannot open stream: Invalid stream mode: ")) {
        return -1;
    }
    FILE* f = target ? fopen(target, mode) : NULL;
    if (!f) {
        safe_refuse("Cannot open stream: %s", safe_reason(target));
        return -1;
    }
    *name = safe_string_new(target);
    return safe_handle_new('s', mode[0], target, NULL, f);
}

static inline void safe_sclose(int64_t id) {
    SAFEHandle* handle = safe_handle(id, 's');
    if (handle && !safe_handle_close(handle)) safe_fail("sclose: %s", strerror(errno));
}

static inline SAFEHandle* safe_stream(int64_t id, const char* name) {
    SAFEHandle* handle = safe_handle(id, 's');
    if (!handle) safe_fail("%s: invalid stream handle", name);
    return handle;
}

/* Checks what a stream has read, which the caller hands over. */
static inline char* safe_stream_text(char* text, const char* name) {
    if (safe_utf8_valid(text, (int)safe_string_len(text))) return text;
    safe_release(text);
    return (char*)safe_refuse("%s: not valid UTF-8 text", name);
}

/* At most `count` characters, of at most safe_policy.limits.file bytes together; the text is empty at the
 * end of the file. */
static inline char* safe_sread(int64_t id, int64_t count) {
    SAFEHandle* handle = safe_stream(id, "sread");
    if (count < 0 || count > safe_policy.limits.file) {
        return (char*)safe_refuse("sread: invalid count %lld", (long long)count);
    }
    if (handle->mode != 'r') return (char*)safe_refuse("sread: stream is not open for reading");
    char* text = SAFE_TEXT("");
    for (int64_t i = 0; i < count; i++) {
        char letter[4];
        const int lead = fgetc(handle->file);
        if (lead == EOF) break;
        letter[0] = (char)lead;
        const size_t more = fread(letter + 1, 1, (size_t)safe_utf8_size(letter[0]) - 1, handle->file);
        if (safe_string_len(text) + (int64_t)more + 1 > safe_policy.limits.file) {
            safe_release(text);
            return (char*)safe_refuse("sread: text exceeds the %d-byte limit", safe_policy.limits.file);
        }
        text = safe_string_extend(text, letter, more + 1);
    }
    if (ferror(handle->file)) {
        safe_release(text);
        return (char*)safe_refuse("sread: %s", strerror(errno));
    }
    return safe_stream_text(text, "sread");
}

static inline bool safe_swrite(int64_t id, const char* content) {
    SAFEHandle* handle = safe_stream(id, "swrite");
    if (handle->mode == 'r') return safe_refuse("swrite: stream is not open for writing");
    const size_t length = (size_t)safe_string_len(content);
    if (fwrite(content, 1, length, handle->file) == length) return true;
    return safe_refuse("swrite: %s", strerror(errno));
}

static inline bool safe_sflush(int64_t id) {
    SAFEHandle* handle = safe_stream(id, "sflush");
    if (handle->mode == 'r' || fflush(handle->file) == 0) return true;
    return safe_refuse("sflush: %s", strerror(errno));
}

/* Reads one line without its end (\n, \r or \r\n), of at most safe_policy.limits.file bytes. Returns 1
 * and sets *out, or 0 at the end of the file, or -1 if it fails. */
static inline int safe_sline(int64_t id, char** out) {
    SAFEHandle* handle = safe_stream(id, "sline");
    if (handle->mode != 'r') return safe_refuse("sline: stream is not open for reading"), -1;
    FILE* f = handle->file;
    int c = fgetc(f);
    if (c == EOF) return ferror(f) ? safe_refuse("sline: %s", strerror(errno)), -1 : 0;
    char* text = SAFE_TEXT("");
    while (c != EOF && c != '\n') {
        if (c == '\r') {
            const int next = fgetc(f);
            if (next != '\n' && next != EOF) ungetc(next, f); /* a \r alone also ends the line */
            break;
        }
        if (safe_string_len(text) >= safe_policy.limits.file) {
            safe_release(text);
            return safe_refuse("sline: line exceeds the %d-byte limit", safe_policy.limits.file), -1;
        }
        const char letter = (char)c;
        text = safe_string_extend(text, &letter, 1);
        c = fgetc(f);
    }
    *out = safe_stream_text(text, "sline");
    return *out ? 1 : -1;
}

/* --- Binary files --- */

static inline int64_t safe_bopen(const char* path, const char* mode) {
    const char* target = safe_path(path);
    if (!target) safe_fail("bopen: cannot open file: %s", safe_escape);
    const bool both = safe_string_len(mode) == 2 && strcmp(mode, "rw") == 0;
    if (!both && (safe_string_len(mode) != 1 || (mode[0] != 'r' && mode[0] != 'w'))) {
        safe_fail_text("Invalid mode: ", mode, ". Use r, w, or rw");
    }
    if (safe_is_directory(target)) safe_fail("bopen: cannot open file: %s (Is a directory)", target);
    FILE* f = fopen(target, both ? "r+b" : mode[0] == 'r' ? "rb" : "w+b");
    if (!f && both && errno == ENOENT) f = fopen(target, "w+b");
    if (!f) safe_fail("bopen: cannot open file: %s (%s)", target, strerror(errno));
    return safe_handle_new('b', mode[0] == 'r' && !both ? 'r' : '+', target, NULL, f);
}

static inline void safe_bclose(int64_t id) {
    SAFEHandle* handle = safe_handle(id, 'b');
    if (handle && !safe_handle_close(handle)) safe_fail("bclose: %s", strerror(errno));
}

/* `next` is what the handle does now. C needs a seek between reading and writing. */
static inline FILE* safe_binary(int64_t id, const char* name, char next) {
    SAFEHandle* handle = safe_handle(id, 'b');
    if (!handle) safe_fail("%s: invalid handle %lld", name, (long long)id);
    if (next && next != handle->last) {
        fseek(handle->file, 0, SEEK_CUR);
        handle->last = next;
    }
    return handle->file;
}

static inline SAFEBytes* safe_bread(int64_t id, int64_t count) {
    if (count < 0 || count > safe_policy.limits.file) {
        safe_fail("bread: invalid read count %lld", (long long)count);
    }
    FILE* f = safe_binary(id, "bread", 'r');
    SAFEBytes* bytes = safe_bytes_new(count);
    bytes->length = (int64_t)fread(bytes->data, 1, (size_t)count, f);
    return bytes;
}

static inline int64_t safe_bwrite(int64_t id, SAFEBytes* data) {
    FILE* f = safe_binary(id, "bwrite", 'w');
    const size_t length = (size_t)data->length;
    errno = EBADF; /* not set by every C library if the file is open for reading only */
    if (fwrite(data->data, 1, length, f) != length) safe_fail("bwrite: %s", strerror(errno));
    return data->length;
}

static inline void safe_bseek(int64_t id, int64_t offset) {
    FILE* f = safe_binary(id, "bseek", 0);
    if (offset < 0) safe_fail("bseek: invalid offset %lld", (long long)offset);
    fseek(f, offset, SEEK_SET);
}

static inline int64_t safe_bsize(const char* path) {
    const char* target = safe_path(path);
    if (!target) safe_fail("bsize: %s", safe_escape);
    struct stat info;
    return stat(target, &info) == 0 ? (int64_t)info.st_size : 0;
}

static inline void safe_bflush(int64_t id) { fflush(safe_binary(id, "bflush", 0)); }

#endif
