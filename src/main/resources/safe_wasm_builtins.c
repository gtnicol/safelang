/*
 * The runtime for WebAssembly. It is compiled to safe_wasm_builtins.wasm (scripts/compile_builtins.sh), which every
 * compiled program loads and shares its memory with. Numbers, text, files and the other builtins come from the same
 * headers as in the runtime for C. This file has what is different: the memory, the values and the collections.
 */
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <math.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include <wasi/api.h>

#include "safe_common.h"
#include "safe_policy.h"
#include "safe_refcount.h"

#define EXPORT(name) __attribute__((export_name(#name)))

/* ===== Memory =====
 *
 * 0          the stack of this file
 * 1 MiB      the constants and variables of this file
 * SHARED     what the compiled code uses directly, see SAFEShared
 * then       the texts of the program, whose end is the argument of safe_set_heap
 * then       the heap
 *
 * WasmRuntime.java has the same addresses. */

#define SAFE_SHARED_ADDRESS 0x200000

/* A number that does not fit into a value. */
typedef struct {
    SAFEHeader header;
    int64_t bits;
} SAFENumber;

enum { NUMBER_ZERO, NUMBER_MINUS_ZERO, NUMBER_INFINITY, NUMBER_MINUS_INFINITY, NUMBER_NAN, NUMBERS };

typedef struct {
    int32_t depth; /* calls inside each other now */
    int32_t limit; /* and at most */
    int32_t none, unused; /* what a value that is not an enum has as its type */
    SAFENumber numbers[NUMBERS];
} SAFEShared;

#define shared (*(SAFEShared*)SAFE_SHARED_ADDRESS)

/* Free memory is kept in one list for each size: 16 bytes, 32, and so on to 256, and then four sizes for each
 * power of two. */
#define SIZES 108

static uint32_t heap_start, heap_end;
static uint32_t heap_free[SIZES];

static inline int chunk_size(size_t bytes, size_t* size) {
    if (bytes <= 256) {
        const int index = bytes ? (int)((bytes + 15) / 16) - 1 : 0;
        *size = (size_t)(index + 1) * 16;
        return index;
    }
    const int power = 31 - __builtin_clz((uint32_t)bytes - 1);
    const uint32_t step = 1u << (power - 2);
    const uint32_t part = ((uint32_t)bytes - 1 - (1u << power)) / step;
    *size = (1u << power) + (part + 1) * step;
    return 16 + (power - 8) * 4 + (int)part;
}

/* Memory for at least `bytes`, and which size it has, or NULL. */
static inline void* chunk_new(size_t bytes, int* index) {
    if (bytes > 0x70000000) return NULL;
    size_t size;
    *index = chunk_size(bytes, &size);
    const uint32_t reused = heap_free[*index];
    if (reused) {
        heap_free[*index] = *(uint32_t*)reused;
        return (void*)reused;
    }
    const uint64_t end = (uint64_t)heap_end + size;
    const uint64_t pages = __builtin_wasm_memory_size(0);
    if (end > pages * 65536) {
        const uint64_t more = (end - pages * 65536 + 65535) / 65536;
        if (__builtin_wasm_memory_grow(0, more > 16 ? more : 16) == (size_t)-1
            && __builtin_wasm_memory_grow(0, more) == (size_t)-1) return NULL;
    }
    void* chunk = (void*)heap_end;
    heap_end = (uint32_t)end;
    return chunk;
}

static inline void chunk_free(void* chunk, int index) {
    *(uint32_t*)chunk = heap_free[index];
    heap_free[index] = (uint32_t)chunk;
}

/* The functions of the C library use the same memory. A number in front of a block tells its size. */
void* malloc(size_t bytes) {
    int index;
    int64_t* chunk = (int64_t*)chunk_new(bytes + 8, &index);
    if (!chunk) {
        errno = ENOMEM;
        return NULL;
    }
    *chunk = index;
    return chunk + 1;
}

void free(void* block) {
    if (block) chunk_free((int64_t*)block - 1, (int)((int64_t*)block)[-1]);
}

void* calloc(size_t count, size_t size) {
    size_t bytes;
    if (__builtin_mul_overflow(count, size, &bytes)) return NULL;
    void* block = malloc(bytes);
    return block ? memset(block, 0, bytes) : NULL;
}

void* realloc(void* block, size_t bytes) {
    if (!block) return malloc(bytes);
    const int index = (int)((int64_t*)block)[-1];
    size_t size, old;
    if (bytes <= 0x70000000 && chunk_size(bytes + 8, &size) == index) return block;
    void* result = malloc(bytes);
    if (!result) return NULL;
    old = index < 16 ? (size_t)(index + 1) * 16 - 8 : ((size_t)(5 + (index - 16) % 4) << (6 + (index - 16) / 4)) - 8;
    memcpy(result, block, old < bytes ? old : bytes);
    free(block);
    return result;
}

/* The names that the C library itself uses. */
void* __libc_malloc(size_t bytes) { return malloc(bytes); }
void* __libc_calloc(size_t count, size_t size) { return calloc(count, size); }
void __libc_free(void* block) { free(block); }

/* The compiler calls this for a multiplication that checks for overflow. */
__int128 __multi3(__int128 a, __int128 b) {
    const uint64_t x = (uint64_t)a, y = (uint64_t)b;
    const uint64_t low = (x & UINT32_MAX) * (y & UINT32_MAX);
    const uint64_t left = (x >> 32) * (y & UINT32_MAX) + (low >> 32);
    const uint64_t right = (x & UINT32_MAX) * (y >> 32) + (left & UINT32_MAX);
    const uint64_t high = (x >> 32) * (y >> 32) + (left >> 32) + (right >> 32)
        + (uint64_t)(a >> 64) * y + x * (uint64_t)(b >> 64);
    return (__int128)(((unsigned __int128)high << 64) | (right << 32) | (low & UINT32_MAX));
}

_Noreturn static void safe_oom(void) { safe_fail("safe: out of memory"); }

static inline void* safe_xmalloc(size_t bytes) {
    void* block = malloc(bytes);
    if (!block) safe_oom();
    return block;
}

static inline void* safe_xrealloc(void* block, size_t bytes) {
    void* result = realloc(block, bytes);
    if (!result) safe_oom();
    return result;
}

/* ===== Values =====
 *
 * A value has 64 bits. The last four tell what it is:
 *
 *   0             an int of 60 bits, in the other bits
 *   13            a uint of 60 bits
 *   3, 4, 11, 12  a float, whose bits are rotated left by four. That fits for all from 2^-255 up to 2^257, with
 *                 either sign.
 *   1             the address of a SAFENumber, for all other numbers. Without an address it is `void`.
 *   2             a boolean
 *   others        the address of a block, with a SAFEHeader in front of it
 *
 * A number that fits into a value is never a SAFENumber, so ints with different bits are different. The compiled code
 * knows this too, see WasmRuntime.java. */

typedef int64_t Value;

enum {
    TAG_INT = 0, TAG_NUMBER = 1, TAG_BOOL = 2, TAG_FLOAT = 3, TAG_LIST = 5, TAG_MAP = 6, TAG_SET = 7, TAG_STRING = 8,
    TAG_ENUM = 9, TAG_OBJECT = 10, TAG_UINT = 13, TAG_CLOSURE = 14, TAG_BYTES = 15,
    TAG_VOID = TAG_NUMBER, /* what kind() says about it */
};

#define VOID ((Value)TAG_VOID)
#define FALSE ((Value)TAG_BOOL)
#define TRUE ((Value)(16 | TAG_BOOL))

/* Kinds of blocks that only this file has. */
enum { KIND_INT = 11, KIND_UINT = 12, KIND_FLOAT = 13 };

/* The tags with an address, and those of them whose blocks refer to other blocks. */
#define COUNTED 0xC7E2
#define CONTAINERS 0x46E0

static inline int tag_of(Value value) { return (int)(value & 15); }
static inline void* block_of(Value value) { return (void*)(uint32_t)((uint64_t)value >> 4); }
static inline Value value_of(const void* block, int tag) { return (Value)((uint64_t)(uint32_t)block << 4) | tag; }
static inline bool is_counted(Value value) { return COUNTED >> tag_of(value) & 1; }
static inline bool is_container(Value value) { return CONTAINERS >> tag_of(value) & 1; }
static inline bool is_float(Value value) { return ((value + 1) & 6) == 4; }

/* What a value is: TAG_INT, TAG_UINT and TAG_FLOAT for all numbers, and TAG_VOID. */
static inline int kind(Value value) {
    const int tag = tag_of(value);
    if (is_float(value)) return TAG_FLOAT;
    if (tag != TAG_NUMBER || value == VOID) return tag;
    switch (((SAFENumber*)((char*)block_of(value) - sizeof(SAFEHeader)))->header.kind) {
        case KIND_INT: return TAG_INT;
        case KIND_UINT: return TAG_UINT;
        default: return TAG_FLOAT;
    }
}

static const char* label(Value value) {
    static const char* const labels[] = {"INT", "VOID", "BOOLEAN", "FLOAT", "FLOAT", "LIST", "MAP", "SET", "STRING",
        "ENUM", "OBJECT", "FLOAT", "FLOAT", "UINT", "FUNCTION", "BYTES"};
    const int tag = kind(value);
    return tag == TAG_LIST && ((SAFEHeader*)block_of(value))[-1].meta & 1 ? "TUPLE" : labels[tag];
}

/* ===== Blocks ===== */

#include "safe_text.h"

/* A new block with one reference, which belongs to the caller. */
static inline void* safe_alloc(size_t size, uint8_t kind, uint16_t meta) {
    int index;
    SAFEHeader* header = (SAFEHeader*)chunk_new(sizeof(SAFEHeader) + size, &index);
    if (!header) safe_oom();
    header->refs = 1;
    header->kind = kind;
    header->meta = meta;
    header->size_class = (uint8_t)index;
    return header + 1;
}

static inline void safe_free_block(void* body) {
    SAFEHeader* header = safe_header(body);
    if (header->kind == SAFE_KIND_STRING) {
        if (header->meta == 2) safe_place_forget((char*)body);
        free(safe_string_block((char*)body));
    } else {
        chunk_free(header, header->size_class);
    }
}

EXPORT(safe_block) void* safe_block(int size, int kind) { return safe_alloc((size_t)size, (uint8_t)kind, 0); }

EXPORT(safe_keep) Value safe_keep(Value value) {
    if (is_counted(value)) safe_retain(block_of(value));
    return value;
}

EXPORT(safe_drop) void safe_drop(Value value) {
    if (is_counted(value)) safe_release(block_of(value));
}

/* ===== Collections ===== */

/* Bits of `meta` of a list, map or set: the list is a tuple, and it can hold a container. */
enum { META_TUPLE = 1, META_NESTED = 2 };

typedef struct {
    int32_t length, capacity;
    Value items[];
} SAFEList;

typedef struct {
    Value key, value;
    uint32_t hash;
} SAFEEntry;

/* A map, or a set, whose values are VOID. The entries are in the order in which they were added. `places` has a power
 * of two of numbers: zero, or one more than the position of the entry whose hash leads there. */
typedef struct {
    int32_t length, capacity;
    SAFEEntry* entries;
    uint32_t* places;
} SAFEMap;

/* Structs, enum values and closures. The compiled code creates them. */
typedef struct { int32_t type, count; Value fields[]; } SAFEObject;
typedef struct __attribute__((packed)) { int32_t type, variant, count; Value fields[]; } SAFEVariant;
typedef struct { int32_t function, count; Value captures[]; } SAFEClosure;

static inline SAFEList* list_of(Value value) { return (SAFEList*)block_of(value); }
static inline SAFEMap* map_of(Value value) { return (SAFEMap*)block_of(value); }

static inline int safe_cyclic(SAFEHeader* header) {
    switch (header->kind) {
        case SAFE_KIND_LIST: case SAFE_KIND_MAP: case SAFE_KIND_SET: return header->meta & META_NESTED;
        case SAFE_KIND_OBJECT: case SAFE_KIND_ENUM: case SAFE_KIND_CLOSURE: return 1;
        default: return 0;
    }
}

static inline void visit_value(Value value, void (*visit)(void*)) {
    if (is_counted(value) && value != VOID) visit(block_of(value));
}

static inline void safe_children(void* body, void (*visit)(void*)) {
    switch (safe_header(body)->kind) {
        case SAFE_KIND_LIST: {
            SAFEList* list = (SAFEList*)body;
            for (int i = 0; i < list->length; i++) visit_value(list->items[i], visit);
            break;
        }
        case SAFE_KIND_MAP: case SAFE_KIND_SET: {
            SAFEMap* map = (SAFEMap*)body;
            for (int i = 0; i < map->length; i++) {
                visit_value(map->entries[i].key, visit);
                visit_value(map->entries[i].value, visit);
            }
            break;
        }
        case SAFE_KIND_OBJECT: case SAFE_KIND_CLOSURE: {
            SAFEObject* object = (SAFEObject*)body;
            for (int i = 0; i < object->count; i++) visit_value(object->fields[i], visit);
            break;
        }
        case SAFE_KIND_ENUM: {
            SAFEVariant* variant = (SAFEVariant*)body;
            for (int i = 0; i < variant->count; i++) visit_value(variant->fields[i], visit);
            break;
        }
        default: break;
    }
}

static inline void safe_free_buffers(void* body) {
    const int kind = safe_header(body)->kind;
    if (kind == SAFE_KIND_MAP || kind == SAFE_KIND_SET) free(((SAFEMap*)body)->entries);
}

static inline void safe_dispose(void* body) {
    safe_children(body, safe_release);
    safe_free_buffers(body);
}

#include "safe_collector.h"

/* --- Lists --- */

static SAFEList* list_new(int64_t capacity) {
    size_t size;
    chunk_size(sizeof(SAFEHeader) + sizeof(SAFEList) + (size_t)(capacity > 2 ? capacity : 2) * sizeof(Value), &size);
    size -= sizeof(SAFEHeader);
    SAFEList* list = (SAFEList*)safe_alloc(size, SAFE_KIND_LIST, 0);
    list->length = 0;
    list->capacity = (int32_t)((size - sizeof(SAFEList)) / sizeof(Value));
    return list;
}

static inline void note(void* body, Value value) {
    if (is_container(value)) safe_header(body)->meta |= META_NESTED;
}

/* The list with one more element. Takes over the references to both, and writes in place if there is no other
 * reference to the list. */
static SAFEList* list_add(SAFEList* list, Value value) {
    const int length = list->length;
    if (length >= safe_policy.limits.list) safe_fail("list size exceeds maximum of %d", safe_policy.limits.list);
    const bool own = safe_rc_count(safe_header(list)) == 1;
    if (!own || length == list->capacity) {
        SAFEList* result = list_new((int64_t)length * 2);
        memcpy(result->items, list->items, (size_t)length * sizeof(Value));
        safe_header(result)->meta = safe_header(list)->meta;
        if (own) list->length = 0; /* the elements move */
        else for (int i = 0; i < length; i++) safe_keep(list->items[i]);
        safe_release(list);
        list = result;
    }
    note(list, value);
    list->items[length] = value;
    list->length = length + 1;
    return list;
}

static SAFEList* list_copy(const SAFEList* list, int64_t from, int64_t to) {
    SAFEList* result = list_new(to - from);
    for (int64_t i = from; i < to; i++) result->items[result->length++] = safe_keep(list->items[i]);
    safe_header(result)->meta = safe_header((void*)list)->meta;
    return result;
}

/* What the shared builtins need. */
static inline SAFEList* safe_list_new_typed(int kind) {
    (void)kind;
    return list_new(0);
}
static inline SAFEList* safe_list_push(SAFEList* list, char* text) { return list_add(list, value_of(text, TAG_STRING)); }
static inline const char* safe_list_text(SAFEList* list, int64_t index) { return (char*)block_of(list->items[index]); }
static SAFEList* safe_list_sort(SAFEList* list, int kind);

#include "safe_builtins.h"

static inline SAFEBytes* bytes_of(Value value) { return (SAFEBytes*)block_of(value); }
static inline char* string_of(Value value) { return (char*)block_of(value); }

/* ===== Numbers ===== */

static Value number(int64_t bits, int kind) {
    int64_t* block = (int64_t*)safe_alloc(sizeof(int64_t), (uint8_t)kind, 0);
    *block = bits;
    return value_of(block, TAG_NUMBER);
}

static inline Value from_int(int64_t value) {
    const Value result = (Value)((uint64_t)value << 4);
    return result >> 4 == value ? result : number(value, KIND_INT);
}

static inline Value from_uint(uint64_t value) {
    return value >> 60 ? number((int64_t)value, KIND_UINT) : (Value)(value << 4) | TAG_UINT;
}

static inline Value from_bool(bool value) { return value ? TRUE : FALSE; }
static inline Value from_text(char* text) { return value_of(text, TAG_STRING); }
static inline Value from_bytes(SAFEBytes* bytes) { return value_of(bytes, TAG_BYTES); }
static inline Value from_list(SAFEList* list) { return value_of(list, TAG_LIST); }

static inline Value from_float(double value) {
    uint64_t bits;
    memcpy(&bits, &value, sizeof(bits));
    const Value result = (Value)(bits << 4 | bits >> 60);
    if (is_float(result)) return result;
    int fixed = -1;
    if (value == 0) fixed = bits ? NUMBER_MINUS_ZERO : NUMBER_ZERO;
    else if (isnan(value)) fixed = NUMBER_NAN;
    else if (isinf(value)) fixed = value > 0 ? NUMBER_INFINITY : NUMBER_MINUS_INFINITY;
    return fixed < 0 ? number((int64_t)bits, KIND_FLOAT) : value_of(&shared.numbers[fixed].bits, TAG_NUMBER);
}

/* The bits of an int, uint or boolean. */
static inline int64_t int_of(Value value) {
    const int tag = tag_of(value);
    if (tag == TAG_NUMBER) return *(int64_t*)block_of(value);
    return tag == TAG_UINT ? (int64_t)((uint64_t)value >> 4) : value >> 4;
}

static inline double float_of(Value value) {
    const uint64_t bits = is_float(value) ? (uint64_t)value >> 4 | (uint64_t)value << 60 : *(uint64_t*)block_of(value);
    double result;
    memcpy(&result, &bits, sizeof(result));
    return result;
}

static inline bool is_number(int kind) { return kind == TAG_INT || kind == TAG_UINT || kind == TAG_FLOAT; }

_Noreturn static void refuse(const char* action, Value value, const char* end) {
    safe_fail("Cannot %s %s%s", action, label(value), end);
}

_Noreturn static void refuse_both(const char* action, Value left, Value right) {
    safe_fail("Cannot %s %s and %s", action, label(left), label(right));
}

static double real(Value value) {
    switch (kind(value)) {
        case TAG_FLOAT: return float_of(value);
        case TAG_INT: case TAG_BOOL: case TAG_UINT: return (double)int_of(value);
        case TAG_STRING: return safe_float_val(string_of(value));
        default: refuse("convert", value, " to float");
    }
}

/* `type` is the type that a message names. */
static int64_t whole_as(Value value, const char* type) {
    switch (kind(value)) {
        case TAG_INT: case TAG_BOOL: case TAG_UINT: return int_of(value);
        case TAG_FLOAT: return safe_whole(float_of(value));
        case TAG_STRING: return safe_int_val(string_of(value), type);
        default: safe_fail("Cannot convert %s to %s", label(value), type);
    }
}

static inline int64_t whole(Value value) { return whole_as(value, "int"); }

static uint64_t natural(Value value) {
    const int64_t result = whole_as(value, "uint");
    if (result < 0) {
        const int tag = kind(value);
        if (tag == TAG_FLOAT) safe_fail("Cannot convert negative float to uint");
        safe_fail("Cannot convert negative %s to uint: %lld", tag == TAG_STRING ? "number" : "int", (long long)result);
    }
    return (uint64_t)result;
}

/* ===== Text of values ===== */

/* The names of all structs and enums. Line N is for type N: its name, and then its fields or variants, with a space
 * before each. */
static const char* struct_names;
static const char* enum_names;

EXPORT(safe_describe) void safe_describe(const char* structs, const char* enums) {
    struct_names = structs;
    enum_names = enums;
}

/* Word `word` of line `line`. */
static char* name_of(const char* names, int line, int word) {
    const char* end = names + safe_string_len(names);
    while (names < end && line > 0) if (*names++ == '\n') line--;
    while (names < end && word > 0) if (*names++ == ' ') word--;
    size_t length = 0;
    while (names + length < end && names[length] != ' ' && names[length] != '\n') length++;
    return safe_string_part(names, length);
}

static char* text(Value value);

static void add_items(SAFEBuilder* builder, const char* open, const Value* items, int count, const char* close) {
    safe_builder_add(builder, open);
    for (int i = 0; i < count; i++) {
        if (i > 0) safe_builder_add(builder, ", ");
        Value item;
        memcpy(&item, (const char*)items + (size_t)i * sizeof(Value), sizeof(Value));
        safe_builder_take(builder, text(item));
    }
    safe_builder_add(builder, close);
}

/* The text of a borrowed value. The caller owns the text. */
static char* text(Value value) {
    SAFEBuilder builder = safe_builder_new();
    switch (kind(value)) {
        case TAG_INT: return safe_string_val(int_of(value));
        case TAG_UINT: return safe_string_val_uint((uint64_t)int_of(value));
        case TAG_FLOAT: return safe_string_val_float(float_of(value));
        case TAG_BOOL: return safe_string_val_bool(value == TRUE);
        case TAG_STRING: return (char*)safe_retain(string_of(value));
        case TAG_BYTES: return safe_bytes_hex(bytes_of(value));
        case TAG_CLOSURE: return SAFE_TEXT("fn");
        case TAG_LIST: {
            const SAFEList* list = list_of(value);
            const bool tuple = safe_header((void*)list)->meta & META_TUPLE;
            add_items(&builder, tuple ? "(" : "[", list->items, list->length, tuple ? ")" : "]");
            break;
        }
        case TAG_SET: case TAG_MAP: {
            const bool set = tag_of(value) == TAG_SET;
            const SAFEMap* map = map_of(value);
            safe_builder_add(&builder, set ? "#{" : "{");
            for (int i = 0; i < map->length; i++) {
                if (i > 0) safe_builder_add(&builder, ", ");
                safe_builder_take(&builder, text(map->entries[i].key));
                if (set) continue;
                safe_builder_add(&builder, ": ");
                safe_builder_take(&builder, text(map->entries[i].value));
            }
            safe_builder_add(&builder, "}");
            break;
        }
        case TAG_OBJECT: {
            const SAFEObject* object = (SAFEObject*)block_of(value);
            safe_builder_take(&builder, name_of(struct_names, object->type, 0));
            safe_builder_add(&builder, " { ");
            for (int i = 0; i < object->count; i++) {
                if (i > 0) safe_builder_add(&builder, ", ");
                safe_builder_take(&builder, name_of(struct_names, object->type, i + 1));
                safe_builder_add(&builder, ": ");
                safe_builder_take(&builder, text(object->fields[i]));
            }
            safe_builder_add(&builder, " }");
            break;
        }
        case TAG_ENUM: {
            const SAFEVariant* variant = (SAFEVariant*)block_of(value);
            safe_builder_take(&builder, name_of(enum_names, variant->type, 0));
            safe_builder_add(&builder, ".");
            safe_builder_take(&builder, name_of(enum_names, variant->type, variant->variant + 1));
            if (variant->count) {
                add_items(&builder, "(", (const Value*)((const char*)variant + sizeof(SAFEVariant)), variant->count, ")");
            }
            break;
        }
        default: return SAFE_TEXT("void");
    }
    return safe_builder_finish(&builder);
}

/* ===== Equality and hashes ===== */

static uint32_t mix(uint64_t x) {
    x ^= x >> 33;
    x *= 0xff51afd7ed558ccdULL;
    x ^= x >> 33;
    x *= 0xc4ceb9fe1a85ec53ULL;
    return (uint32_t)(x ^ x >> 32);
}

static uint32_t mix_bytes(const void* bytes, size_t length) {
    uint32_t hash = 2166136261u;
    for (size_t i = 0; i < length; i++) hash = (hash ^ ((const uint8_t*)bytes)[i]) * 16777619u;
    return hash;
}

static uint32_t hash_of(Value value) {
    switch (kind(value)) {
        case TAG_INT: case TAG_UINT: return mix((uint64_t)int_of(value));
        case TAG_FLOAT: {
            const double number = float_of(value) + 0.0; /* the zeros are equal */
            uint64_t bits;
            memcpy(&bits, &number, sizeof(bits));
            return mix(bits);
        }
        case TAG_STRING: return mix_bytes(string_of(value), (size_t)safe_string_len(string_of(value)));
        case TAG_BYTES: return mix_bytes(bytes_of(value)->data, (size_t)bytes_of(value)->length);
        case TAG_LIST: {
            const SAFEList* list = list_of(value);
            uint32_t hash = 1;
            for (int i = 0; i < list->length; i++) hash = hash * 31 + hash_of(list->items[i]);
            return hash;
        }
        case TAG_MAP: case TAG_SET: return (uint32_t)map_of(value)->length;
        case TAG_OBJECT: {
            const SAFEObject* object = (SAFEObject*)block_of(value);
            uint32_t hash = (uint32_t)object->type;
            for (int i = 0; i < object->count; i++) hash = hash * 31 + hash_of(object->fields[i]);
            return hash;
        }
        case TAG_ENUM: {
            const SAFEVariant* variant = (SAFEVariant*)block_of(value);
            uint32_t hash = (uint32_t)variant->variant;
            for (int i = 0; i < variant->count; i++) hash = hash * 31 + hash_of(variant->fields[i]);
            return hash;
        }
        default: return mix((uint64_t)value);
    }
}

static bool equal(Value left, Value right);

static SAFEEntry* map_find(const SAFEMap* map, Value key, uint32_t hash) {
    if (!map->length) return NULL;
    const uint32_t mask = (uint32_t)map->capacity * 2 - 1;
    for (uint32_t i = hash & mask; map->places[i]; i = (i + 1) & mask) {
        SAFEEntry* entry = &map->entries[map->places[i] - 1];
        if (entry->hash == hash && equal(entry->key, key)) return entry;
    }
    return NULL;
}

static inline SAFEEntry* map_get(const SAFEMap* map, Value key) { return map_find(map, key, hash_of(key)); }

static bool equal(Value left, Value right) {
    if (left == right) return true;
    const int tag = kind(left);
    if (tag != kind(right)) return false;
    switch (tag) {
        case TAG_INT: case TAG_UINT: return int_of(left) == int_of(right);
        case TAG_FLOAT: return safe_float_same(float_of(left), float_of(right));
        case TAG_STRING: return safe_string_same(string_of(left), string_of(right));
        case TAG_BYTES: {
            const SAFEBytes *a = bytes_of(left), *b = bytes_of(right);
            return a->length == b->length && memcmp(a->data, b->data, (size_t)a->length) == 0;
        }
        case TAG_LIST: {
            const SAFEList *a = list_of(left), *b = list_of(right);
            if (a->length != b->length || (safe_header((void*)a)->meta ^ safe_header((void*)b)->meta) & META_TUPLE) {
                return false;
            }
            for (int i = 0; i < a->length; i++) if (!equal(a->items[i], b->items[i])) return false;
            return true;
        }
        case TAG_MAP: case TAG_SET: {
            const SAFEMap *a = map_of(left), *b = map_of(right);
            if (a->length != b->length) return false;
            for (int i = 0; i < a->length; i++) {
                const SAFEEntry* entry = map_find(b, a->entries[i].key, a->entries[i].hash);
                if (!entry || !equal(entry->value, a->entries[i].value)) return false;
            }
            return true;
        }
        case TAG_OBJECT: {
            const SAFEObject *a = (SAFEObject*)block_of(left), *b = (SAFEObject*)block_of(right);
            if (a->type != b->type || a->count != b->count) return false;
            for (int i = 0; i < a->count; i++) if (!equal(a->fields[i], b->fields[i])) return false;
            return true;
        }
        case TAG_ENUM: {
            const SAFEVariant *a = (SAFEVariant*)block_of(left), *b = (SAFEVariant*)block_of(right);
            if (a->type != b->type || a->variant != b->variant || a->count != b->count) return false;
            for (int i = 0; i < a->count; i++) if (!equal(a->fields[i], b->fields[i])) return false;
            return true;
        }
        default: return false;
    }
}

/* --- Maps and sets --- */

static SAFEMap* map_new(int kind) {
    SAFEMap* map = (SAFEMap*)safe_alloc(sizeof(SAFEMap), (uint8_t)kind, 0);
    *map = (SAFEMap){0, 0, NULL, NULL};
    return map;
}

/* Gives `map` new memory for the entries of `source`. */
static void map_fill(SAFEMap* map, const SAFEMap* source, int32_t capacity) {
    const size_t bytes = (size_t)capacity * sizeof(SAFEEntry);
    SAFEEntry* entries = (SAFEEntry*)safe_xmalloc(bytes + (size_t)capacity * 2 * sizeof(uint32_t));
    uint32_t* places = (uint32_t*)((char*)entries + bytes);
    if (source->length) memcpy(entries, source->entries, (size_t)source->length * sizeof(SAFEEntry));
    memset(places, 0, (size_t)capacity * 2 * sizeof(uint32_t));
    const uint32_t mask = (uint32_t)capacity * 2 - 1;
    for (int32_t i = 0; i < source->length; i++) {
        uint32_t place = entries[i].hash & mask;
        while (places[place]) place = (place + 1) & mask;
        places[place] = (uint32_t)i + 1;
    }
    *map = (SAFEMap){source->length, capacity, entries, places};
}

/* Writes in place, and takes over the references to the key and the value. */
static void map_put(SAFEMap* map, Value key, Value value) {
    const uint32_t hash = hash_of(key);
    note(map, key);
    note(map, value);
    SAFEEntry* found = map_find(map, key, hash);
    if (found) {
        const Value old = found->value;
        found->value = value;
        safe_drop(old);
        safe_drop(key);
        return;
    }
    if (map->length == map->capacity) {
        if (map->capacity >= 1 << 25) safe_oom();
        SAFEEntry* old = map->entries;
        map_fill(map, map, map->capacity ? map->capacity * 2 : 4);
        free(old);
    }
    const uint32_t mask = (uint32_t)map->capacity * 2 - 1;
    uint32_t place = hash & mask;
    while (map->places[place]) place = (place + 1) & mask;
    map->entries[map->length] = (SAFEEntry){key, value, hash};
    map->places[place] = (uint32_t)++map->length;
}

static SAFEMap* map_copy(SAFEMap* map) {
    SAFEMap* copy = map_new(safe_header(map)->kind);
    safe_header(copy)->meta = safe_header(map)->meta;
    if (map->length) map_fill(copy, map, map->capacity);
    for (int i = 0; i < copy->length; i++) {
        safe_keep(copy->entries[i].key);
        safe_keep(copy->entries[i].value);
    }
    return copy;
}

/* The keys, or the values, in a new list. */
static SAFEList* map_list(const SAFEMap* map, bool keys) {
    SAFEList* list = list_new(map->length);
    for (int i = 0; i < map->length; i++) {
        list = list_add(list, safe_keep(keys ? map->entries[i].key : map->entries[i].value));
    }
    return list;
}

/* ===== Operators =====
 * The operands are borrowed, and the caller owns the result. */

static int compare(Value left, Value right) {
    const int a = kind(left), b = kind(right);
    if (a == TAG_BYTES && b == TAG_BYTES) return (int)safe_bytes_compare(bytes_of(left), bytes_of(right));
    if (!is_number(a) || !is_number(b)) safe_fail("Comparison requires numeric types");
    if (a == TAG_FLOAT || b == TAG_FLOAT) return safe_float_order(real(left), real(right));
    const int64_t x = int_of(left), y = int_of(right);
    return (x > y) - (x < y);
}

static bool includes(Value value, Value whole) {
    switch (kind(whole)) {
        case TAG_LIST: {
            const SAFEList* list = list_of(whole);
            for (int i = 0; i < list->length; i++) if (equal(value, list->items[i])) return true;
            return false;
        }
        case TAG_SET: case TAG_MAP: return map_get(map_of(whole), value) != NULL;
        case TAG_STRING: {
            char* part = text(value);
            const bool found = safe_string_find(string_of(whole), part, 0) >= 0;
            safe_release(part);
            return found;
        }
        default: safe_fail("'in' operator requires list, map, set, or string on right side");
    }
}

static Value operate_int(int op, int64_t x, int64_t y) {
    switch (op) {
        case '+': return from_int(safe_int_add(x, y));
        case '-': return from_int(safe_int_sub(x, y));
        case '*': return from_int(safe_int_mul(x, y));
        case '/': return from_int(safe_int_div(x, y));
        case '%': return from_int(safe_int_mod(x, y));
        case '&': return from_int(x & y);
        case '|': return from_int(x | y);
        case '^': return from_int(x ^ y);
        case 'L': return from_int(safe_int_shl(x, y));
        default: return from_int(safe_int_shr(x, y));
    }
}

static Value operate_uint(int op, Value left, Value right, int shift) {
    if ((op == '/' || op == '%') && natural(right) == 0) safe_fail("Division by zero");
    const uint64_t x = natural(left);
    const uint64_t y = natural(right);
    switch (op) {
        case '+': return from_uint(safe_uint_add(x, y));
        case '-': return from_uint(safe_uint_sub(x, y));
        case '*': return from_uint(safe_uint_mul(x, y));
        case '/': return from_uint(safe_uint_div(x, y));
        case '%': return from_uint(safe_uint_mod(x, y));
        case '&': return from_uint(x & y);
        case '|': return from_uint(x | y);
        case '^': return from_uint(x ^ y);
        case 'L': return from_uint(safe_uint_shl(x, shift));
        default: return from_uint(safe_uint_shr(x, shift));
    }
}

/* `op` is the operator, with l and g for <= and >=, L and R for the shifts, ! for != and i for in. */
EXPORT(safe_operate) Value safe_operate(int op, Value left, Value right) {
    switch (op) {
        case '=': return from_bool(equal(left, right));
        case '!': return from_bool(!equal(left, right));
        case '<': return from_bool(compare(left, right) < 0);
        case '>': return from_bool(compare(left, right) > 0);
        case 'l': return from_bool(compare(left, right) <= 0);
        case 'g': return from_bool(compare(left, right) >= 0);
        case 'i': return from_bool(includes(left, right));
        default: break;
    }
    const int a = kind(left), b = kind(right);
    if (op == '+' && a == TAG_BYTES && b == TAG_BYTES) {
        return from_bytes(safe_bytes_concat(bytes_of(left), bytes_of(right)));
    }
    if (op == '+' && (a == TAG_STRING || b == TAG_STRING)) {
        char *first = text(left), *second = text(right);
        char* result = safe_string_concat(first, second);
        safe_release(first);
        safe_release(second);
        return from_text(result);
    }
    if ((a == TAG_FLOAT || b == TAG_FLOAT) && (op == '+' || op == '-' || op == '*' || op == '/')) {
        if (op == '/') {
            const double divisor = real(right);
            return from_float(safe_float_div(real(left), divisor));
        }
        const double x = real(left), y = real(right);
        return from_float(op == '+' ? x + y : op == '-' ? x - y : x * y);
    }
    const int shift = op == 'L' || op == 'R' ? safe_shift(whole(right)) : 0;
    if (a == TAG_INT && b == TAG_INT) return operate_int(op, int_of(left), int_of(right));
    if (a == TAG_UINT || b == TAG_UINT) return operate_uint(op, left, right, shift);
    switch (op) {
        case '+': refuse_both("add", left, right);
        case '-': refuse_both("subtract", left, right);
        case '*': refuse_both("multiply", left, right);
        case '/': refuse_both("divide", left, right);
        case '%': refuse_both("modulo", left, right);
        case '&': safe_fail("Bitwise AND requires int or uint types");
        case '|': safe_fail("Bitwise OR requires int or uint types");
        case '^': safe_fail("Bitwise XOR requires int or uint types");
        case 'L': safe_fail("Left shift requires int or uint types");
        default: safe_fail("Right shift requires int or uint types");
    }
}

EXPORT(safe_negate) Value safe_negate(Value value) {
    switch (kind(value)) {
        case TAG_INT: return from_int(safe_int_sub(0, int_of(value)));
        case TAG_FLOAT: return from_float(-float_of(value));
        case TAG_UINT: return from_uint(safe_uint_negate((uint64_t)int_of(value)));
        default: refuse("negate", value, "");
    }
}

EXPORT(safe_invert) Value safe_invert(Value value) {
    switch (kind(value)) {
        case TAG_INT: return from_int(~int_of(value));
        case TAG_UINT: return from_uint(~(uint64_t)int_of(value) & INT64_MAX);
        default: safe_fail("Bitwise NOT requires int or uint type");
    }
}

/* ===== What the compiled code calls ===== */

EXPORT(safe_list) Value safe_list(int capacity) { return from_list(list_new(capacity)); }

/* The list with one more element. Takes over both references. */
EXPORT(safe_add) Value safe_add(Value list, Value value) {
    if (tag_of(list) != TAG_LIST) safe_fail("append() first argument must be a list");
    return from_list(list_add(list_of(list), value));
}

/* Makes a new list a tuple. */
EXPORT(safe_tuple) Value safe_tuple(Value list) {
    safe_header(list_of(list))->meta |= META_TUPLE;
    return list;
}

EXPORT(safe_map) Value safe_map(int set) {
    return value_of(map_new(set ? SAFE_KIND_SET : SAFE_KIND_MAP), set ? TAG_SET : TAG_MAP);
}

/* Writes to a new map, or to a new set with VOID as the value. Takes over the references to the key and the value. */
EXPORT(safe_put) Value safe_put(Value map, Value key, Value value) {
    map_put(map_of(map), key, value);
    return map;
}

/* `start..end step step` */
EXPORT(safe_range) Value safe_range(Value start, Value end, Value step) {
    const int64_t first = whole(start), last = whole(end), stride = step == VOID ? 1 : whole(step);
    const int64_t size = safe_range_size(first, last, stride);
    SAFEList* list = list_new(size);
    for (int64_t i = 0; i < size; i++) list = list_add(list, from_int(first + i * stride));
    return from_list(list);
}

/* What a loop over an owned value goes through. */
EXPORT(safe_iterate) Value safe_iterate(Value value) {
    Value result;
    switch (kind(value)) {
        case TAG_LIST:
            if (safe_header(list_of(value))->meta & META_TUPLE) break;
            return value;
        case TAG_MAP: case TAG_SET:
            result = from_list(map_list(map_of(value), true));
            safe_drop(value);
            return result;
        case TAG_STRING:
            result = from_list(safe_string_chars(string_of(value)));
            safe_drop(value);
            return result;
        default: break;
    }
    safe_fail("For loop iterable must be a list, string, set, or map");
}

EXPORT(safe_at) Value safe_at(Value container, Value index) {
    const int tag = kind(container);
    if (tag == TAG_MAP) {
        const SAFEEntry* entry = map_get(map_of(container), index);
        if (!entry) safe_fail("Key not found in map");
        return safe_keep(entry->value);
    }
    if (tag == TAG_LIST) {
        const SAFEList* list = list_of(container);
        const int64_t position = whole(index);
        if (position < 0 || position >= list->length) {
            safe_fail("%s index out of bounds: %lld",
                      safe_header((void*)list)->meta & META_TUPLE ? "Tuple" : "List", (long long)position);
        }
        return safe_keep(list->items[position]);
    }
    if (tag == TAG_STRING) return from_text(safe_string_at(string_of(container), whole(index)));
    refuse("index into", container, "");
}

/* --- Copy on write: a block may be written in place exactly if there is one reference to it --- */

/* Takes over a reference to a list, map or struct, and returns one that may be written in place. */
EXPORT(safe_own) Value safe_own(Value value) {
    const int tag = tag_of(value);
    if (tag != TAG_LIST && tag != TAG_MAP && tag != TAG_OBJECT) return value;
    void* body = block_of(value);
    if (safe_rc_count(safe_header(body)) == 1) return value;
    void* copy;
    if (tag == TAG_LIST) {
        copy = list_copy((SAFEList*)body, 0, ((SAFEList*)body)->length);
    } else if (tag == TAG_MAP) {
        copy = map_copy((SAFEMap*)body);
    } else {
        const SAFEObject* object = (SAFEObject*)body;
        const size_t size = sizeof(SAFEObject) + (size_t)object->count * sizeof(Value);
        copy = memcpy(safe_alloc(size, SAFE_KIND_OBJECT, 0), object, size);
        for (int i = 0; i < object->count; i++) safe_keep(object->fields[i]);
    }
    safe_release(body);
    return value_of(copy, tag);
}

/* Where the element `index` of an owned list or map is. */
static Value* slot(Value container, Value index) {
    const int tag = kind(container);
    if (tag == TAG_MAP) {
        SAFEEntry* entry = map_get(map_of(container), index);
        if (!entry) safe_fail("Key not found in map");
        return &entry->value;
    }
    if (tag != TAG_LIST || safe_header(list_of(container))->meta & META_TUPLE) refuse("index into", container, "");
    SAFEList* list = list_of(container);
    const int64_t position = whole(index);
    if (position < 0 || position >= list->length) safe_fail("List index out of bounds: %lld", (long long)position);
    return &list->items[position];
}

/* Makes the element `index` of an owned container safe to write in place, and returns it. Takes over the index. */
EXPORT(safe_own_at) Value safe_own_at(Value container, Value index) {
    Value* place = slot(container, index);
    safe_drop(index);
    return *place = safe_own(*place);
}

/* Writes to an owned list or map. Takes over the references to the index and the value. */
EXPORT(safe_store) void safe_store(Value container, Value index, Value value) {
    if (tag_of(container) == TAG_MAP) {
        map_put(map_of(container), index, value);
        return;
    }
    Value* place = slot(container, index);
    const Value old = *place;
    *place = value;
    note(list_of(container), value);
    safe_drop(old);
    safe_drop(index);
}

/* --- Text --- */

/* The text of a borrowed value at the end of a string that the caller hands over. */
EXPORT(safe_append_text) Value safe_append_text(Value string, Value value) {
    if (tag_of(string) != TAG_STRING) { /* generic code gave another type than the program expects */
        const Value result = safe_operate('+', string, value);
        safe_drop(string);
        return result;
    }
    return from_text(safe_string_take(string_of(string), text(value)));
}

/* --- Checks --- */

/* Whether a condition of any type holds. */
EXPORT(safe_truth) int safe_truth(Value value) {
    switch (kind(value)) {
        case TAG_BOOL: return value == TRUE;
        case TAG_INT: case TAG_UINT: return int_of(value) != 0;
        case TAG_FLOAT: return float_of(value) != 0;
        case TAG_VOID: return 0;
        case TAG_STRING: return safe_string_len(string_of(value)) > 0;
        case TAG_BYTES: return bytes_of(value)->length > 0;
        case TAG_LIST: return list_of(value)->length > 0;
        case TAG_MAP: case TAG_SET: return map_of(value)->length > 0;
        default: return 1;
    }
}

/* The elements of a tuple go to `count` variables. */
EXPORT(safe_unpack) void safe_unpack(Value value, int count) {
    if (tag_of(value) != TAG_LIST || !(safe_header(list_of(value))->meta & META_TUPLE)) {
        safe_fail("Destructuring requires a tuple value, got %s", label(value));
    }
    if (list_of(value)->length != count) {
        safe_fail("Tuple has %d elements but destructuring expects %d", list_of(value)->length, count);
    }
}

EXPORT(safe_whole_number) int64_t safe_whole_number(Value value) { return whole(value); }

EXPORT(safe_stop) _Noreturn void safe_stop(const char* message) { safe_fail("%s", message); }

EXPORT(safe_assert_fail) _Noreturn void safe_assert_fail(Value message) {
    fflush(stdout);
    char* line = text(message);
    fwrite(line, 1, (size_t)safe_string_len(line), stderr);
    safe_fail("%s", "");
}

EXPORT(safe_reject) _Noreturn void safe_reject(const char* function) {
    safe_fail("NaN is not allowed as an argument to function '%s'", function);
}

EXPORT(safe_deep) _Noreturn void safe_deep(const char* function) {
    safe_fail("Maximum call depth exceeded (%d) in: %s", safe_policy.limits.depth, function);
}

/* How often a while loop may run. */
EXPORT(safe_bound) int64_t safe_bound(Value value) {
    const int64_t bound = whole(value);
    if (bound < 0) safe_fail("While loop bound must be non-negative, got %lld", (long long)bound);
    if (bound > 1000000000) safe_fail("While loop bound %lld exceeds the maximum of 1000000000", (long long)bound);
    return bound;
}

/* The measure of a call, which must be less than that of the call around it, or -1 if there is none. */
EXPORT(safe_decrease) int64_t safe_decrease(Value value, int64_t outer, const char* function) {
    const int64_t measure = whole(value);
    if (measure < 0) safe_fail("Decreases measure must be non-negative for: %s", function);
    if (outer >= 0 && measure >= outer) {
        safe_fail("Decreases clause not satisfied for: %s (measure %lld >= previous %lld)", function,
                  (long long)measure, (long long)outer);
    }
    return measure;
}

static const char* type_name(Value value) {
    static const char* const names[] = {"int", "void", "boolean", "float", "float", "list", "map", "set", "string",
        "enum", "struct", "float", "float", "uint", "function", "bytes"};
    const int tag = kind(value);
    return tag == TAG_LIST && safe_header(list_of(value))->meta & META_TUPLE ? "tuple" : names[tag];
}

/* Stops the program if a generic function gives a value of another type than its call has. */
EXPORT(safe_expect) void safe_expect(Value value, int tag, const char* type) {
    if (kind(value) != tag) safe_fail("Expected %s but got %s", type, type_name(value));
}

/* ===== Builtins =====
 * safe_on_X is the builtin X. The arguments are borrowed, missing ones are VOID, and the caller owns the result. */

#define TEXT_ARGUMENT(name, value) char* name = text(value)

EXPORT(safe_on_print) Value safe_on_print(Value x) { safe_print_take(text(x), ""); return VOID; }
EXPORT(safe_on_println) Value safe_on_println(Value x) { safe_print_take(text(x), "\n"); return VOID; }

EXPORT(safe_on_input) Value safe_on_input(Value prompt) {
    TEXT_ARGUMENT(line, prompt);
    char* result = safe_input(line);
    safe_release(line);
    return from_text(result);
}

/* --- std --- */

static int64_t length_of(Value value, const char* problem) {
    switch (kind(value)) {
        case TAG_STRING: return safe_string_count(string_of(value));
        case TAG_LIST:
            if (safe_header(list_of(value))->meta & META_TUPLE) break;
            return list_of(value)->length;
        case TAG_MAP: case TAG_SET: return map_of(value)->length;
        case TAG_BYTES: return bytes_of(value)->length;
        default: break;
    }
    safe_fail("%s", problem);
}

EXPORT(safe_on_len) Value safe_on_len(Value x) {
    return from_int(length_of(x, "len() requires a list, string, map, set, or bytes argument"));
}

EXPORT(safe_on_size) Value safe_on_size(Value x) {
    return from_int(length_of(x, "size() requires a list, map, string, or set argument"));
}

EXPORT(safe_on_range) Value safe_on_range(Value a, Value b, Value c) {
    const int64_t start = b == VOID ? 0 : whole(a), end = whole(b == VOID ? a : b), step = c == VOID ? 1 : whole(c);
    const int64_t size = safe_range_count(start, end, step);
    SAFEList* list = list_new(size);
    for (int64_t i = 0; i < size; i++) list = list_add(list, from_int(start + i * step));
    return from_list(list);
}

EXPORT(safe_on_str) Value safe_on_str(Value x) { return from_text(text(x)); }
EXPORT(safe_on_int) Value safe_on_int(Value x) { return from_int(whole(x)); }
EXPORT(safe_on_float) Value safe_on_float(Value x) { return from_float(real(x)); }

EXPORT(safe_on_typeof) Value safe_on_typeof(Value x) {
    char* name = safe_string_new(label(x));
    for (char* letter = name; *letter; letter++) *letter = (char)(*letter | 32);
    return from_text(name);
}

EXPORT(safe_on_time) Value safe_on_time(void) { return from_int(safe_time()); }
EXPORT(safe_on_exit) Value safe_on_exit(Value code) { exit((int)whole(code) & 0xFF); }

EXPORT(safe_on_args) Value safe_on_args(void) {
    SAFEList* list = list_new(0);
    size_t count, size;
    if (__wasi_args_sizes_get(&count, &size) == 0 && count > 1) {
        uint8_t** words = (uint8_t**)safe_xmalloc(count * sizeof(uint8_t*));
        uint8_t* room = (uint8_t*)safe_xmalloc(size);
        if (__wasi_args_get(words, room) == 0) {
            for (size_t i = 1; i < count; i++) list = safe_list_push(list, safe_string_new((char*)words[i]));
        }
        free(room);
        free(words);
    }
    return from_list(list);
}

EXPORT(safe_on_getenv) Value safe_on_getenv(Value name) {
    TEXT_ARGUMENT(key, name);
    char* value = safe_getenv(key);
    safe_release(key);
    return from_text(value);
}

/* --- math --- */

#define FLOAT_BUILTIN(name, function) \
    EXPORT(safe_on_##name) Value safe_on_##name(Value x) { return from_float(function(real(x))); }
#define INT_BUILTIN(name, function) \
    EXPORT(safe_on_##name) Value safe_on_##name(Value x) { return from_int(function(real(x))); }

FLOAT_BUILTIN(sqrt, __builtin_sqrt)
FLOAT_BUILTIN(log, safe_log)
FLOAT_BUILTIN(sin, safe_sin)
FLOAT_BUILTIN(cos, safe_cos)
FLOAT_BUILTIN(tan, safe_tan)
FLOAT_BUILTIN(asin, safe_asin)
FLOAT_BUILTIN(acos, safe_acos)
FLOAT_BUILTIN(atan, safe_atan)
FLOAT_BUILTIN(exp, safe_exp)
FLOAT_BUILTIN(log10, safe_log10)
INT_BUILTIN(floor, safe_floor)
INT_BUILTIN(ceil, safe_ceil)
INT_BUILTIN(round, safe_round)

EXPORT(safe_on_pow) Value safe_on_pow(Value a, Value b) {
    const double base = real(a);
    return from_float(safe_pow(base, real(b)));
}

EXPORT(safe_on_atan2) Value safe_on_atan2(Value y, Value x) {
    const double first = real(y);
    return from_float(safe_atan2(first, real(x)));
}

EXPORT(safe_on_abs) Value safe_on_abs(Value x) {
    return kind(x) == TAG_INT ? from_int(safe_abs_int(int_of(x))) : from_float(safe_abs_float(real(x)));
}

EXPORT(safe_on_min) Value safe_on_min(Value a, Value b) {
    if (kind(a) == TAG_INT && kind(b) == TAG_INT) return from_int(safe_min_int(int_of(a), int_of(b)));
    const double first = real(a);
    return from_float(safe_min_float(first, real(b)));
}

EXPORT(safe_on_max) Value safe_on_max(Value a, Value b) {
    if (kind(a) == TAG_INT && kind(b) == TAG_INT) return from_int(safe_max_int(int_of(a), int_of(b)));
    const double first = real(a);
    return from_float(safe_max_float(first, real(b)));
}

/* Without a seed, the numbers are different each time. */
static void random_start(void) {
    if (safe_random_ready) return;
    int64_t seed = 0;
    if (__wasi_random_get((uint8_t*)&seed, sizeof(seed)) != 0) seed = safe_time();
    safe_random_seed(seed);
}

EXPORT(safe_on_rand) Value safe_on_rand(void) {
    random_start();
    return from_float(safe_random_float());
}

EXPORT(safe_on_randint) Value safe_on_randint(Value low, Value high) {
    random_start();
    const int64_t first = whole(low);
    return from_int(safe_random_between(first, whole(high)));
}

EXPORT(safe_on_seed) Value safe_on_seed(Value n) { safe_random_seed(whole(n)); return VOID; }

/* --- strings --- */

EXPORT(safe_on_substring) Value safe_on_substring(Value s, Value start, Value end) {
    TEXT_ARGUMENT(source, s);
    const int64_t first = whole(start);
    char* result = safe_substring(source, first, whole(end));
    safe_release(source);
    return from_text(result);
}

EXPORT(safe_on_charAt) Value safe_on_charAt(Value s, Value index) {
    TEXT_ARGUMENT(source, s);
    char* result = safe_charat(source, whole(index));
    safe_release(source);
    return from_text(result);
}

#define TEXT_BUILTIN(name, make) \
    EXPORT(safe_on_##name) Value safe_on_##name(Value x) { \
        TEXT_ARGUMENT(s, x); \
        const Value result = make; \
        safe_release(s); \
        return result; \
    }
#define TEXTS_BUILTIN(name, make) \
    EXPORT(safe_on_##name) Value safe_on_##name(Value x, Value y) { \
        TEXT_ARGUMENT(s, x); \
        TEXT_ARGUMENT(t, y); \
        const Value result = make; \
        safe_release(s); \
        safe_release(t); \
        return result; \
    }
#define THREE_TEXTS_BUILTIN(name, make) \
    EXPORT(safe_on_##name) Value safe_on_##name(Value x, Value y, Value z) { \
        TEXT_ARGUMENT(s, x); \
        TEXT_ARGUMENT(t, y); \
        TEXT_ARGUMENT(u, z); \
        const Value result = make; \
        safe_release(s); \
        safe_release(t); \
        safe_release(u); \
        return result; \
    }

TEXT_BUILTIN(trim, from_text(safe_trim(s)))
TEXT_BUILTIN(upper, from_text(safe_upper(s)))
TEXT_BUILTIN(lower, from_text(safe_lower(s)))
TEXT_BUILTIN(chars, from_list(safe_string_chars(s)))
TEXTS_BUILTIN(indexOf, from_int(safe_indexof(s, t)))
TEXTS_BUILTIN(split, from_list(safe_string_split(s, t)))
TEXTS_BUILTIN(starts, from_bool(safe_starts(s, t)))
TEXTS_BUILTIN(ends, from_bool(safe_ends(s, t)))
TEXTS_BUILTIN(matches, from_bool(safe_regex_matches(s, t)))
TEXTS_BUILTIN(findall, from_list(safe_regex_all(s, t)))
THREE_TEXTS_BUILTIN(replace, from_text(safe_replace(s, t, u)))
THREE_TEXTS_BUILTIN(replaceall, from_text(safe_regex_replace(s, t, u)))

static SAFEList* list_in(Value value) {
    if (tag_of(value) != TAG_LIST || safe_header(list_of(value))->meta & META_TUPLE) refuse("convert", value, " to list");
    return list_of(value);
}

static SAFEMap* set_in(Value value) {
    if (tag_of(value) != TAG_SET) refuse("convert", value, " to set");
    return map_of(value);
}

static SAFEBytes* bytes_in(Value value) {
    if (tag_of(value) != TAG_BYTES) safe_fail("Expected bytes, got %s", label(value));
    return bytes_of(value);
}

EXPORT(safe_on_join) Value safe_on_join(Value items, Value separator) {
    const SAFEList* list = list_in(items);
    TEXT_ARGUMENT(link, separator);
    SAFEBuilder builder = safe_builder_new();
    for (int i = 0; i < list->length; i++) {
        if (i > 0) builder.text = safe_string_extend(builder.text, link, (size_t)safe_string_len(link));
        safe_builder_take(&builder, text(list->items[i]));
    }
    safe_release(link);
    return from_text(safe_builder_finish(&builder));
}

/* --- collections --- */

EXPORT(safe_on_append) Value safe_on_append(Value items, Value element) {
    return safe_add(safe_keep(items), safe_keep(element));
}

EXPORT(safe_on_keys) Value safe_on_keys(Value m) {
    if (tag_of(m) != TAG_MAP) safe_fail("keys() requires a map argument");
    return from_list(map_list(map_of(m), true));
}

EXPORT(safe_on_values) Value safe_on_values(Value m) {
    if (tag_of(m) != TAG_MAP) safe_fail("values() requires a map argument");
    return from_list(map_list(map_of(m), false));
}

EXPORT(safe_on_contains) Value safe_on_contains(Value collection, Value key) {
    const int tag = tag_of(collection);
    if (tag != TAG_MAP && tag != TAG_SET && tag != TAG_LIST) {
        safe_fail("contains() first argument must be a list, map, or set");
    }
    return from_bool(includes(key, collection));
}

EXPORT(safe_on_remove) Value safe_on_remove(Value items, Value index) {
    const SAFEList* list = list_in(items);
    const int64_t position = whole(index);
    if (position < 0 || position >= list->length) {
        safe_fail("remove: index out of bounds (%lld, size=%d)", (long long)position, list->length);
    }
    SAFEList* result = list_new(list->length - 1);
    for (int i = 0; i < list->length; i++) if (i != position) result = list_add(result, safe_keep(list->items[i]));
    return from_list(result);
}

EXPORT(safe_on_slice) Value safe_on_slice(Value items, Value start, Value end) {
    const SAFEList* list = list_in(items);
    const int64_t first = whole(start), last = whole(end);
    if (first < 0 || last < first || last > list->length) {
        safe_fail("slice: index out of bounds (start=%lld, end=%lld, size=%d)", (long long)first, (long long)last,
                  list->length);
    }
    return from_list(list_copy(list, first, last));
}

EXPORT(safe_on_reverse) Value safe_on_reverse(Value items) {
    const SAFEList* list = list_in(items);
    SAFEList* result = list_new(list->length);
    for (int i = list->length - 1; i >= 0; i--) result = list_add(result, safe_keep(list->items[i]));
    return from_list(result);
}

/* The order of the builtin `sort`. */
static int order(const void* first, const void* second) {
    const Value left = *(const Value*)first, right = *(const Value*)second;
    const int a = kind(left), b = kind(right);
    if (a == TAG_STRING && b == TAG_STRING) return safe_string_order(string_of(left), string_of(right));
    if (a == TAG_BOOL && b == TAG_BOOL) return (left > right) - (left < right);
    if (!is_number(a) || !is_number(b)) refuse_both("compare", left, right);
    if (a == TAG_FLOAT || b == TAG_FLOAT) return safe_float_rank(real(left), real(right));
    return compare(left, right);
}

static SAFEList* safe_list_sort(SAFEList* list, int kind) {
    (void)kind;
    SAFEList* result = list_copy(list, 0, list->length);
    safe_sort(result->items, (size_t)result->length, sizeof(Value), order);
    return result;
}

EXPORT(safe_on_sort) Value safe_on_sort(Value items) { return from_list(safe_list_sort(list_in(items), 0)); }

EXPORT(safe_on_add) Value safe_on_add(Value set, Value element) {
    SAFEMap* result = map_copy(set_in(set));
    map_put(result, safe_keep(element), VOID);
    return value_of(result, TAG_SET);
}

EXPORT(safe_on_union) Value safe_on_union(Value a, Value b) {
    SAFEMap* result = map_copy(set_in(a));
    const SAFEMap* more = set_in(b);
    for (int i = 0; i < more->length; i++) map_put(result, safe_keep(more->entries[i].key), VOID);
    return value_of(result, TAG_SET);
}

/* The elements of `a` that are in `b`, or that are not. */
static Value select(Value a, Value b, bool in) {
    const SAFEMap *source = set_in(a), *other = set_in(b);
    SAFEMap* result = map_new(SAFE_KIND_SET);
    for (int i = 0; i < source->length; i++) {
        const SAFEEntry* entry = &source->entries[i];
        if ((map_find(other, entry->key, entry->hash) != NULL) == in) map_put(result, safe_keep(entry->key), VOID);
    }
    return value_of(result, TAG_SET);
}

EXPORT(safe_on_intersect) Value safe_on_intersect(Value a, Value b) { return select(a, b, true); }
EXPORT(safe_on_difference) Value safe_on_difference(Value a, Value b) { return select(a, b, false); }

/* --- binary and hash --- */

EXPORT(safe_on_balloc) Value safe_on_balloc(Value size) { return from_bytes(safe_bytes_new(whole(size))); }
EXPORT(safe_on_bget) Value safe_on_bget(Value b, Value index) {
    return from_int(safe_bytes_get(bytes_in(b), whole(index)));
}
EXPORT(safe_on_bset) Value safe_on_bset(Value b, Value index, Value value) {
    const int64_t position = whole(index);
    return from_bytes(safe_bytes_set(bytes_in(b), position, whole(value)));
}
EXPORT(safe_on_bslice) Value safe_on_bslice(Value b, Value start, Value end) {
    const int64_t first = whole(start);
    return from_bytes(safe_bytes_slice(bytes_in(b), first, whole(end)));
}
EXPORT(safe_on_bconcat) Value safe_on_bconcat(Value a, Value b) { return safe_operate('+', a, b); }
TEXT_BUILTIN(bencode, from_bytes(safe_bytes_encode(s)))
EXPORT(safe_on_bdecode) Value safe_on_bdecode(Value b) { return from_text(safe_bytes_decode(bytes_in(b))); }
EXPORT(safe_on_bpack) Value safe_on_bpack(Value value, Value width) {
    const int64_t number = whole(value);
    return from_bytes(safe_bytes_pack(number, whole(width)));
}
EXPORT(safe_on_bunpack) Value safe_on_bunpack(Value b, Value offset, Value width) {
    const int64_t start = whole(offset);
    return from_int(safe_bytes_unpack(bytes_in(b), start, whole(width)));
}
EXPORT(safe_on_bpatch) Value safe_on_bpatch(Value b, Value offset, Value data) {
    return from_bytes(safe_bytes_patch(bytes_in(b), whole(offset), bytes_in(data)));
}
EXPORT(safe_on_bcompare) Value safe_on_bcompare(Value a, Value b) {
    return from_int(safe_bytes_compare(bytes_in(a), bytes_in(b)));
}
EXPORT(safe_on_bhex) Value safe_on_bhex(Value b) { return from_text(text(b)); }
EXPORT(safe_on_fnv) Value safe_on_fnv(Value b) { return from_int(safe_hash_fnv(bytes_in(b))); }
EXPORT(safe_on_crc) Value safe_on_crc(Value b) { return from_int(safe_hash_crc(bytes_in(b))); }
EXPORT(safe_on_murmur) Value safe_on_murmur(Value b) { return from_int(safe_hash_murmur(bytes_in(b))); }

/* --- file ---
 * The numbers after the arguments are the types of the results, from WasmBuiltinEmitter.java. The variants are
 * numbered as in stdlib/file.safe: a good result is 0, and the last one has the reason of a failure. */

/* An enum value. Takes over the reference to `field`, which is VOID if there is none. */
static Value variant(int type, int index, Value field) {
    const int count = field != VOID;
    SAFEVariant* result = (SAFEVariant*)safe_alloc(sizeof(SAFEVariant) + (size_t)count * sizeof(Value), SAFE_KIND_ENUM, 0);
    result->type = type;
    result->variant = index;
    result->count = count;
    if (count) result->fields[0] = field;
    return value_of(result, TAG_ENUM);
}

static Value failure(int type, int index) { return variant(type, index, from_text(safe_problem)); }

/* The struct File or Stream. */
static Value handle_value(int type, int64_t id, char* path) {
    SAFEObject* object = (SAFEObject*)safe_alloc(sizeof(SAFEObject) + 2 * sizeof(Value), SAFE_KIND_OBJECT, 0);
    object->type = type;
    object->count = 2;
    object->fields[0] = from_int(id);
    object->fields[1] = from_text(path);
    return value_of(object, TAG_OBJECT);
}

static int64_t stream_id(Value stream) { return int_of(((SAFEObject*)block_of(stream))->fields[0]); }

static Value text_result(char* content, int type) {
    return content ? variant(type, 0, from_text(content)) : failure(type, 1);
}

static Value write_result(bool done, int type) { return done ? variant(type, 0, VOID) : failure(type, 1); }

TEXT_BUILTIN(read, from_text(safe_rawread(s)))
TEXTS_BUILTIN(write, (safe_rawwrite(s, t), VOID))
TEXTS_BUILTIN(appendfile, (safe_append(s, t), VOID))
TEXT_BUILTIN(exists, from_bool(safe_exists(s)))
TEXT_BUILTIN(delete, from_bool(safe_delete(s)))
TEXT_BUILTIN(lines, from_list(safe_pathlines(s)))
TEXT_BUILTIN(listdir, from_list(safe_listdir(s)))
TEXT_BUILTIN(mkdir, from_bool(safe_mkdir(s)))
TEXT_BUILTIN(rmdir, from_bool(safe_rmdir(s)))
TEXT_BUILTIN(isdir, from_bool(safe_isdir(s)))

static Value open_handle(Value path, Value mode, int type, int handle, int64_t (*open)(const char*, const char*, char**)) {
    TEXT_ARGUMENT(target, path);
    TEXT_ARGUMENT(letter, mode);
    char* name = NULL;
    const int64_t id = open(target, letter, &name);
    safe_release(target);
    safe_release(letter);
    return id < 0 ? failure(type, 1) : variant(type, 0, handle_value(handle, id, name));
}

EXPORT(safe_on_fileopen) Value safe_on_fileopen(Value path, Value mode, int type, int file) {
    return open_handle(path, mode, type, file, safe_fopen);
}
EXPORT(safe_on_fileclose) Value safe_on_fileclose(Value handle) { safe_fclose(whole(handle)); return VOID; }
EXPORT(safe_on_fileread) Value safe_on_fileread(Value handle, int type) {
    return text_result(safe_fread(whole(handle)), type);
}
EXPORT(safe_on_filewrite) Value safe_on_filewrite(Value handle, Value content, int type) {
    TEXT_ARGUMENT(more, content);
    const bool done = safe_fwrite(whole(handle), more);
    safe_release(more);
    return write_result(done, type);
}
EXPORT(safe_on_filereadlines) Value safe_on_filereadlines(Value handle, int type) {
    SAFEList* lines = safe_flines(whole(handle));
    return lines ? variant(type, 0, from_list(lines)) : failure(type, 1);
}
EXPORT(safe_on_filevalid) Value safe_on_filevalid(Value handle) { return from_bool(safe_fvalid(whole(handle))); }
EXPORT(safe_on_fileload) Value safe_on_fileload(Value path, int type) {
    TEXT_ARGUMENT(target, path);
    char* content = safe_load(target);
    safe_release(target);
    return text_result(content, type);
}
EXPORT(safe_on_filesave) Value safe_on_filesave(Value path, Value content, int type) {
    TEXT_ARGUMENT(target, path);
    TEXT_ARGUMENT(more, content);
    const bool done = safe_save(target, more);
    safe_release(target);
    safe_release(more);
    return write_result(done, type);
}

EXPORT(safe_on_sopen) Value safe_on_sopen(Value path, Value mode, int type, int stream) {
    return open_handle(path, mode, type, stream, safe_sopen);
}
EXPORT(safe_on_sclose) Value safe_on_sclose(Value s) { safe_sclose(stream_id(s)); return VOID; }
EXPORT(safe_on_sline) Value safe_on_sline(Value s, int type) {
    char* line = NULL;
    const int found = safe_sline(stream_id(s), &line);
    if (found < 0) return failure(type, 2);
    return found ? variant(type, 0, from_text(line)) : variant(type, 1, VOID);
}
EXPORT(safe_on_sread) Value safe_on_sread(Value s, Value count, int type) {
    return text_result(safe_sread(stream_id(s), whole(count)), type);
}
EXPORT(safe_on_swrite) Value safe_on_swrite(Value s, Value content, int type) {
    TEXT_ARGUMENT(more, content);
    const bool done = safe_swrite(stream_id(s), more);
    safe_release(more);
    return write_result(done, type);
}
EXPORT(safe_on_sflush) Value safe_on_sflush(Value s, int type) { return write_result(safe_sflush(stream_id(s)), type); }

TEXTS_BUILTIN(bopen, from_int(safe_bopen(s, t)))
TEXT_BUILTIN(bsize, from_int(safe_bsize(s)))
EXPORT(safe_on_bclose) Value safe_on_bclose(Value handle) { safe_bclose(whole(handle)); return VOID; }
EXPORT(safe_on_bread) Value safe_on_bread(Value handle, Value count) {
    const int64_t id = whole(handle);
    return from_bytes(safe_bread(id, whole(count)));
}
EXPORT(safe_on_bwrite) Value safe_on_bwrite(Value handle, Value data) {
    return from_int(safe_bwrite(whole(handle), bytes_in(data)));
}
EXPORT(safe_on_bseek) Value safe_on_bseek(Value handle, Value offset) {
    const int64_t id = whole(handle);
    safe_bseek(id, whole(offset));
    return VOID;
}
EXPORT(safe_on_bflush) Value safe_on_bflush(Value handle) { safe_bflush(whole(handle)); return VOID; }

/* ===== Directories =====
 * The engine opens the directories that the program may use before it starts. A path must lead to one of them, or, with
 * SAFE_FS_ROOT, into that directory. The engine never lets a path leave the directory where it starts. */

static int root_directory = -1;

/* True if `path` is `name` or inside it. `rest` is then the path from there. */
static bool is_inside(const char* path, const char* name, const char** rest) {
    size_t length = strlen(name);
    while (length > 0 && name[length - 1] == '/') length--;
    if (strncmp(path, name, length) != 0 || (path[length] && path[length] != '/')) return false;
    for (*rest = path + length; **rest == '/';) (*rest)++;
    return true;
}

/* The open directory for a path, or -1. */
static int directory_of(const char* path, const char** rest) {
    if (root_directory >= 0) return is_inside(path, safe_policy.root, rest) ? root_directory : -1;
    int found = -1;
    size_t best = 0;
    char name[PATH_MAX];
    __wasi_prestat_t info;
    for (int fd = 3; __wasi_fd_prestat_get(fd, &info) == 0; fd++) {
        const size_t length = info.u.dir.pr_name_len;
        if (length >= sizeof(name) || __wasi_fd_prestat_dir_name(fd, (uint8_t*)name, length) != 0) continue;
        name[length] = '\0';
        const char* after;
        if (strcmp(name, ".") == 0 && path[0] != '/') {
            if (found >= 0) continue;
            after = path;
        } else if ((name[0] == '/') != (path[0] == '/') || !is_inside(path, name, &after) || length <= best) {
            continue;
        } else {
            best = length;
        }
        found = fd;
        *rest = after;
    }
    return found;
}

/* The C library calls this for each path. `relative` has room for `size` bytes, or gets more. */
int __wasilibc_find_relpath_alloc(const char* path, const char** prefix, char** relative, size_t* size, int more) {
    (void)more;
    const char* rest;
    const int directory = directory_of(path, &rest);
    if (directory < 0) {
        errno = ENOENT;
        return -1;
    }
    if (!*rest) rest = ".";
    const size_t length = strlen(rest) + 1;
    if (length > *size) {
        *relative = (char*)safe_xrealloc(*relative, length);
        *size = length;
    }
    memcpy(*relative, rest, length);
    *prefix = "";
    return directory;
}

static void safe_open_root(const char* path) {
    static char root[PATH_MAX];
    const int directory = open(path, O_RDONLY | O_DIRECTORY);
    if (directory < 0) safe_fail("SAFE_FS_ROOT: cannot open the directory");
    /* A relative one needs a name that no absolute path has. */
    snprintf(root, sizeof(root), "%s%s", path[0] == '/' ? "" : "/./current directory/", path);
    safe_lexnorm(root);
    safe_policy.root = root;
    root_directory = directory;
}

/* ===== Start and end ===== */

extern void __wasm_call_ctors(void);
extern unsigned char __heap_base;

/* The first call of a program. The memory from `start` is free. */
EXPORT(safe_set_heap) void safe_set_heap(uint32_t start) {
    if ((uint32_t)&__heap_base > SAFE_SHARED_ADDRESS) __builtin_trap(); /* this file has too much data */
    heap_start = heap_end = (start + 15) & ~15u;
    __wasm_call_ctors();
    static const double numbers[NUMBERS] = {0.0, -0.0, INFINITY, -INFINITY, NAN};
    for (int i = 0; i < NUMBERS; i++) {
        shared.numbers[i].header = (SAFEHeader){.refs = SAFE_REFS_IMMORTAL, .kind = KIND_FLOAT};
        memcpy(&shared.numbers[i].bits, &numbers[i], sizeof(double));
    }
    safe_init_policy_from_env();
    shared.none = -1;
    shared.limit = safe_policy.limits.depth;
}

/* The last call. */
EXPORT(safe_finish) void safe_finish(void) {
    safe_collect_cycles();
    const char* report = getenv("SAFE_HEAP_REPORT");
    if (report && report[0] && report[0] != '0') {
        fflush(stdout);
        fprintf(stderr, "safe: wasm heap peak = %u bytes\n", (unsigned)heap_end - (unsigned)heap_start);
    }
    exit(0);
}

EXPORT(safe_list_limit) Value safe_list_limit(void) { return from_int(safe_policy.limits.list); }
