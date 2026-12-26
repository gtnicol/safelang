/*
 * SAFE Runtime Support Library
 * Header-only C runtime for SAFE language compiled programs.
 * Uses static inline functions to avoid linker issues with multiple includes.
 */
#ifndef SAFE_RUNTIME_H
#define SAFE_RUNTIME_H

#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdarg.h>
#include <math.h>
#include <time.h>
#include <dirent.h>
#include <sys/stat.h>
#include <sys/utsname.h>
#ifdef __APPLE__
#include <sys/sysctl.h>
#endif
#include <unistd.h>
#include <strings.h>
#include <signal.h>
#include <sys/wait.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <netdb.h>
#include <limits.h>
#include <poll.h>

#include "safe_common.h"

#define SAFE_RESCUE
#include "safe_policy.h"

static inline int safe_check_exec(const char* argv0) {
    if (!safe_policy.exec.items) return 1;
    for (int i = 0; i < safe_policy.exec.count; i++)
        if (strcmp(safe_policy.exec.items[i], argv0) == 0) return 1;
    return 0;
}

typedef struct { uint32_t network; int bits; } SAFERange;

static inline bool safe_range_holds(SAFERange range, uint32_t value) {
    return (value ^ range.network) >> (32 - range.bits) == 0;
}

static inline uint32_t safe_address_part(const uint8_t* bytes) {
    return (uint32_t)bytes[0] << 24 | (uint32_t)bytes[1] << 16 | (uint32_t)bytes[2] << 8 | bytes[3];
}

/* True for addresses that are not public servers. SpecialAddresses.java holds the same tables. */
static inline bool safe_address_refused(const struct sockaddr* address) {
    static const SAFERange four[] = {
        {0x00000000, 8}, {0x0A000000, 8}, {0x64400000, 10}, {0x7F000000, 8}, {0xA9FE0000, 16},
        {0xAC100000, 12}, {0xC0000000, 24}, {0xC0000200, 24}, {0xC0586300, 24}, {0xC0A80000, 16},
        {0xC6120000, 15}, {0xC6336400, 24}, {0xCB007100, 24}, {0xE0000000, 4}, {0xF0000000, 4}};
    static const SAFERange six[] = {{0x20010000, 23}, {0x20010DB8, 32}, {0x3FFF0000, 20}};
    static const SAFERange global = {0x20000000, 3}, relay = {0x20020000, 16};
    uint32_t value;
    if (address->sa_family == AF_INET) {
        value = ntohl(((const struct sockaddr_in*)address)->sin_addr.s_addr);
    } else if (address->sa_family == AF_INET6) {
        const uint8_t* bytes = ((const struct sockaddr_in6*)address)->sin6_addr.s6_addr;
        const uint32_t first = safe_address_part(bytes), second = safe_address_part(bytes + 4),
                       third = safe_address_part(bytes + 8);
        /* An IPv4 address inside an IPv6 address: ::ffff:0:0/96, 64:ff9b::/96 and 2002::/16. */
        if (second == 0 && ((first == 0 && third == 0xFFFF) || (first == 0x0064FF9B && third == 0))) {
            value = safe_address_part(bytes + 12);
        } else if (safe_range_holds(relay, first)) {
            value = safe_address_part(bytes + 2);
        } else {
            if (!safe_range_holds(global, first)) return true;
            for (size_t i = 0; i < sizeof(six) / sizeof(*six); i++)
                if (safe_range_holds(six[i], first)) return true;
            return false;
        }
    } else {
        return true;
    }
    for (size_t i = 0; i < sizeof(four) / sizeof(*four); i++)
        if (safe_range_holds(four[i], value)) return true;
    return false;
}

/* The http server bind address (network byte order), from SAFE_SERVE_BIND; default loopback.
 * Only IPv4 literals are honored (the server is AF_INET); anything else falls back to loopback. */
static inline uint32_t safe_bind_addr(void) {
    struct in_addr a;
    if (safe_policy.bind && inet_pton(AF_INET, safe_policy.bind, &a) == 1) return a.s_addr;
    return htonl(INADDR_LOOPBACK);
}

/* ===== Memory ===== */

/* Allocation failure → the runtime's standard deterministic trap, not a NULL-deref segfault. */
static inline void safe_oom(void) {
    safe_fail("safe: out of memory");
}
static inline void* safe_xmalloc(size_t n) {
    void* p = malloc(n);
    if (!p) safe_oom();
    return p;
}
static inline void* safe_xrealloc(void* p, size_t n) {
    void* q = realloc(p, n);
    if (!q) safe_oom();
    return q;
}
static inline void* safe_xcalloc(size_t count, size_t size) {
    void* p = calloc(count, size);
    if (!p) safe_oom();
    return p;
}

/* ===== Refcount infrastructure =====
 * A block is malloc'd: [SAFEHeader][body]. The returned pointer is past the
 * header. A list, map, set or bytes value has a second malloc'd buffer.
 * safe_release decrements refs; at zero, safe_dispose releases the children
 * and frees the buffer, and then the block is freed. */
#include "safe_refcount.h"
#include <stddef.h>

/* A new block with one reference, which belongs to the caller. */
static inline void* safe_alloc(size_t size, uint8_t kind, uint16_t meta) {
    char* raw = (char*)safe_xmalloc(sizeof(SAFEHeader) + size);
    SAFEHeader* hdr = (SAFEHeader*)raw;
    hdr->refs = 1;
    hdr->kind = kind;
    hdr->meta = meta;
    hdr->size_class = 0;
    return raw + sizeof(SAFEHeader);
}

#include "safe_text.h"

/* Free the memory of a block, whose children were released before. */
static inline void safe_free_block(void* body) {
    if (safe_header(body)->kind == SAFE_KIND_STRING && safe_header(body)->meta == 2) safe_place_forget((char*)body);
    free((char*)body - (safe_header(body)->kind == SAFE_KIND_STRING ? offsetof(SAFEString, text) : sizeof(SAFEHeader)));
}

/* ===== List Support ===== */

/* A list element occupies one pointer-sized slot. Integers, booleans and floats are stored in the
 * slot itself, so copying a list never leaves two lists sharing a mutable scalar. */
_Static_assert(sizeof(void*) == sizeof(int64_t), "SAFE needs a 64-bit target");

static inline void* safe_float_slot(double value) {
    void* slot;
    memcpy(&slot, &value, sizeof(slot));
    return slot;
}

static inline double safe_slot_float(void* slot) {
    double value;
    memcpy(&value, &slot, sizeof(value));
    return value;
}

/* Describes the type of a value that generic code handles. See "Generic values" below. */
typedef struct SAFEType SAFEType;

typedef struct {
    void* data;
    int64_t length;
    int64_t capacity;
    const SAFEType* element; /* set when generic code uses the list, NULL before */
} SAFEList;

static inline SAFEList* safe_list_new(void) {
    SAFEList* list = (SAFEList*)safe_alloc(sizeof(SAFEList), SAFE_KIND_LIST, 0);
    list->capacity = 10;
    list->length = 0;
    list->element = NULL;
    list->data = safe_xmalloc(list->capacity * sizeof(void*));
    return list;
}

/* Typed list. `kind` encodes the element kind; dispose will
 * release each element if kind is heap-refcounted. Callers that don't
 * know the element type (stdlib-generic code, type-variable contexts)
 * continue to use safe_list_new() with kind=0 (no retention). */
static inline SAFEList* safe_list_new_typed(uint8_t kind) {
    SAFEList* list = (SAFEList*)safe_alloc(sizeof(SAFEList), SAFE_KIND_LIST, kind);
    list->capacity = 10;
    list->length = 0;
    list->element = NULL;
    list->data = safe_xmalloc(list->capacity * sizeof(void*));
    return list;
}

/* Add an element whose reference the caller hands over. */
static inline SAFEList* safe_list_push(SAFEList* list, void* value) {
    if (list->length >= safe_policy.limits.list) {
        safe_fail("list size exceeds maximum of %d", safe_policy.limits.list);
    }
    if (list->length >= list->capacity) {
        list->capacity *= 2;
        list->data = safe_xrealloc(list->data, list->capacity * sizeof(void*));
    }
    ((void**)list->data)[list->length] = value;
    list->length++;
    return list;
}

/* Add an element that stays owned by the caller: a list of heap elements takes its own reference. */
static inline void safe_list_append(SAFEList* list, void* value) {
    if (safe_kind_is_heap(safe_header(list)->meta)) safe_retain(value);
    safe_list_push(list, value);
}

/* An empty list with the element kind of `list`. */
static inline SAFEList* safe_list_like(SAFEList* list) {
    SAFEList* result = safe_list_new_typed(list ? (uint8_t)safe_header(list)->meta : 0);
    if (list) result->element = list->element;
    return result;
}

/* Bounds-checked address of a list element slot, for reads and writes. */
static inline void** safe_list_slot(SAFEList* list, int64_t index) {
    int64_t length = list ? list->length : 0;
    if (index < 0 || index >= length) {
        safe_fail("List index out of bounds: %lld", (long long)index);
    }
    return &((void**)list->data)[index];
}

static inline int64_t safe_list_len(SAFEList* list) {
    return list ? list->length : 0;
}

static inline int64_t safe_list_get_int(SAFEList* list, int64_t index) {
    if (index < 0 || index >= list->length) safe_fail("List index out of bounds: %lld", (long long)index);
    return (int64_t)((void**)list->data)[index];
}

static inline double safe_list_get_float(SAFEList* list, int64_t index) {
    if (index < 0 || index >= list->length) safe_fail("List index out of bounds: %lld", (long long)index);
    return safe_slot_float(((void**)list->data)[index]);
}

static inline char* safe_list_get_str(SAFEList* list, int64_t index) {
    if (index < 0 || index >= list->length) safe_fail("List index out of bounds: %lld", (long long)index);
    return (char*)((void**)list->data)[index];
}

static inline int safe_list_contains_int(SAFEList* list, int64_t value) {
    if (!list) return 0;
    for (int64_t i = 0; i < list->length; i++) {
        if ((int64_t)((void**)list->data)[i] == value) return 1;
    }
    return 0;
}

static inline int safe_list_contains_str(SAFEList* list, const char* value) {
    if (!list) return 0;
    for (int64_t i = 0; i < list->length; i++) {
        if (safe_string_same((char*)((void**)list->data)[i], value)) return 1;
    }
    return 0;
}

static inline int safe_list_contains_float(SAFEList* list, double value) {
    if (!list) return 0;
    for (int64_t i = 0; i < list->length; i++) {
        if (safe_float_same(safe_slot_float(((void**)list->data)[i]), value)) return 1;
    }
    return 0;
}

/* ===== List Slice/Reverse/Remove ===== */

static inline SAFEList* safe_list_slice(SAFEList* list, int64_t start, int64_t end) {
    SAFEList* result = safe_list_like(list);
    if (!list) return result;
    /* Match the interpreter (CollectionBuiltins.java:94) and the bytecode VM
       by trapping on out-of-range arguments rather than silently clamping.
       Clamping hides user errors and diverges from the other backends. */
    if (start < 0 || end < start || end > list->length) {
        safe_fail("slice: index out of bounds (start=%lld, end=%lld, size=%lld)",
                (long long)start, (long long)end, (long long)list->length);
    }
    for (int64_t i = start; i < end; i++) {
        safe_list_append(result, ((void**)list->data)[i]);
    }
    return result;
}

static inline SAFEList* safe_list_reverse(SAFEList* list) {
    SAFEList* result = safe_list_like(list);
    if (!list) return result;
    /* i-- > 0 is the idiomatic reverse iteration — it avoids the "i starts at
       length-1" off-by-one bait and works transparently when length is 0. */
    for (int64_t i = list->length; i-- > 0; ) {
        safe_list_append(result, ((void**)list->data)[i]);
    }
    return result;
}

static inline SAFEList* safe_list_remove_int(SAFEList* list, int64_t value) {
    SAFEList* result = safe_list_like(list);
    if (!list) return result;
    for (int64_t i = 0; i < list->length; i++) {
        if ((int64_t)((void**)list->data)[i] != value) {
            safe_list_append(result, ((void**)list->data)[i]);
        }
    }
    return result;
}

static inline SAFEList* safe_list_remove_str(SAFEList* list, const char* value) {
    SAFEList* result = safe_list_like(list);
    if (!list) return result;
    for (int64_t i = 0; i < list->length; i++) {
        if (!safe_string_same((char*)((void**)list->data)[i], value)) {
            safe_list_append(result, ((void**)list->data)[i]);
        }
    }
    return result;
}

static inline SAFEList* safe_list_remove_float(SAFEList* list, double value) {
    SAFEList* result = safe_list_like(list);
    if (!list) return result;
    for (int64_t i = 0; i < list->length; i++) {
        if (safe_slot_float(((void**)list->data)[i]) != value) {
            safe_list_append(result, ((void**)list->data)[i]);
        }
    }
    return result;
}

static inline SAFEList* safe_list_remove_at(SAFEList* list, int64_t index) {
    const int64_t size = list ? list->length : 0;
    if (index < 0 || index >= size) {
        safe_fail("remove: index out of bounds (%lld, size=%lld)", (long long)index, (long long)size);
    }
    SAFEList* result = safe_list_like(list);
    if (!list) return result;
    for (int64_t i = 0; i < list->length; i++) {
        if (i != index) {
            safe_list_append(result, ((void**)list->data)[i]);
        }
    }
    return result;
}

/* ===== Map Support ===== */

typedef struct SAFEMapEntry {
    int key_tag; /* 0=string, 3=float, 4=a block with a generic value (bytes or enum). A number or boolean has 1
                  * if all keys have the same type, and otherwise 1=int, 2=bool, 5=uint (safe_map_key_tag) */
    union {
        char* string_key;
        int64_t int_key;
        double float_key;
        void* block_key;
    } key;
    int tag;  /* 0=int, 1=float, 2=string, 3=bool, 4=ptr */
    union {
        int64_t int_val;
        double float_val;
        char* string_val;
        bool bool_val;
        void* ptr_val;
    } value;
    struct SAFEMapEntry* next;
    struct SAFEMapEntry* order_next;
    struct SAFEMapEntry* order_prev;
} SAFEMapEntry;

typedef struct {
    SAFEMapEntry** buckets;
    int64_t capacity;
    int64_t length;
    SAFEMapEntry* head;
    SAFEMapEntry* tail;
    const SAFEType* key;     /* both set when generic code uses the map, NULL before */
    const SAFEType* element;
} SAFEMap;

/* Typed map. meta packs (key_kind << 4) | (value_kind & 0xF).
 * Dispose will release each value if value_kind is heap-refcounted, and
 * each key that is a string, as its key_tag says. */
static inline SAFEMap* safe_map_new_typed(uint8_t key_kind, uint8_t value_kind) {
    const uint8_t meta = (uint8_t)(((key_kind & 0xF) << 4) | (value_kind & 0xF));
    SAFEMap* map = (SAFEMap*)safe_alloc(sizeof(SAFEMap), SAFE_KIND_MAP, meta);
    map->capacity = 16;
    map->length = 0;
    map->buckets = (SAFEMapEntry**)safe_xcalloc(map->capacity, sizeof(SAFEMapEntry*));
    map->head = NULL;
    map->tail = NULL;
    map->key = NULL;
    map->element = NULL;
    return map;
}

static inline SAFEMap* safe_map_new(void) {
    SAFEMap* map = (SAFEMap*)safe_alloc(sizeof(SAFEMap), SAFE_KIND_MAP, 0);
    map->capacity = 16;
    map->length = 0;
    map->buckets = (SAFEMapEntry**)safe_xcalloc(map->capacity, sizeof(SAFEMapEntry*));
    map->head = NULL;
    map->tail = NULL;
    map->key = NULL;
    map->element = NULL;
    return map;
}

/* Append entry to insertion-order linked list */
static inline void safe_map_order_append(SAFEMap* map, SAFEMapEntry* entry) {
    entry->order_prev = map->tail;
    entry->order_next = NULL;
    if (map->tail) map->tail->order_next = entry;
    else map->head = entry;
    map->tail = entry;
}

/* Remove entry from insertion-order linked list */
static inline void safe_map_order_remove(SAFEMap* map, SAFEMapEntry* entry) {
    if (entry->order_prev) entry->order_prev->order_next = entry->order_next;
    else map->head = entry->order_next;
    if (entry->order_next) entry->order_next->order_prev = entry->order_prev;
    else map->tail = entry->order_prev;
}

static inline uint64_t safe_map_hash(const char* key, int64_t capacity) {
    uint64_t hash = 5381;
    for (const char* end = key + safe_string_len(key); key < end;) {
        hash = ((hash << 5) + hash) + (unsigned char)*key++;
    }
    return hash % (uint64_t)capacity;
}

static inline uint64_t safe_map_hash_int(int64_t key, int64_t capacity) {
    uint64_t hash = (uint64_t)key;
    hash = ((hash >> 16) ^ hash) * 0x45d9f3b;
    hash = ((hash >> 16) ^ hash) * 0x45d9f3b;
    hash = (hash >> 16) ^ hash;
    return hash % (uint64_t)capacity;
}

static inline SAFEMapEntry* safe_map_find(SAFEMap* map, const char* key) {
    uint64_t bucket = safe_map_hash(key, map->capacity);
    SAFEMapEntry* entry = map->buckets[bucket];
    while (entry) {
        if (entry->key_tag == 0 && safe_string_same(entry->key.string_key, key)) return entry;
        entry = entry->next;
    }
    return NULL;
}

static inline SAFEMapEntry* safe_map_find_tagged(SAFEMap* map, int64_t key, int tag) {
    uint64_t bucket = safe_map_hash_int(key, map->capacity);
    SAFEMapEntry* entry = map->buckets[bucket];
    while (entry) {
        if (entry->key_tag == tag && entry->key.int_key == key) return entry;
        entry = entry->next;
    }
    return NULL;
}

static inline SAFEMapEntry* safe_map_find_ikey(SAFEMap* map, int64_t key) {
    return safe_map_find_tagged(map, key, 1);
}

/* Float-key hash and find */
static inline uint64_t safe_map_hash_float(double key, int64_t capacity) {
    uint64_t bits;
    if (key == 0) key = 0;       /* -0.0 is the same key */
    if (isnan(key)) key = NAN;   /* and so is every NaN */
    memcpy(&bits, &key, sizeof(bits));
    bits = ((bits >> 16) ^ bits) * 0x45d9f3b;
    bits = ((bits >> 16) ^ bits) * 0x45d9f3b;
    bits = (bits >> 16) ^ bits;
    return bits % (uint64_t)capacity;
}

static inline SAFEMapEntry* safe_map_find_fkey(SAFEMap* map, double key) {
    uint64_t bucket = safe_map_hash_float(key, map->capacity);
    SAFEMapEntry* entry = map->buckets[bucket];
    while (entry) {
        if (entry->key_tag == 3 && safe_float_same(entry->key.float_key, key)) return entry;
        entry = entry->next;
    }
    return NULL;
}

static uint64_t safe_map_hash_block(void* key, int64_t capacity);

/* The counted block of a key, or NULL. */
static inline void* safe_map_key_block(const SAFEMapEntry* entry) {
    return entry->key_tag == 0 ? entry->key.string_key : entry->key_tag == 4 ? entry->key.block_key : NULL;
}

/* Free an entry that was taken out of the map, and release what it holds. */
static inline void safe_map_discard(SAFEMap* map, SAFEMapEntry* entry) {
    safe_release(safe_map_key_block(entry));
    if (safe_kind_is_heap(safe_header(map)->meta & 0xF)) safe_release(entry->value.ptr_val);
    free(entry);
}

/* Put an entry into the bucket of its key. */
static inline void safe_map_link(SAFEMap* map, SAFEMapEntry* entry) {
    const uint64_t bucket =
        entry->key_tag == 0 ? safe_map_hash(entry->key.string_key, map->capacity)
        : entry->key_tag == 3 ? safe_map_hash_float(entry->key.float_key, map->capacity)
        : entry->key_tag == 4 ? safe_map_hash_block(entry->key.block_key, map->capacity)
        : safe_map_hash_int(entry->key.int_key, map->capacity);
    entry->next = map->buckets[bucket];
    map->buckets[bucket] = entry;
}

/* Add an entry whose key is not in the map. Twice as many buckets are made when all are used on average,
 * so that finding a key does not take longer in a large map. */
static inline void safe_map_insert(SAFEMap* map, SAFEMapEntry* entry) {
    safe_map_order_append(map, entry);
    map->length++;
    if (map->length <= map->capacity) { safe_map_link(map, entry); return; }
    free(map->buckets);
    map->capacity *= 2;
    map->buckets = (SAFEMapEntry**)safe_xcalloc(map->capacity, sizeof(SAFEMapEntry*));
    for (SAFEMapEntry* e = map->head; e; e = e->order_next) safe_map_link(map, e);
}

/* Float-keyed put functions */
/* Pointer values. The caller hands over its reference to `value`; `kind` is the value kind, which an
 * empty map without one adopts. */
static inline void safe_map_adopt(SAFEMap* map, uint8_t kind) {
    SAFEHeader* header = safe_header(map);
    if (map->length == 0) header->meta = (uint16_t)((header->meta & 0xF0) | (kind & 0xF));
}

static inline void safe_map_replace(SAFEMap* map, SAFEMapEntry* entry, void* value) {
    if (safe_kind_is_heap(safe_header(map)->meta & 0xF)) safe_release(entry->value.ptr_val);
    entry->tag = 4;
    entry->value.ptr_val = value;
}

static inline void safe_map_fkey_put_int(SAFEMap* map, double key, int64_t value) {
    SAFEMapEntry* existing = safe_map_find_fkey(map, key);
    if (existing) { existing->tag = 0; existing->value.int_val = value; return; }
    SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
    entry->key_tag = 3; entry->key.float_key = key;
    entry->tag = 0; entry->value.int_val = value;
    safe_map_insert(map, entry);
}

static inline void safe_map_fkey_put_float(SAFEMap* map, double key, double value) {
    SAFEMapEntry* existing = safe_map_find_fkey(map, key);
    if (existing) { existing->tag = 1; existing->value.float_val = value; return; }
    SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
    entry->key_tag = 3; entry->key.float_key = key;
    entry->tag = 1; entry->value.float_val = value;
    safe_map_insert(map, entry);
}

static inline void safe_map_fkey_put_bool(SAFEMap* map, double key, bool value) {
    SAFEMapEntry* existing = safe_map_find_fkey(map, key);
    if (existing) { existing->tag = 3; existing->value.bool_val = value; return; }
    SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
    entry->key_tag = 3; entry->key.float_key = key;
    entry->tag = 3; entry->value.bool_val = value;
    safe_map_insert(map, entry);
}

static inline void safe_map_fkey_put_ptr(SAFEMap* map, double key, void* value, uint8_t kind) {
    safe_map_adopt(map, kind);
    SAFEMapEntry* existing = safe_map_find_fkey(map, key);
    if (existing) { safe_map_replace(map, existing, value); return; }
    SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
    entry->key_tag = 3; entry->key.float_key = key;
    entry->tag = 4; entry->value.ptr_val = value;
    safe_map_insert(map, entry);
}

static inline void* safe_map_fkey_get_ptr(SAFEMap* map, double key) {
    SAFEMapEntry* entry = safe_map_find_fkey(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.ptr_val;
}

/* Float-keyed get functions */
static inline int64_t safe_map_fkey_get_int(SAFEMap* map, double key) {
    SAFEMapEntry* entry = safe_map_find_fkey(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.int_val;
}

static inline double safe_map_fkey_get_float(SAFEMap* map, double key) {
    SAFEMapEntry* entry = safe_map_find_fkey(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.float_val;
}

static inline char* safe_map_fkey_get_str(SAFEMap* map, double key) {
    SAFEMapEntry* entry = safe_map_find_fkey(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.string_val;
}

static inline bool safe_map_fkey_get_bool(SAFEMap* map, double key) {
    SAFEMapEntry* entry = safe_map_find_fkey(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.bool_val;
}

static inline int safe_map_contains_fkey(SAFEMap* map, double key) {
    return safe_map_find_fkey(map, key) != NULL;
}

static inline int safe_map_fkey_remove(SAFEMap* map, double key) {
    uint64_t bucket = safe_map_hash_float(key, map->capacity);
    SAFEMapEntry* entry = map->buckets[bucket];
    SAFEMapEntry* previous = NULL;
    while (entry) {
        if (entry->key_tag == 3 && safe_float_same(entry->key.float_key, key)) {
            if (previous) previous->next = entry->next;
            else map->buckets[bucket] = entry->next;
            safe_map_order_remove(map, entry);
            map->length--;
            safe_map_discard(map, entry);
            return 1;
        }
        previous = entry;
        entry = entry->next;
    }
    return 0;
}

/* String-keyed put functions. A new entry shares the key, which stays owned by the caller. */
static inline void safe_map_put_int(SAFEMap* map, const char* key, int64_t value) {
    SAFEMapEntry* existing = safe_map_find(map, key);
    if (existing) {
        existing->tag = 0;
        existing->value.int_val = value;
        return;
    }
    SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
    entry->key_tag = 0;
    entry->key.string_key = (char*)safe_retain((void*)key);
    entry->tag = 0;
    entry->value.int_val = value;
    safe_map_insert(map, entry);
}

static inline void safe_map_put_float(SAFEMap* map, const char* key, double value) {
    SAFEMapEntry* existing = safe_map_find(map, key);
    if (existing) {
        existing->tag = 1;
        existing->value.float_val = value;
        return;
    }
    SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
    entry->key_tag = 0;
    entry->key.string_key = (char*)safe_retain((void*)key);
    entry->tag = 1;
    entry->value.float_val = value;
    safe_map_insert(map, entry);
}

static inline void safe_map_put_bool(SAFEMap* map, const char* key, bool value) {
    SAFEMapEntry* existing = safe_map_find(map, key);
    if (existing) {
        existing->tag = 3;
        existing->value.bool_val = value;
        return;
    }
    SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
    entry->key_tag = 0;
    entry->key.string_key = (char*)safe_retain((void*)key);
    entry->tag = 3;
    entry->value.bool_val = value;
    safe_map_insert(map, entry);
}

static inline void safe_map_put_ptr(SAFEMap* map, const char* key, void* value, uint8_t kind) {
    safe_map_adopt(map, kind);
    SAFEMapEntry* existing = safe_map_find(map, key);
    if (existing) { safe_map_replace(map, existing, value); return; }
    SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
    entry->key_tag = 0;
    entry->key.string_key = (char*)safe_retain((void*)key);
    entry->tag = 4;
    entry->value.ptr_val = value;
    safe_map_insert(map, entry);
}

/* The value stays owned by the map. */
static inline void* safe_map_get_ptr(SAFEMap* map, const char* key) {
    SAFEMapEntry* entry = safe_map_find(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.ptr_val;
}

/* Address of an entry's pointer value, for reads and writes below it. */
static inline void** safe_map_slot(SAFEMapEntry* entry) {
    if (!entry) {
        safe_fail("Key not found in map");
    }
    return &entry->value.ptr_val;
}

/* Int-keyed put functions */
static inline void safe_map_ikey_put_int(SAFEMap* map, int64_t key, int64_t value) {
    SAFEMapEntry* existing = safe_map_find_ikey(map, key);
    if (existing) {
        existing->tag = 0;
        existing->value.int_val = value;
        return;
    }
    SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
    entry->key_tag = 1;
    entry->key.int_key = key;
    entry->tag = 0;
    entry->value.int_val = value;
    safe_map_insert(map, entry);
}

static inline void safe_map_ikey_put_float(SAFEMap* map, int64_t key, double value) {
    SAFEMapEntry* existing = safe_map_find_ikey(map, key);
    if (existing) {
        existing->tag = 1;
        existing->value.float_val = value;
        return;
    }
    SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
    entry->key_tag = 1;
    entry->key.int_key = key;
    entry->tag = 1;
    entry->value.float_val = value;
    safe_map_insert(map, entry);
}

static inline void safe_map_ikey_put_bool(SAFEMap* map, int64_t key, bool value) {
    SAFEMapEntry* existing = safe_map_find_ikey(map, key);
    if (existing) {
        existing->tag = 3;
        existing->value.bool_val = value;
        return;
    }
    SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
    entry->key_tag = 1;
    entry->key.int_key = key;
    entry->tag = 3;
    entry->value.bool_val = value;
    safe_map_insert(map, entry);
}

/* Int-keyed ptr put/get */
static inline void safe_map_put_tagged(SAFEMap* map, int64_t key, int tag, void* value, uint8_t kind) {
    safe_map_adopt(map, kind);
    SAFEMapEntry* existing = safe_map_find_tagged(map, key, tag);
    if (existing) { safe_map_replace(map, existing, value); return; }
    SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
    entry->key_tag = tag;
    entry->key.int_key = key;
    entry->tag = 4;
    entry->value.ptr_val = value;
    safe_map_insert(map, entry);
}

static inline void safe_map_ikey_put_ptr(SAFEMap* map, int64_t key, void* value, uint8_t kind) {
    safe_map_put_tagged(map, key, 1, value, kind);
}

static inline void* safe_map_ikey_get_ptr(SAFEMap* map, int64_t key) {
    SAFEMapEntry* entry = safe_map_find_ikey(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.ptr_val;
}

/* Int-keyed get functions */
static inline int64_t safe_map_ikey_get_int(SAFEMap* map, int64_t key) {
    SAFEMapEntry* entry = safe_map_find_ikey(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.int_val;
}

static inline char* safe_map_ikey_get_str(SAFEMap* map, int64_t key) {
    SAFEMapEntry* entry = safe_map_find_ikey(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.string_val;
}

static inline double safe_map_ikey_get_float(SAFEMap* map, int64_t key) {
    SAFEMapEntry* entry = safe_map_find_ikey(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.float_val;
}

static inline bool safe_map_ikey_get_bool(SAFEMap* map, int64_t key) {
    SAFEMapEntry* entry = safe_map_find_ikey(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.bool_val;
}

/* String-keyed get functions
 * C cannot return a tagged void like the interpreter does.
 * Use safe_map_has() / safe_map_contains() before access to avoid this. */
static inline int64_t safe_map_get_int(SAFEMap* map, const char* key) {
    SAFEMapEntry* entry = safe_map_find(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.int_val;
}

static inline double safe_map_get_float(SAFEMap* map, const char* key) {
    SAFEMapEntry* entry = safe_map_find(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.float_val;
}

static inline char* safe_map_get_str(SAFEMap* map, const char* key) {
    SAFEMapEntry* entry = safe_map_find(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.string_val;
}

static inline bool safe_map_get_bool(SAFEMap* map, const char* key) {
    SAFEMapEntry* entry = safe_map_find(map, key);
    if (!entry) safe_fail("Key not found in map");
    return entry->value.bool_val;
}

static inline int safe_map_contains(SAFEMap* map, const char* key) {
    return safe_map_find(map, key) != NULL;
}

static inline int safe_map_has(SAFEMap* map, const char* key) {
    return safe_map_find(map, key) != NULL;
}

static inline int safe_map_contains_ikey(SAFEMap* map, int64_t key) {
    return safe_map_find_ikey(map, key) != NULL;
}

static inline int safe_map_has_ikey(SAFEMap* map, int64_t key) {
    return safe_map_find_ikey(map, key) != NULL;
}

static inline int64_t safe_map_len(SAFEMap* map) {
    return map ? map->length : 0;
}

static inline int safe_map_remove(SAFEMap* map, const char* key) {
    uint64_t bucket = safe_map_hash(key, map->capacity);
    SAFEMapEntry* entry = map->buckets[bucket];
    SAFEMapEntry* previous = NULL;
    while (entry) {
        if (entry->key_tag == 0 && safe_string_same(entry->key.string_key, key)) {
            if (previous) previous->next = entry->next;
            else map->buckets[bucket] = entry->next;
            safe_map_order_remove(map, entry);
            map->length--;
            safe_map_discard(map, entry);
            return 1;
        }
        previous = entry;
        entry = entry->next;
    }
    return 0;
}

static inline int safe_map_ikey_remove(SAFEMap* map, int64_t key) {
    uint64_t bucket = safe_map_hash_int(key, map->capacity);
    SAFEMapEntry* entry = map->buckets[bucket];
    SAFEMapEntry* previous = NULL;
    while (entry) {
        if (entry->key_tag == 1 && entry->key.int_key == key) {
            if (previous) previous->next = entry->next;
            else map->buckets[bucket] = entry->next;
            safe_map_order_remove(map, entry);
            map->length--;
            safe_map_discard(map, entry);
            return 1;
        }
        previous = entry;
        entry = entry->next;
    }
    return 0;
}

static inline SAFEList* safe_map_keys(SAFEMap* map) {
    SAFEList* list = safe_list_new_typed(map && map->head && map->head->key_tag == 0 ? SAFE_KIND_STRING : 0);
    if (!map) return list;
    SAFEMapEntry* entry = map->head;
    while (entry) {
        if (entry->key_tag == 0) {
            safe_list_append(list, entry->key.string_key);
        } else if (entry->key_tag == 1) {
            safe_list_append(list, (void*)(entry->key.int_key));
        } else if (entry->key_tag == 3) {
            safe_list_append(list, safe_float_slot(entry->key.float_key));
        }
        entry = entry->order_next;
    }
    return list;
}

static inline SAFEList* safe_map_values_int(SAFEMap* map) {
    SAFEList* list = safe_list_new();
    if (!map) return list;
    SAFEMapEntry* entry = map->head;
    while (entry) {
        safe_list_append(list, (void*)(entry->value.int_val));
        entry = entry->order_next;
    }
    return list;
}

static inline SAFEList* safe_map_values_float(SAFEMap* map) {
    SAFEList* list = safe_list_new();
    if (!map) return list;
    SAFEMapEntry* entry = map->head;
    while (entry) {
        safe_list_append(list, safe_float_slot(entry->value.float_val));
        entry = entry->order_next;
    }
    return list;
}

static inline SAFEList* safe_map_values_bool(SAFEMap* map) {
    SAFEList* list = safe_list_new();
    if (!map) return list;
    SAFEMapEntry* entry = map->head;
    while (entry) {
        safe_list_append(list, (void*)((int64_t)entry->value.bool_val));
        entry = entry->order_next;
    }
    return list;
}

static inline SAFEList* safe_map_values_ptr(SAFEMap* map) {
    if (!map) return safe_list_new();
    SAFEList* list = safe_list_new_typed((uint8_t)(safe_header(map)->meta & 0xF));
    SAFEMapEntry* entry = map->head;
    while (entry) {
        safe_list_append(list, entry->value.ptr_val);
        entry = entry->order_next;
    }
    return list;
}

/* ===== Copy on write ===== */

/* A copy of a list or map whose heap elements are shared with, and retained from, the original. */
static inline void* safe_copy(void* body) {
    if (!body) return NULL;
    if (safe_header(body)->kind == SAFE_KIND_LIST) {
        SAFEList* list = (SAFEList*)body;
        SAFEList* result = safe_list_like(list);
        if (list->length > result->capacity) {
            result->capacity = list->length;
            result->data = safe_xrealloc(result->data, result->capacity * sizeof(void*));
        }
        for (int64_t i = 0; i < list->length; i++) safe_list_append(result, ((void**)list->data)[i]);
        return result;
    }
    SAFEMap* map = (SAFEMap*)body;
    const uint8_t meta = (uint8_t)safe_header(body)->meta;
    const int heap = safe_kind_is_heap(meta & 0xF);
    SAFEMap* result = safe_map_new_typed(meta >> 4, meta & 0xF);
    result->key = map->key;
    result->element = map->element;
    for (SAFEMapEntry* e = map->head; e; e = e->order_next) {
        SAFEMapEntry* entry = (SAFEMapEntry*)safe_xmalloc(sizeof(SAFEMapEntry));
        *entry = *e;
        if (safe_map_key_block(entry)) safe_retain(safe_map_key_block(entry));
        if (heap) safe_retain(entry->value.ptr_val);
        safe_map_insert(result, entry);
    }
    return result;
}

/* Take over the caller's reference to a list or map and return one that is safe to write to: the
 * block itself when that was the only reference, a copy otherwise. */
static inline void* safe_own(void* body) {
    if (!body || safe_rc_count(safe_header(body)) == 1) return body;
    void* result = safe_copy(body);
    safe_release(body);
    return result;
}

/* As safe_own, for a list or map held in `slot` of `parent`. A parent without an element kind does
 * not count its references, so the child's count proves nothing and the child is always copied. */
static inline void* safe_own_slot(void* parent, void** slot) {
    SAFEHeader* header = safe_header(parent);
    const uint8_t kind = header->kind == SAFE_KIND_MAP ? header->meta & 0xF : (uint8_t)header->meta;
    *slot = safe_kind_is_heap(kind) ? safe_own(*slot) : safe_copy(*slot);
    return *slot;
}

/* Replace an element, taking over the caller's reference to `value`. */
static inline void safe_list_store(SAFEList* list, int64_t index, void* value) {
    void** slot = safe_list_slot(list, index);
    if (safe_kind_is_heap(safe_header(list)->meta)) safe_release(*slot);
    *slot = value;
}

/* Add an element at the end, taking over the caller's references to both arguments. `kind` is the
 * element kind, which an empty list without one adopts. */
static inline SAFEList* safe_list_extend(SAFEList* list, void* value, uint8_t kind) {
    SAFEList* result = list ? (SAFEList*)safe_own(list) : safe_list_new();
    if (result->length == 0) safe_header(result)->meta = kind;
    safe_list_push(result, value);
    return result;
}

static inline char* safe_list_text(SAFEList* list, int64_t index) { return (char*)((void**)list->data)[index]; }
static inline SAFEList* safe_list_sort(SAFEList* list, int kind);

#include "safe_builtins.h"

/* ===== IO Functions ===== */

static inline void safe_println_str(const char* s) { printf("%s\n", s); }
static inline void safe_println_int(int64_t v) { printf("%lld\n", (long long)v); }
static inline void safe_println_uint(uint64_t v) { printf("%llu\n", (unsigned long long)v); }
static inline void safe_println_float(double v) { printf("%g\n", v); }
static inline void safe_println_bool(bool v) { printf("%s\n", v ? "true" : "false"); }

static inline void safe_print_str(const char* s) { printf("%s", s); }
static inline void safe_print_int(int64_t v) { printf("%lld", (long long)v); }
static inline void safe_print_uint(uint64_t v) { printf("%llu", (unsigned long long)v); }
static inline void safe_print_float(double v) { printf("%g", v); }
static inline void safe_print_bool(bool v) { printf("%s", v ? "true" : "false"); }

/* Render a list as "[e0, e1, ...]", matching the interpreter's formatting
 * (SAFEValue.join): elements separated by ", ", wrapped in square brackets,
 * strings unquoted. The element `kind` is supplied by the code generator from
 * the static element type — the runtime cannot recover it for scalar lists,
 * whose slots hold the bare integer or float, or a char* for strings.
 * kind: 0=int, 1=float, 2=string, 3=bool, 4=uint. */
static inline char* safe_list_to_string(SAFEList* list, int kind) {
    SAFEBuilder builder = safe_builder_new();
    safe_builder_add(&builder, "[");
    for (int64_t i = 0; i < safe_list_len(list); i++) {
        void* slot = ((void**)list->data)[i];
        if (i > 0) safe_builder_add(&builder, ", ");
        switch (kind) {
            case 1: safe_builder_take(&builder, safe_string_val_float(safe_slot_float(slot))); break;
            case 2: safe_builder_take(&builder, (char*)safe_retain(slot)); break;
            case 3: safe_builder_take(&builder, safe_string_val_bool(slot != NULL)); break;
            case 4: safe_builder_take(&builder, safe_string_val_uint((uint64_t)slot)); break;
            default: safe_builder_take(&builder, safe_string_val((int64_t)slot)); break;
        }
    }
    safe_builder_add(&builder, "]");
    return safe_builder_finish(&builder);
}

static inline bool safe_bool_val(const char* str) {
    return str && (str[0] == 't' || str[0] == 'T' || strcmp(str, "1") == 0);
}

/* ===== Random Numbers ===== */

static inline void safe_random_start(void) {
    if (safe_random_ready) return;
    struct timespec now;
    clock_gettime(CLOCK_REALTIME, &now);
    safe_random_seed((int64_t)now.tv_nsec * 1000003 + now.tv_sec + getpid());
}

static inline double safe_rand(void) {
    safe_random_start();
    return safe_random_float();
}

static inline int64_t safe_randint(int64_t low, int64_t high) {
    safe_random_start();
    return safe_random_between(low, high);
}

/* ===== Range Function ===== */

static inline SAFEList* safe_range(int64_t start, int64_t end, int64_t step) {
    SAFEList* list = safe_list_new();
    const int64_t size = safe_range_count(start, end, step);
    for (int64_t i = 0; i < size; i++) safe_list_append(list, (void*)(start + i * step));
    return list;
}

static inline SAFEList* safe_range_step(int64_t start, int64_t end, int64_t step) {
    SAFEList* list = safe_list_new();
    const int64_t size = safe_range_size(start, end, step);
    for (int64_t i = 0; i < size; i++) safe_list_append(list, (void*)(start + i * step));
    return list;
}

static inline SAFEList* safe_range_inclusive(int64_t start, int64_t end) {
    return safe_range_step(start, end, 1);
}

/* ===== Host identity (OS, ARCH, OS_VERSION, PLATFORM) =====
 * Asked when the program runs, because it can be built on another machine. runtime/Host.java has the
 * same rules for the names. The caller owns the text. */
static inline char* safe_host(const int which) {
    struct utsname info;
    if (uname(&info) != 0) return SAFE_TEXT("unknown");
    if (which == 2) {
#ifdef __APPLE__
        char version[64];
        size_t size = sizeof(version);
        if (sysctlbyname("kern.osproductversion", version, &size, NULL, 0) == 0) return safe_string_new(version);
#endif
        return safe_string_new(info.release);
    }
    char* name = which == 1 ? info.machine : info.sysname;
    for (char* c = name; *c; c++) *c = (char)tolower((unsigned char)*c);
    if (strcmp(name, "darwin") == 0) return SAFE_TEXT("macos");
    if (strcmp(name, "amd64") == 0) return SAFE_TEXT("x86_64");
    if (strcmp(name, "arm64") == 0) return SAFE_TEXT("aarch64");
    return safe_string_new(name);
}

static inline char* safe_os(void) { return safe_host(0); }
static inline char* safe_arch(void) { return safe_host(1); }
static inline char* safe_osversion(void) { return safe_host(2); }
static inline char* safe_platform(void) { return safe_host(0); }

/* ===== Heap struct helper for tuple storage ===== */

static inline void* safe_heap_struct(const void* data, size_t size) {
    void* p = malloc(size);
    memcpy(p, data, size);
    return p;
}

/* ===== SAFEValue Union (for mixed-type containers) ===== */

typedef union {
    int64_t int_val;
    uint64_t uint_val;
    double float_val;
    char* string_val;
    bool bool_val;
    SAFEList* list_val;
    SAFEMap* map_val;
    void* ptr_val;
} SAFEValue;

/* ===== Tuple Support ===== */

/* Programs with larger tuples define 64. All tuples have this size, so it is small by default. */
#ifndef SAFE_MAX_TUPLE_SIZE
#define SAFE_MAX_TUPLE_SIZE 16
#endif

typedef struct {
    int count;
#if SAFE_MAX_TUPLE_SIZE > 16
    uint64_t counted; /* bit N: element N is a counted block. Smaller tuples use the header. */
#endif
    SAFEValue elements[SAFE_MAX_TUPLE_SIZE];
} SAFETuple;

static inline SAFETuple safe_tuple_new(int count) {
    if (count > SAFE_MAX_TUPLE_SIZE) {
        safe_fail("Tuple size %d exceeds maximum of %d", count, SAFE_MAX_TUPLE_SIZE);
    }
    SAFETuple tuple;
    memset(&tuple, 0, sizeof(SAFETuple));
    tuple.count = count;
    return tuple;
}

/* ===== Set Support ===== */

typedef struct {
    SAFEValue* data;
    int64_t length;
    int64_t capacity;
    int tag; /* 0=int, 1=float, 2=string, 3=bool */
    const SAFEType* element; /* set when generic code uses the set, NULL before */
} SAFESet;

static inline int safe_value_equals(SAFEValue a, SAFEValue b, int tag) {
    switch (tag) {
        case 0: return a.int_val == b.int_val;
        case 1: return safe_float_same(a.float_val, b.float_val);
        case 2: return a.string_val && b.string_val && safe_string_same(a.string_val, b.string_val);
        case 3: return a.bool_val == b.bool_val;
        default: return a.int_val == b.int_val;
    }
}

static inline SAFESet* safe_set_new(void) {
    SAFESet* set = (SAFESet*)safe_alloc(sizeof(SAFESet), SAFE_KIND_SET, 0);
    set->capacity = 8;
    set->length = 0;
    set->tag = 0;
    set->element = NULL;
    set->data = (SAFEValue*)safe_xmalloc(set->capacity * sizeof(SAFEValue));
    return set;
}

/* Typed set. meta = element kind; dispose releases each heap
 * element when the set is freed. */
static inline SAFESet* safe_set_new_typed(uint8_t kind) {
    SAFESet* set = safe_set_new();
    safe_header(set)->meta = kind;
    if (kind == SAFE_KIND_STRING) set->tag = 2;
    return set;
}

static inline int safe_set_contains(SAFESet* set, SAFEValue value) {
    if (!set) return 0;
    for (int64_t i = 0; i < set->length; i++) {
        if (safe_value_equals(set->data[i], value, set->tag)) return 1;
    }
    return 0;
}

/* Add a value, taking over the caller's reference. */
static inline void safe_set_add_mut(SAFESet* set, SAFEValue value) {
    const int counted = safe_kind_is_heap((uint8_t)safe_header(set)->meta);
    if (safe_set_contains(set, value)) {
        if (counted) safe_release(value.ptr_val);
        return;
    }
    if (set->length >= set->capacity) {
        set->capacity *= 2;
        set->data = (SAFEValue*)safe_xrealloc(set->data, set->capacity * sizeof(SAFEValue));
    }
    set->data[set->length++] = value;
}

/* An empty set for elements like those of `set`. */
static inline SAFESet* safe_set_like(SAFESet* set) {
    SAFESet* result = safe_set_new_typed(set ? (uint8_t)safe_header(set)->meta : 0);
    result->tag = set ? set->tag : 0;
    return result;
}

/* Add a value that another set holds. */
static inline void safe_set_share(SAFESet* set, SAFEValue value) {
    if (safe_kind_is_heap((uint8_t)safe_header(set)->meta)) safe_retain(value.ptr_val);
    safe_set_add_mut(set, value);
}

/* A new set with the elements of `set`, which are all different, so none is looked for. */
static inline SAFESet* safe_set_copy(SAFESet* set) {
    SAFESet* result = safe_set_like(set);
    if (!set) return result;
    if (set->length > result->capacity) {
        result->capacity = set->length;
        result->data = (SAFEValue*)safe_xrealloc(result->data, result->capacity * sizeof(SAFEValue));
    }
    memcpy(result->data, set->data, set->length * sizeof(SAFEValue));
    result->length = set->length;
    if (safe_kind_is_heap((uint8_t)safe_header(set)->meta)) {
        for (int64_t i = 0; i < set->length; i++) safe_retain(set->data[i].ptr_val);
    }
    return result;
}

/* A new set that also has `value`, whose reference the caller hands over. `kind` and `tag` say what it is,
 * because an empty set may not know that. */
static inline SAFESet* safe_set_add(SAFESet* set, SAFEValue value, uint8_t kind, int tag) {
    SAFESet* result = set && set->length > 0 ? safe_set_copy(set) : safe_set_new_typed(kind);
    result->tag = tag;
    safe_set_add_mut(result, value);
    return result;
}

static inline int64_t safe_set_len(SAFESet* set) {
    return set ? set->length : 0;
}

static inline SAFESet* safe_set_union(SAFESet* a, SAFESet* b) {
    SAFESet* result = a && a->length > 0 ? safe_set_copy(a) : safe_set_like(b);
    if (b) for (int64_t i = 0; i < b->length; i++) safe_set_share(result, b->data[i]);
    return result;
}

static inline SAFESet* safe_set_intersect(SAFESet* a, SAFESet* b) {
    SAFESet* result = safe_set_like(a);
    if (!a || !b) return result;
    for (int64_t i = 0; i < a->length; i++) {
        if (safe_set_contains(b, a->data[i])) {
            safe_set_share(result, a->data[i]);
        }
    }
    return result;
}

static inline SAFESet* safe_set_difference(SAFESet* a, SAFESet* b) {
    SAFESet* result = safe_set_like(a);
    if (!a) return result;
    for (int64_t i = 0; i < a->length; i++) {
        if (!b || !safe_set_contains(b, a->data[i])) {
            safe_set_share(result, a->data[i]);
        }
    }
    return result;
}

/* ===== Closure Support ===== */

typedef struct {
    void* fn;
    void* context;
    int arity;
    /* The number of counted captures. They come first in the context. */
    uint16_t meta;
} SAFEClosure;

static inline SAFEClosure safe_closure_new(void* fn, void* context, int arity) {
    SAFEClosure closure;
    closure.fn = fn;
    closure.context = context;
    closure.arity = arity;
    closure.meta = 0;
    return closure;
}

/* A closure whose first `meta` captures are counted. */
static inline SAFEClosure safe_closure_new_meta(void* fn, void* context, int arity, uint16_t meta) {
    SAFEClosure closure;
    closure.fn = fn;
    closure.context = context;
    closure.arity = arity;
    closure.meta = meta;
    return closure;
}

static inline SAFEClosure* safe_closure_box(SAFEClosure closure) {
    SAFEClosure* boxed = (SAFEClosure*)safe_alloc(sizeof(SAFEClosure), SAFE_KIND_CLOSURE, closure.meta);
    *boxed = closure;
    return boxed;
}

/* A closure that calls `fn`, which finds `inner` in its context. Takes over the reference. */
static inline SAFEClosure* safe_closure_adapt(void* fn, SAFEClosure* inner) {
    void** context = (void**)safe_alloc(sizeof(void*), SAFE_KIND_RAW, 0);
    context[0] = inner;
    return safe_closure_box(safe_closure_new_meta(fn, context, inner->arity, 1));
}

// ======================== Args ========================

static int __safe_argc = 0;
static char** __safe_argv = NULL;

static inline void safe_init_args(int argc, char** argv) {
    __safe_argc = argc;
    __safe_argv = argv;
}

static inline SAFEList* safe_args(void) {
    SAFEList* list = safe_list_new_typed(SAFE_KIND_STRING);
    for (int i = 1; i < __safe_argc; i++) {
        safe_list_push(list, safe_string_new(__safe_argv[i]));
    }
    return list;
}

/* ===== Additional builtins for storage modules ===== */

static int safe_compare_int(const void* a, const void* b) {
    const int64_t left = *(const int64_t*)a, right = *(const int64_t*)b;
    return (left > right) - (left < right);
}

static int safe_compare_uint(const void* a, const void* b) {
    const uint64_t left = *(const uint64_t*)a, right = *(const uint64_t*)b;
    return (left > right) - (left < right);
}

static int safe_compare_float(const void* a, const void* b) {
    return safe_float_rank(*(const double*)a, *(const double*)b);
}

static int safe_compare_str(const void* a, const void* b) {
    return safe_string_order(*(char* const*)a, *(char* const*)b);
}

/* kind is the element type, numbered as in safe_list_to_string. Others use safe_list_ordered. */
static inline SAFEList* safe_list_sort(SAFEList* list, int kind) {
    SAFEList* result = safe_list_like(list);
    if (!list) return result;
    for (int64_t i = 0; i < list->length; i++) {
        safe_list_append(result, ((void**)list->data)[i]);
    }
    int (*compare)(const void*, const void*);
    switch (kind) {
        case 0: case 3: compare = safe_compare_int; break;
        case 1: compare = safe_compare_float; break;
        case 2: compare = safe_compare_str; break;
        case 4: compare = safe_compare_uint; break;
        default: return result; /* the list is empty */
    }
    safe_sort(result->data, (size_t)result->length, sizeof(void*), compare);
    return result;
}

/* ===== Recursion Depth Guard ===== */

static int __safe_recursion_depth = 0;

static void safe_check_recursion(const char* name) {
    if (++__safe_recursion_depth > safe_policy.limits.depth) {
        safe_fail("Maximum call depth exceeded (%d) in: %s", safe_policy.limits.depth, name);
    }
}

/* ===== Decreases Clause Stack ===== */

#define SAFE_DECREASES_STACK_SIZE SAFE_MAX_DEPTH

typedef struct SAFEDecreasesStack {
    int64_t values[SAFE_DECREASES_STACK_SIZE];
    int sp;
    int mark; /* what `sp` was when the handler of a server was called */
    bool known;
    struct SAFEDecreasesStack* next;
} SAFEDecreasesStack;

/* The stacks that were used. */
static SAFEDecreasesStack* safe_measures = NULL;

static void safe_check_decreases_push(SAFEDecreasesStack* stack, int64_t value, const char* name) {
    if (stack->sp >= SAFE_DECREASES_STACK_SIZE) {
        safe_fail("Decreases stack overflow for: %s", name);
    }
    if (!stack->known) {
        stack->known = true;
        stack->next = safe_measures;
        safe_measures = stack;
    }
    stack->values[stack->sp++] = value;
}

/* ===== safe_dispose — per-kind teardown =====
 * Called by safe_release at refs → 0. Releases heap-refcounted children
 * based on the container's kind/meta, then frees malloc'd buffers.
 *
 * Dispatch uses a function table indexed by kind — each kind's teardown
 * lives in a small inlinable helper. dispose_enum walks a secondary
 * table registered per recursive enum type (see safe_register_enum),
 * which codegen populates from CEnumGenerator.
 *
 * Meta encoding recap:
 *   LIST / SET : meta = element kind
 *   MAP        : meta = (key_kind<<4) | value_kind
 *   TUPLE      : meta = bitmap — bit N set means element N is heap
 *   OBJECT     : meta = type id; a struct held by a list, map or closure
 *   ENUM       : meta = type id. Each type registers a visitor through
 *                safe_register_enum()
 *   CLOSURE    : meta = bitmap over captures (bit N set = capture N
 *                is heap-kind)
 *   STRING     : meta = 0 (dispose is a no-op: heap strings store the
 *                payload inline with the length prefix, so freeing the
 *                block is all that's needed)
 *   BYTES, RAW : meta = 0
 */

static inline void safe_dispose_list(void* body) {
    SAFEList* l = (SAFEList*)body;
    const uint8_t meta = safe_header(body)->meta;
    if (safe_kind_is_heap(meta)) {
        void** slots = (void**)l->data;
        for (int64_t i = 0; i < l->length; i++) safe_release(slots[i]);
    }
    if (l->data) { free(l->data); l->data = NULL; }
}

static inline void safe_map_free(SAFEMap* map) {
    SAFEMapEntry* entry = map->head;
    while (entry) {
        SAFEMapEntry* next = entry->order_next;
        free(entry);
        entry = next;
    }
    map->head = NULL;
    if (map->buckets) { free(map->buckets); map->buckets = NULL; }
}

static inline void safe_dispose_map(void* body) {
    SAFEMap* m = (SAFEMap*)body;
    const uint8_t meta = safe_header(body)->meta;
    const int counted = safe_kind_is_heap(meta & 0xF);
    for (SAFEMapEntry* e = m->head; e; e = e->order_next) {
        safe_release(safe_map_key_block(e));
        if (counted) safe_release(e->value.ptr_val);
    }
    safe_map_free(m);
}


static inline void safe_dispose_set(void* body) {
    SAFESet* s = (SAFESet*)body;
    const uint8_t meta = safe_header(body)->meta;
    if (safe_kind_is_heap(meta)) {
        for (int64_t i = 0; i < s->length; i++) {
            safe_release(s->data[i].ptr_val);
        }
    }
    if (s->data) { free(s->data); s->data = NULL; }
}

/* Which elements of a tuple in a block of its own are counted blocks. */
static inline uint64_t safe_tuple_counted(const SAFETuple* tuple) {
#if SAFE_MAX_TUPLE_SIZE > 16
    return tuple->counted;
#else
    return safe_header((void*)tuple)->meta;
#endif
}

static inline void safe_dispose_tuple(void* body) {
    SAFETuple* t = (SAFETuple*)body;
    int i = 0;
    for (uint64_t counted = safe_tuple_counted(t); counted; counted >>= 1, i++) {
        if (counted & 1) safe_release(t->elements[i].ptr_val);
    }
}

/* Release the counted captures, whose number is in header.meta, and the block that holds them. */
static inline void safe_dispose_closure(void* body) {
    SAFEClosure* c = (SAFEClosure*)body;
    if (c->context) {
        void** slots = (void**)c->context;
        for (int i = 0; i < safe_header(body)->meta; i++) safe_release(slots[i]);
        safe_release(c->context);
        c->context = NULL;
    }
}

/* Per-recursive-enum dispose registry. Each recursive enum type emits
 * one dispose function (generated by CEnumGenerator) that switches on
 * the tag and releases the heap fields of the active variant. The type
 * id returned from safe_register_enum() is stashed in header.meta
 * at allocation time so safe_dispose_enum can dispatch back here.
 *
 * WASM handles enums differently (bitmap walk via body layout) so
 * this registry is native-only. */
/* A per-enum-type child visitor: applies `visit` to each heap-refcounted
 * payload slot of the active variant. The dispose path passes safe_release;
 * the cycle collector passes its own trial-decrement / scan callbacks. */
typedef void (*safe_visit_fn)(void* body, void (*visit)(void*));

/* The id has the 16 bits of header.meta, and 0 is reserved for "not registered". */
#define SAFE_MAX_ENUM_TYPES 65535
static safe_visit_fn safe_enum_dispatch[SAFE_MAX_ENUM_TYPES];
static int safe_enum_type_count = 0;

/* Register a recursive enum's child visitor. Returns the 1-based id the
 * caller should stamp into header.meta at each variant allocation. */
static inline int safe_register_enum(safe_visit_fn fn) {
    if (safe_enum_type_count >= SAFE_MAX_ENUM_TYPES) safe_fail("Too many types");
    int id = ++safe_enum_type_count;  /* 1-based */
    safe_enum_dispatch[id - 1] = fn;
    return id;
}

/* Apply `visit` to each heap child of an enum body. */
static inline void safe_visit_enum(void* body, void (*visit)(void*)) {
    const int id = safe_header(body)->meta;
    if (id == 0 || id > safe_enum_type_count) return;
    safe_enum_dispatch[id - 1](body, visit);
}

static inline void safe_dispose_enum(void* body) {
    safe_visit_enum(body, safe_release);
}

/* String dispose — heap strings store the payload
 * inline. Nothing to release; freeing the block via the free list is
 * handled by safe_release. */
static inline void safe_dispose_string(void* body) { (void)body; }

/* Dispatch table indexed by SAFE_KIND_*. Unhandled kinds are no-ops. */
static inline void safe_dispose(void* body) {
    if (!body) return;
    const uint8_t kind = safe_header(body)->kind;
    switch (kind) {
        case SAFE_KIND_LIST:    safe_dispose_list(body); break;
        case SAFE_KIND_MAP:     safe_dispose_map(body); break;
        case SAFE_KIND_SET:     safe_dispose_set(body); break;
        case SAFE_KIND_TUPLE:   safe_dispose_tuple(body); break;
        case SAFE_KIND_CLOSURE: safe_dispose_closure(body); break;
        case SAFE_KIND_OBJECT:
        case SAFE_KIND_ENUM:    safe_dispose_enum(body); break;
        case SAFE_KIND_STRING:  safe_dispose_string(body); break;
        default: break;
    }
}

/* ===== Cycle collector (Bacon-Rajan synchronous trial deletion) =====
 * Reference counting alone leaks cycles (a.next=b; b.next=a). This collector
 * reclaims them. It composes with refcounting: safe_release buffers a dropped
 * container as a "possible root" (purple); when the buffer fills (or at
 * shutdown) safe_collect_cycles runs the trial-deletion passes. Native only —
 * WASM has its own runtime. */

/* Kinds that can hold references to other heap objects (and so participate in
 * cycles). Scalars/strings/bytes never do. */
static inline int safe_kind_has_children(uint8_t kind) {
    switch (kind) {
        case SAFE_KIND_LIST:
        case SAFE_KIND_MAP:
        case SAFE_KIND_SET:
        case SAFE_KIND_TUPLE:
        case SAFE_KIND_OBJECT:
        case SAFE_KIND_ENUM:
        case SAFE_KIND_CLOSURE:
            return 1;
        default:
            return 0;
    }
}

/* Can a block be a part of a cycle? A collection of strings, bytes or numbers cannot. */
static inline int safe_cyclic(SAFEHeader* header) {
    switch (header->kind) {
        case SAFE_KIND_LIST:
        case SAFE_KIND_SET: return safe_kind_has_children((uint8_t)header->meta);
        case SAFE_KIND_MAP: return safe_kind_has_children(header->meta & 0xF);
        default: return safe_kind_has_children(header->kind);
    }
}

/* Apply `visit` to every heap child reference of `body` (no buffer freeing).
 * Mirrors the per-kind walks in safe_dispose_* but with a caller-supplied
 * callback so the collector can trial-decrement / scan / collect. */
static inline void safe_children(void* body, void (*visit)(void*)) {
    if (!body) return;
    SAFEHeader* hdr = safe_header(body);
    switch (hdr->kind) {
        case SAFE_KIND_LIST: {
            SAFEList* l = (SAFEList*)body;
            if (safe_kind_is_heap((uint8_t)hdr->meta)) {
                void** slots = (void**)l->data;
                for (int64_t i = 0; i < l->length; i++) visit(slots[i]);
            }
            break;
        }
        case SAFE_KIND_MAP: {
            SAFEMap* m = (SAFEMap*)body;
            if (safe_kind_is_heap((uint8_t)(hdr->meta & 0xF))) {
                for (SAFEMapEntry* e = m->head; e; e = e->order_next) visit(e->value.ptr_val);
            }
            break;
        }
        case SAFE_KIND_SET: {
            SAFESet* s = (SAFESet*)body;
            if (safe_kind_is_heap((uint8_t)hdr->meta)) {
                for (int64_t i = 0; i < s->length; i++) visit(s->data[i].ptr_val);
            }
            break;
        }
        case SAFE_KIND_TUPLE: {
            SAFETuple* t = (SAFETuple*)body;
            int i = 0;
            for (uint64_t counted = safe_tuple_counted(t); counted; counted >>= 1, i++) {
                if (counted & 1) visit(t->elements[i].ptr_val);
            }
            break;
        }
        case SAFE_KIND_CLOSURE: {
            SAFEClosure* c = (SAFEClosure*)body;
            if (c->context) {
                void** slots = (void**)c->context;
                for (int i = 0; i < hdr->meta; i++) visit(slots[i]);
                visit(c->context);
            }
            break;
        }
        case SAFE_KIND_OBJECT:
        case SAFE_KIND_ENUM:
            safe_visit_enum(body, visit);
            break;
        default:
            break;
    }
}

/* Free a collected block's malloc'd side buffer (NOT its children — the
 * collector frees the whole white cycle by recursion, without refcounting). */
static inline void safe_free_buffers(void* body) {
    SAFEHeader* hdr = safe_header(body);
    switch (hdr->kind) {
        case SAFE_KIND_LIST: { SAFEList* l = (SAFEList*)body; if (l->data) { free(l->data); l->data = NULL; } break; }
        case SAFE_KIND_MAP: {
            /* safe_children does not visit keys, so they still have the reference of the map. */
            SAFEMap* map = (SAFEMap*)body;
            for (SAFEMapEntry* e = map->head; e; e = e->order_next) safe_release(safe_map_key_block(e));
            safe_map_free(map);
            break;
        }
        case SAFE_KIND_SET:  { SAFESet* s = (SAFESet*)body; if (s->data) { free(s->data); s->data = NULL; } break; }
        default: break;
    }
}

#include "safe_collector.h"

/* ===== Network / process resource limits that cannot be changed ===== */
#define SAFE_EXEC_PIPE              (2 * 1024 * 1024)    /* more than two pipes hold */
#define SAFE_EXEC_GRACE_MS          200     /* for output that a background child still writes */
#define SAFE_SERVER_ACCEPT_POLL_MS  1000

/* Monotonic milliseconds for deadline math (independent of wall-clock changes). */
static inline long safe_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

/* True when a header name/value carries no CR/LF/NUL, so it is safe to emit on a header line. */
static inline int safe_header_clean(const char* s) {
    for (; s && *s; s++) {
        if (*s == '\r' || *s == '\n') return 0;
    }
    return 1;
}

/* ===== Process execution (system:exec) ===== */

typedef struct {
    int ok;
    int64_t status;
    char* out;
    char* err;
    char* error;
} SafeExecResult;

typedef struct {
    int file;
    char* data;
    size_t length;
    size_t capacity;
} SafeStream;

/* Read what is available. False if the output of the command is too long. */
static inline bool safe_stream_read(SafeStream* stream) {
    char chunk[4096];
    const ssize_t count = read(stream->file, chunk, sizeof(chunk));
    if (count < 0 && errno == EINTR) return true;
    if (count <= 0) {
        close(stream->file);
        stream->file = -1;
        return true;
    }
    if (stream->length + (size_t)count > (size_t)safe_policy.limits.execOutput) return false;
    if (stream->length + (size_t)count + 1 > stream->capacity) {
        stream->capacity = (stream->length + (size_t)count + 1) * 2;
        char* data = (char*)realloc(stream->data, stream->capacity);
        if (!data) return false;
        stream->data = data;
    }
    memcpy(stream->data + stream->length, chunk, (size_t)count);
    stream->length += (size_t)count;
    stream->data[stream->length] = '\0';
    return true;
}

/* Collect the output until the command `pid` ends and its output is read. A background child may keep a
 * stream open after that, so the end of the command counts, not the end of the streams. Returns NULL, or
 * the reason for which the command and its children were stopped. */
static inline const char* safe_exec_wait(pid_t pid, SafeStream streams[2], int* status) {
    const long deadline = safe_now_ms() + safe_policy.limits.execTimeout * 1000L;
    const char* error = NULL;
    long grace = 0;
    size_t limit = SIZE_MAX;
    bool ended = false;
    *status = 0;
    while (!error) {
        if (!ended) {
            const pid_t result = waitpid(pid, status, WNOHANG);
            ended = result == pid || (result < 0 && errno == ECHILD);
            if (ended) {
                grace = safe_now_ms() + SAFE_EXEC_GRACE_MS;
                /* What the command wrote itself is in the pipes now, and they hold less than this. */
                limit = streams[0].length + streams[1].length + SAFE_EXEC_PIPE;
            }
        }
        const bool open = streams[0].file >= 0 || streams[1].file >= 0;
        if (ended && (!open || streams[0].length + streams[1].length > limit)) return NULL;
        const long now = safe_now_ms();
        if (now >= deadline) {
            if (ended) return NULL;
            error = "timeout";
            break;
        }
        /* poll cannot wait for the end of a process, so look again after a short time. */
        long pause = ended ? grace - now : open ? 20 : 5;
        if (pause < 0) pause = 0;
        if (pause > deadline - now) pause = deadline - now;
        struct pollfd polled[2] = {
            {.fd = streams[0].file, .events = POLLIN}, {.fd = streams[1].file, .events = POLLIN}};
        const int ready = poll(polled, 2, (int)pause);
        if (ready == 0 && ended && safe_now_ms() >= grace) return NULL;
        for (int i = 0; ready > 0 && i < 2; i++) {
            if (polled[i].revents && !safe_stream_read(&streams[i])) error = "output";
        }
    }
    kill(-pid, SIGKILL);
    if (!ended) {
        kill(pid, SIGKILL);
        waitpid(pid, status, 0);
    }
    return error;
}

static inline char* safe_exec_error(const char* format, ...) {
    char message[512];
    va_list arguments;
    va_start(arguments, format);
    vsnprintf(message, sizeof(message), format, arguments);
    va_end(arguments);
    return safe_string_new(message);
}

static inline SafeExecResult safe_sys_exec(SAFEList* command) {
    SafeExecResult res = {0, 0, NULL, NULL, NULL};
    int64_t argc = safe_list_len(command);
    if (argc <= 0) { res.error = SAFE_TEXT("Empty command"); return res; }
    const char* name = safe_list_get_str(command, 0);
    if (!safe_check_exec(name)) { res.error = safe_exec_error("command not allowed: %s", name); return res; }
    for (int64_t i = 0; i < argc; i++) {
        if (safe_string_whole(safe_list_get_str(command, i))) continue;
        res.error = SAFE_TEXT("Cannot run command: invalid null character in command");
        return res;
    }
    char** argv = (char**)malloc(sizeof(char*) * (size_t)(argc + 1));
    if (!argv) { res.error = SAFE_TEXT("out of memory"); return res; }
    for (int64_t i = 0; i < argc; i++) argv[i] = safe_list_get_str(command, i);
    argv[argc] = NULL;
    /* Output, errors, and the reason if the command cannot start. exec closes the last one. */
    int pipes[3][2];
    for (int i = 0; i < 3; i++) {
        if (pipe(pipes[i]) == 0) continue;
        while (i-- > 0) { close(pipes[i][0]); close(pipes[i][1]); }
        free(argv);
        res.error = SAFE_TEXT("pipe failed");
        return res;
    }
    pid_t pid = fork();
    if (pid == 0) {
        setpgid(0, 0); /* A group of its own, so that a timeout also stops its children. */
        const int empty = open("/dev/null", O_RDONLY);
        dup2(empty, STDIN_FILENO);
        dup2(pipes[0][1], STDOUT_FILENO);
        dup2(pipes[1][1], STDERR_FILENO);
        if (empty > STDERR_FILENO) close(empty);
        for (int i = 0; i < 2; i++) { close(pipes[i][0]); close(pipes[i][1]); }
        close(pipes[2][0]);
        fcntl(pipes[2][1], F_SETFD, FD_CLOEXEC);
        signal(SIGPIPE, SIG_DFL); /* A server ignores it, and the command would inherit that. */
        execvp(argv[0], argv);
        const int reason = errno;
        if (write(pipes[2][1], &reason, sizeof(reason)) < 0) _exit(126);
        _exit(127);
    }
    for (int i = 0; i < 3; i++) close(pipes[i][1]);
    int reason = 0;
    if (pid > 0) {
        setpgid(pid, pid); /* Also here: whichever of the two runs first. */
        while (read(pipes[2][0], &reason, sizeof(reason)) < 0 && errno == EINTR) {}
    }
    close(pipes[2][0]);
    SafeStream streams[2] = {{.file = pipes[0][0]}, {.file = pipes[1][0]}};
    if (pid < 0) {
        res.error = SAFE_TEXT("fork failed");
    } else if (reason) {
        waitpid(pid, NULL, 0);
        res.error = safe_exec_error("Cannot run command: Cannot run program \"%s\": error=%d, %s",
                                    name, reason, strerror(reason));
    } else {
        int status = 0;
        const char* error = safe_exec_wait(pid, streams, &status);
        if (!error) {
            res.ok = 1;
            res.status = WIFSIGNALED(status) ? 128 + WTERMSIG(status) : WEXITSTATUS(status);
            res.out = safe_string_outside(streams[0].data ? streams[0].data : "", streams[0].length);
            res.err = safe_string_outside(streams[1].data ? streams[1].data : "", streams[1].length);
        } else if (strcmp(error, "timeout") == 0) {
            res.error = safe_exec_error("command timed out after %ds", safe_policy.limits.execTimeout);
        } else {
            res.error = safe_exec_error("command output exceeds %d bytes", safe_policy.limits.execOutput);
        }
    }
    for (int i = 0; i < 2; i++) {
        if (streams[i].file >= 0) close(streams[i].file);
        free(streams[i].data);
    }
    free(argv);
    return res;
}

/* ===== HTTP client (system: http) — libcurl, gated ===== */
#ifdef SAFE_ENABLE_HTTP
#include <curl/curl.h>
#if LIBCURL_VERSION_NUM < 0x073F00
#error "SAFE programs that use the HTTP client need libcurl 7.63 or newer"
#endif

typedef struct {
    int ok;
    int64_t status;
    char* body;
    SAFEMap* headers;
    char* error;
} SafeHttpResult;

struct safe_curl_buf { char* data; size_t len; bool full; };

static size_t safe_curl_write(void* ptr, size_t size, size_t nmemb, void* userdata) {
    size_t total = size * nmemb;
    struct safe_curl_buf* b = (struct safe_curl_buf*)userdata;
    if (b->len + total > (size_t)safe_policy.limits.httpResponse) {
        b->full = true;
        return 0; /* a short count ends the transfer */
    }
    b->data = (char*)safe_xrealloc(b->data, b->len + total + 1);
    memcpy(b->data + b->len, ptr, total);
    b->len += total;
    b->data[b->len] = '\0';
    return total;
}

/* Adds a line of the response to its headers. Names are in lower case, and equal ones share an entry. */
static size_t safe_curl_header(char* buffer, size_t size, size_t nitems, void* userdata) {
    size_t total = size * nitems;
    SAFEMap* headers = (SAFEMap*)userdata;
    char* colon = (char*)memchr(buffer, ':', total);
    if (!colon || (total > 5 && memcmp(buffer, "HTTP/", 5) == 0)) return total;
    size_t nlen = (size_t)(colon - buffer);
    char* start = colon + 1;
    size_t vlen = total - nlen - 1;
    while (vlen > 0 && isspace((unsigned char)*start)) { start++; vlen--; }
    while (vlen > 0 && isspace((unsigned char)start[vlen - 1])) vlen--;
    for (size_t i = 0; i < nlen; i++) buffer[i] = (char)tolower((unsigned char)buffer[i]);
    char* name = safe_string_outside(buffer, nlen);
    char* value = safe_string_outside(start, vlen);
    SAFEMapEntry* known = safe_map_find(headers, name);
    if (known) {
        char* text = safe_string_part(known->value.string_val, (size_t)safe_string_len(known->value.string_val));
        text = safe_string_extend(text, ", ", 2);
        text = safe_string_extend(text, value, (size_t)safe_string_len(value));
        safe_release(value);
        value = text;
    }
    safe_map_put_ptr(headers, name, value, SAFE_KIND_STRING);
    safe_release(name);
    return total;
}

static int safe_http_order(const void* left, const void* right) {
    return strcmp((*(SAFEMapEntry* const*)left)->key.string_key, (*(SAFEMapEntry* const*)right)->key.string_key);
}

/* The same headers in the order of their names. Releases the map. */
static inline SAFEMap* safe_http_sorted(SAFEMap* headers) {
    size_t count = 0;
    for (SAFEMapEntry* e = headers->head; e; e = e->order_next) count++;
    SAFEMapEntry** entries = (SAFEMapEntry**)safe_xmalloc((count + 1) * sizeof(SAFEMapEntry*));
    count = 0;
    for (SAFEMapEntry* e = headers->head; e; e = e->order_next) entries[count++] = e;
    qsort(entries, count, sizeof(SAFEMapEntry*), safe_http_order);
    SAFEMap* result = safe_map_new();
    for (size_t i = 0; i < count; i++) {
        safe_map_put_ptr(result, entries[i]->key.string_key, safe_retain(entries[i]->value.string_val), SAFE_KIND_STRING);
    }
    free(entries);
    safe_release(headers);
    return result;
}

/* True if `text` has only the characters that java.net.URI also accepts. */
static inline bool safe_url_valid(const char* url) {
    if (!safe_string_whole(url) || strpbrk(url, "\"<>\\^`{|}")) return false;
    for (const char* c = url; *c; c++) {
        if (*c <= ' ' || *c > '~') return false;
        if (*c == '%' && !(isxdigit((unsigned char)c[1]) && isxdigit((unsigned char)c[2]))) return false;
    }
    const char* fragment = strchr(url, '#');
    if (fragment && strchr(fragment + 1, '#')) return false;
    /* curl also reads http:///host, which other parsers refuse. */
    const char* authority = strstr(url, "://");
    if (!authority || authority[3] == '/') return false;
    const char* path = authority + 3 + strcspn(authority + 3, "/?#");
    const size_t bracket = strcspn(path, "[]");
    return bracket >= strcspn(path, "?#");
}

/* The parsed URL if the policy permits a request to it, or NULL. curl gets the parsed form, so the host
 * that is checked here is the one it contacts. The caller frees the result. */
static inline CURLU* safe_check_egress(const char* url) {
    if (!safe_url_valid(url)) return NULL;
    CURLU* parsed = curl_url();
    char* scheme = NULL;
    char* host = NULL;
    bool allowed = parsed && curl_url_set(parsed, CURLUPART_URL, url, CURLU_PATH_AS_IS) == CURLUE_OK
        && curl_url_set(parsed, CURLUPART_USER, NULL, 0) == CURLUE_OK
        && curl_url_set(parsed, CURLUPART_PASSWORD, NULL, 0) == CURLUE_OK
        && curl_url_get(parsed, CURLUPART_SCHEME, &scheme, 0) == CURLUE_OK
        && curl_url_get(parsed, CURLUPART_HOST, &host, 0) == CURLUE_OK
        && (strcasecmp(scheme, "http") == 0 || strcasecmp(scheme, "https") == 0);
    if (allowed && safe_policy.net.items) {
        /* An IPv6 address is in brackets in the URL and without them in the list. */
        const size_t length = strlen(host);
        const bool bracket = host[0] == '[';
        const char* name = host + bracket;
        const size_t size = length - 2 * (size_t)bracket;
        allowed = false;
        for (int i = 0; i < safe_policy.net.count; i++)
            if (strlen(safe_policy.net.items[i]) == size && strncasecmp(safe_policy.net.items[i], name, size) == 0)
                allowed = true;
    }
    curl_free(scheme);
    curl_free(host);
    if (allowed) return parsed;
    curl_url_cleanup(parsed);
    return NULL;
}

/* curl asks for a socket when it knows the address that it is about to contact. */
static curl_socket_t safe_curl_open(void* refused, curlsocktype purpose, struct curl_sockaddr* address) {
    (void)purpose;
    if (!safe_policy.net.items && safe_address_refused(&address->addr)) {
        *(bool*)refused = true;
        return CURL_SOCKET_BAD;
    }
    return socket(address->family, address->socktype, address->protocol);
}

static inline bool safe_http_token(const char* text) {
    static const char marks[] = "!#$%&'*+-.^_`|~";
    const int64_t length = safe_string_len(text);
    for (int64_t i = 0; i < length; i++) {
        const unsigned char c = (unsigned char)text[i];
        if (c == 0 || c > '~' || !(isalnum(c) || strchr(marks, c))) return false;
    }
    return length > 0;
}

static inline bool safe_http_header_allowed(const char* name, const char* value) {
    static const char* const reserved[] = {
        "connection", "content-length", "expect", "host", "transfer-encoding", "upgrade"};
    if (!safe_http_token(name)) return false;
    for (size_t i = 0; i < sizeof(reserved) / sizeof(*reserved); i++)
        if (strcasecmp(name, reserved[i]) == 0) return false;
    const int64_t length = safe_string_len(value);
    for (int64_t i = 0; i < length; i++)
        if (value[i] != '\t' && (value[i] < ' ' || value[i] > '~')) return false;
    return true;
}

static inline SafeHttpResult safe_http_problem(const char* reason, const char* subject) {
    char* text = safe_string_part(reason, strlen(reason));
    text = safe_string_extend(text, subject, (size_t)safe_string_len(subject));
    return (SafeHttpResult){0, 0, NULL, NULL, text};
}

/* Sends a request. HttpBuiltins.request in Java sends the same one and describes errors with the same words. */
static inline SafeHttpResult safe_http_request(const char* method, const char* url, SAFEMap* req_headers, const char* body) {
    static const char* const refusal = "host not allowed by egress policy: ";
    CURLU* parsed = safe_check_egress(url);
    if (!parsed) return safe_http_problem(refusal, url);
    const bool allowed = safe_http_token(method) && strcmp(method, "CONNECT") != 0;
    const char* wrong = NULL;
    for (SAFEMapEntry* e = req_headers ? req_headers->head : NULL; e && !wrong; e = e->order_next)
        if (!safe_http_header_allowed(e->key.string_key, e->value.string_val)) wrong = e->key.string_key;
    if (!allowed || wrong) {
        curl_url_cleanup(parsed);
        return allowed ? safe_http_problem("request header not allowed: ", wrong)
            : safe_http_problem("request method not allowed: ", method);
    }
    CURL* curl = curl_easy_init();
    if (!curl) safe_oom();
    bool refused = false;
    struct safe_curl_buf buf = {NULL, 0, false};
    SAFEMap* headers = safe_map_new();
    curl_easy_setopt(curl, CURLOPT_CURLU, parsed);
    curl_easy_setopt(curl, CURLOPT_PATH_AS_IS, 1L);
    curl_easy_setopt(curl, CURLOPT_HTTP_VERSION, (long)CURL_HTTP_VERSION_1_1);
    curl_easy_setopt(curl, CURLOPT_OPENSOCKETFUNCTION, safe_curl_open);
    curl_easy_setopt(curl, CURLOPT_OPENSOCKETDATA, &refused);
    /* No proxy, whatever the environment says: the policy would check the address of the proxy. */
    curl_easy_setopt(curl, CURLOPT_PROXY, "");
    curl_easy_setopt(curl, CURLOPT_WRITEFUNCTION, safe_curl_write);
    curl_easy_setopt(curl, CURLOPT_WRITEDATA, &buf);
    curl_easy_setopt(curl, CURLOPT_HEADERFUNCTION, safe_curl_header);
    curl_easy_setopt(curl, CURLOPT_HEADERDATA, headers);
    /* A redirect is a response like any other. Following one could lead to an internal host. */
    curl_easy_setopt(curl, CURLOPT_FOLLOWLOCATION, 0L);
    curl_easy_setopt(curl, CURLOPT_TIMEOUT, (long)safe_policy.limits.httpTimeout);
    curl_easy_setopt(curl, CURLOPT_CONNECTTIMEOUT, (long)safe_policy.limits.httpTimeout);
    /* safe_curl_write limits the body. CURLOPT_MAXFILESIZE_LARGE would also refuse a length without a body. */
    curl_easy_setopt(curl, CURLOPT_USERAGENT, "SAFE/1.0");
    /* Headers that curl would add. */
    struct curl_slist* list = NULL;
    static const char* const extra[] = {"Accept", "Content-Type", "Expect"};
    for (size_t i = 0; i < sizeof(extra) / sizeof(*extra); i++) {
        bool own = false;
        for (SAFEMapEntry* e = req_headers ? req_headers->head : NULL; e; e = e->order_next)
            if (strcasecmp(e->key.string_key, extra[i]) == 0) own = true;
        char line[32];
        snprintf(line, sizeof(line), "%s:", extra[i]);
        if (!own) list = curl_slist_append(list, line);
    }
    for (SAFEMapEntry* e = req_headers ? req_headers->head : NULL; e; e = e->order_next) {
        /* curl marks a header without a value with a semicolon. */
        const char* value = e->value.string_val + strspn(e->value.string_val, " \t");
        size_t length = strlen(value);
        while (length > 0 && (value[length - 1] == ' ' || value[length - 1] == '\t')) length--;
        const size_t size = strlen(e->key.string_key) + length + 3;
        char* line = (char*)safe_xmalloc(size);
        snprintf(line, size, length ? "%s: %.*s" : "%s;", e->key.string_key, (int)length, value);
        list = curl_slist_append(list, line);
        free(line);
    }
    curl_easy_setopt(curl, CURLOPT_HTTPHEADER, list);
    const int64_t length = body ? safe_string_len(body) : 0;
    if (strcmp(method, "HEAD") == 0) {
        curl_easy_setopt(curl, CURLOPT_NOBODY, 1L);
    } else if (length > 0 || (strcmp(method, "GET") != 0 && strcmp(method, "DELETE") != 0)) {
        curl_easy_setopt(curl, CURLOPT_POSTFIELDSIZE_LARGE, (curl_off_t)length);
        curl_easy_setopt(curl, CURLOPT_POSTFIELDS, body ? body : "");
    }
    curl_easy_setopt(curl, CURLOPT_CUSTOMREQUEST, method);
    const CURLcode code = curl_easy_perform(curl);
    SafeHttpResult result = {0, 0, NULL, NULL, NULL};
    if (code == CURLE_OK) {
        long status = 0;
        curl_easy_getinfo(curl, CURLINFO_RESPONSE_CODE, &status);
        result = (SafeHttpResult){1, status, safe_string_outside(buf.data ? buf.data : "", buf.len),
            safe_http_sorted(headers), NULL};
    } else {
        safe_release(headers);
        if (refused) {
            result = safe_http_problem(refusal, url);
        } else if (buf.full) {
            char text[64];
            const int size = snprintf(text, sizeof(text), "response exceeds %d bytes", safe_policy.limits.httpResponse);
            result.error = safe_string_part(text, (size_t)size);
        } else {
            const char* reason = "request failed: ";
            switch (code) {
                case CURLE_COULDNT_RESOLVE_HOST: reason = "cannot resolve host: "; break;
                case CURLE_COULDNT_CONNECT: reason = "cannot connect: "; break;
                case CURLE_OPERATION_TIMEDOUT: reason = "request timed out: "; break;
                case CURLE_SSL_CONNECT_ERROR: case CURLE_PEER_FAILED_VERIFICATION: case CURLE_SSL_CIPHER:
                case CURLE_SSL_CACERT_BADFILE: case CURLE_SSL_ISSUER_ERROR: reason = "TLS failed: "; break;
                default: break;
            }
            result = safe_http_problem(reason, url);
        }
    }
    free(buf.data);
    curl_slist_free_all(list);
    curl_easy_cleanup(curl);
    curl_url_cleanup(parsed);
    return result;
}
#endif /* SAFE_ENABLE_HTTP */

/* ===== HTTP server (http: serve) — raw sockets; TLS gated via OpenSSL ===== */
#ifdef SAFE_ENABLE_TLS
#include <openssl/ssl.h>
#include <openssl/err.h>
static SSL_CTX* safe_tls_ctx = NULL;
#endif

typedef struct {
    char* method;
    char* path;
    SAFEMap* headers;
    char* body;
    int conn;
    void* ssl;
} SafeHttpReq;

/* Returns 0 when the client has closed the connection, and -1 when it is lost or waits too long. */
static inline ssize_t safe_conn_read(int fd, void* ssl, void* buf, size_t n) {
#ifdef SAFE_ENABLE_TLS
    if (ssl) {
        const int count = SSL_read((SSL*)ssl, buf, (int)n);
        if (count > 0) return count;
        return SSL_get_error((SSL*)ssl, count) == SSL_ERROR_ZERO_RETURN ? 0 : -1;
    }
#endif
    (void)ssl; return read(fd, buf, n);
}

static inline ssize_t safe_conn_write(int fd, void* ssl, const void* buf, size_t n) {
#ifdef SAFE_ENABLE_TLS
    if (ssl) return SSL_write((SSL*)ssl, buf, (int)n);
#endif
    (void)ssl; return write(fd, buf, n);
}

#define SAFE_HTTP_MALFORMED (-2)

/* Read one line without its end. Returns NULL at EOF, or with a problem: 431 for a line longer than the limit,
 * SAFE_HTTP_MALFORMED for a zero byte, or -1 for a lost connection. */
static inline char* safe_http_readline(int fd, void* ssl, int* problem) {
    *problem = 0;
    size_t cap = 128, len = 0;
    char* buf = (char*)malloc(cap);
    if (!buf) { *problem = -1; return NULL; }
    char c;
    ssize_t count;
    while ((count = safe_conn_read(fd, ssl, &c, 1)) == 1) {
        if (c == '\n') {
            if (len > 0 && buf[len-1] == '\r') len--;
            buf[len] = '\0';
            return buf;
        }
        if (c == '\0') { free(buf); *problem = SAFE_HTTP_MALFORMED; return NULL; }
        if (len >= (size_t)safe_policy.limits.serverLine) { free(buf); *problem = 431; return NULL; }
        if (len + 1 >= cap) {
            cap *= 2;
            char* nb = (char*)realloc(buf, cap);
            if (!nb) { free(buf); *problem = -1; return NULL; }
            buf = nb;
        }
        buf[len++] = c;
    }
    if (count < 0) *problem = -1;
    if (len == 0 || count < 0) { free(buf); return NULL; }
    buf[len] = '\0';
    return buf;
}

static inline const char* safe_http_reason(int64_t status) {
    switch (status) {
        case 200: return "OK";
        case 201: return "Created";
        case 204: return "No Content";
        case 301: return "Moved Permanently";
        case 302: return "Found";
        case 400: return "Bad Request";
        case 401: return "Unauthorized";
        case 403: return "Forbidden";
        case 404: return "Not Found";
        case 413: return "Payload Too Large";
        case 431: return "Request Header Fields Too Large";
        case 500: return "Internal Server Error";
        default:  return "Status";
    }
}

/* Close a connection, releasing any TLS state. */
static inline void safe_http_teardown(int conn, void* ssl) {
#ifdef SAFE_ENABLE_TLS
    if (ssl) { SSL_shutdown((SSL*)ssl); SSL_free((SSL*)ssl); }
#endif
    (void)ssl;
    if (conn < 0) return;
    /* Closing with unread input would reset the connection, and the client would lose the answer. */
    char rest[4096];
    for (int i = 0; i < 16 && recv(conn, rest, sizeof(rest), MSG_DONTWAIT) > 0; i++) {}
    close(conn);
}

/* Write a bodyless status response (used for 413/431 rejections). */
static inline void safe_http_write_status(int conn, void* ssl, int status) {
    char buf[160];
    int n = snprintf(buf, sizeof(buf),
                     "HTTP/1.1 %d %s\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                     status, safe_http_reason(status));
    safe_conn_write(conn, ssl, buf, (size_t)n);
}

/* End a request without its handler, with a status unless the connection is lost. */
static inline int safe_http_refuse(int conn, void* ssl, int status) {
    if (status > 0) safe_http_write_status(conn, ssl, status);
    safe_http_teardown(conn, ssl);
    return 0;
}

_Noreturn static inline void safe_http_unbound(int port) {
    safe_fail("http:serve failed: cannot listen on port %d", port);
}

static inline int safe_http_listen(int port, const char* cert, const char* key) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) safe_http_unbound(port);
    int opt = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    /* Loopback by default (SAFE_SERVE_BIND overrides) so a guest server is not exposed by default. */
    addr.sin_addr.s_addr = safe_bind_addr();
    addr.sin_port = htons((uint16_t)port);
    if (bind(fd, (struct sockaddr*)&addr, sizeof(addr)) < 0) { close(fd); safe_http_unbound(port); }
    if (listen(fd, 16) < 0) { close(fd); safe_http_unbound(port); }
    signal(SIGPIPE, SIG_IGN); /* A client that disconnects must not end the program. */
    if (cert && cert[0]) {
#ifdef SAFE_ENABLE_TLS
        SSL_library_init();
        SSL_load_error_strings();
        OpenSSL_add_all_algorithms();
        safe_tls_ctx = SSL_CTX_new(TLS_server_method());
        if (!safe_tls_ctx
            /* Confine cert/key to the fs jail (safe_check_path uses one static buffer, so each
             * result is consumed by its SSL_CTX_* call before the next call overwrites it). */
            || SSL_CTX_use_certificate_file(safe_tls_ctx, safe_check_path(cert), SSL_FILETYPE_PEM) <= 0
            || SSL_CTX_use_PrivateKey_file(safe_tls_ctx, safe_check_path(key), SSL_FILETYPE_PEM) <= 0) {
            close(fd);
            safe_fail("http:serve failed: TLS setup failed");
        }
#else
        (void)key;
        close(fd);
        safe_fail("http:serve failed: TLS setup failed");
#endif
    }
    return fd;
}

/* Release what a request holds. */
static inline void safe_http_drop(SafeHttpReq* request) {
    safe_release(request->method);
    safe_release(request->path);
    safe_release(request->headers);
    safe_release(request->body);
}

static inline int safe_http_parse(SafeHttpReq* out);

/* Accept and parse one request, bounded by the server limits. Return codes:
 *   1  = request parsed, run the handler (out populated)
 *   0  = handled here (4xx written, or dropped, also if it is malformed) — keep serving, counts as a connection
 *  -2  = no connection within the accept poll — re-check the stop predicate, do not count */
static inline int safe_http_accept(int server, SafeHttpReq* out) {
    memset(out, 0, sizeof(*out));
    struct pollfd pfd;
    pfd.fd = server; pfd.events = POLLIN; pfd.revents = 0;
    int pr = poll(&pfd, 1, SAFE_SERVER_ACCEPT_POLL_MS);
    if (pr <= 0) return -2;
    int conn = accept(server, NULL, NULL);
    if (conn < 0) return -2;
    /* per-connection read timeout (slowloris) */
    struct timeval tv;
    tv.tv_sec = safe_policy.limits.serverTimeout; tv.tv_usec = 0;
    setsockopt(conn, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    void* ssl = NULL;
#ifdef SAFE_ENABLE_TLS
    if (safe_tls_ctx) {
        SSL* s = SSL_new(safe_tls_ctx);
        SSL_set_fd(s, conn);
        if (SSL_accept(s) <= 0) { SSL_free(s); close(conn); return 0; } /* handshake failed: drop */
        ssl = s;
    }
#endif
    out->conn = conn;
    out->ssl = ssl;
    out->headers = safe_map_new();
    out->method = SAFE_TEXT("GET");
    out->path = SAFE_TEXT("/");
    out->body = SAFE_TEXT("");
    const int result = safe_http_parse(out);
    if (result != 1) safe_http_drop(out);
    return result;
}

/* The part of safe_http_accept that reads the request. */
static inline char* safe_http_trim(char* text) {
    while (*text > 0 && *text <= ' ') text++;
    size_t length = strlen(text);
    while (length > 0 && text[length - 1] > 0 && text[length - 1] <= ' ') length--;
    text[length] = '\0';
    return text;
}

static inline int safe_http_malformed(int conn, void* ssl) {
    fflush(stdout);
    fputs("http:serve dropped a request: http:serve: malformed request\n", stderr);
    return safe_http_refuse(conn, ssl, -1);
}

static inline int safe_http_parse(SafeHttpReq* out) {
    const int conn = out->conn;
    void* ssl = out->ssl;
    int problem = 0;
    char* line = safe_http_readline(conn, ssl, &problem);
    if (problem == SAFE_HTTP_MALFORMED) return safe_http_malformed(conn, ssl);
    if (problem) return safe_http_refuse(conn, ssl, problem);
    if (!line || !*line) { /* somebody only looked if the port is open */
        free(line);
        return safe_http_refuse(conn, ssl, -1);
    }
    char* sp1 = strchr(line, ' ');
    if (!sp1 || sp1 == line) { free(line); return safe_http_malformed(conn, ssl); }
    *sp1 = '\0';
    char* pstart = sp1 + 1;
    char* sp2 = strchr(pstart, ' ');
    if (sp2) *sp2 = '\0';
    if (*pstart == '\0') { free(line); return safe_http_malformed(conn, ssl); }
    out->method = safe_string_new(line);
    out->path = safe_string_new(pstart);
    free(line);

    long content_length = 0;
    int header_count = 0;
    size_t header_bytes = 0;
    for (;;) {
        line = safe_http_readline(conn, ssl, &problem);
        if (problem == SAFE_HTTP_MALFORMED) return safe_http_malformed(conn, ssl);
        if (problem) return safe_http_refuse(conn, ssl, problem);
        if (!line) break;                       /* EOF before blank line — proceed leniently */
        if (line[0] == '\0') { free(line); break; }
        header_count++;
        header_bytes += strlen(line) + 2;
        if (header_count > safe_policy.limits.serverHeaders || header_bytes > (size_t)safe_policy.limits.serverHeaderSize) {
            free(line);
            return safe_http_refuse(conn, ssl, 431);
        }
        char* colon = strchr(line, ':');
        if (colon) {
            *colon = '\0';
            char* val = safe_http_trim(colon + 1);
            char* key = safe_http_trim(line);
            char* name = safe_string_new(key);
            safe_map_put_ptr(out->headers, name, safe_string_new(val), SAFE_KIND_STRING);
            safe_release(name);
            if (strcasecmp(key, "content-length") == 0) {
                char* end;
                errno = 0;
                content_length = strtol(val, &end, 10);
                if (*end || errno) content_length = 0;
            }
        }
        free(line);
    }
    if (content_length < 0 || content_length > safe_policy.limits.serverBody) {
        return safe_http_refuse(conn, ssl, 413);
    }
    if (content_length > 0) {
        char* body = (char*)malloc((size_t)content_length + 1);
        if (!body) { safe_http_teardown(conn, ssl); return 0; }
        long got = 0;
        while (got < content_length) {
            ssize_t r = safe_conn_read(conn, ssl, body + got, (size_t)(content_length - got));
            if (r < 0) { free(body); return safe_http_refuse(conn, ssl, -1); }
            if (r == 0) break;
            got += r;
        }
        out->body = safe_string_outside(body, (size_t)got);
        free(body);
    }
    return 1;
}

/* Answer a request with the response of the handler. A header that would split the response is an error. */
static inline void safe_http_respond(SafeHttpReq* req, int64_t status, const char* body, SAFEMap* headers) {
    for (SAFEMapEntry* e = headers ? headers->head : NULL; e; e = e->order_next) {
        if (!safe_header_clean(e->key.string_key) || !safe_header_clean(e->value.string_val)) {
            safe_fail_text("http:serve: response header contains control characters: ", e->key.string_key, "%s", "");
        }
    }
    size_t blen = (size_t)safe_string_len(body);
    char head[256];
    int hn = snprintf(head, sizeof(head), "HTTP/1.1 %lld %s\r\n", (long long)status, safe_http_reason(status));
    safe_conn_write(req->conn, req->ssl, head, (size_t)hn);
    if (headers) {
        for (SAFEMapEntry* e = headers->head; e; e = e->order_next) {
            const char* v = e->value.string_val ? e->value.string_val : "";
            size_t need = strlen(e->key.string_key) + strlen(v) + 5;
            char* hbuf = (char*)malloc(need);
            if (!hbuf) continue;
            int n = snprintf(hbuf, need, "%s: %s\r\n", e->key.string_key, v);
            safe_conn_write(req->conn, req->ssl, hbuf, (size_t)n);
            free(hbuf);
        }
    }
    char clbuf[96];
    int cn = snprintf(clbuf, sizeof(clbuf), "Content-Length: %zu\r\nConnection: close\r\n\r\n", blen);
    safe_conn_write(req->conn, req->ssl, clbuf, (size_t)cn);
    if (blen) safe_conn_write(req->conn, req->ssl, body, blen);
    safe_http_teardown(req->conn, req->ssl);
}

/* An error in the handler of a server ends the request, not the server. The code that calls the handler sets a
 * SafeRescue with safe_rescue_start and setjmp, and safe_fail jumps there. What the handler held is not released. */
typedef struct {
    jmp_buf place;
    jmp_buf* outer;
    int depth;
} SafeRescue;

static inline void safe_rescue_start(SafeRescue* rescue) {
    rescue->outer = safe_rescue;
    rescue->depth = __safe_recursion_depth;
    for (SAFEDecreasesStack* s = safe_measures; s; s = s->next) s->mark = s->sp;
    safe_rescue = &rescue->place;
}

static inline void safe_rescue_end(SafeRescue* rescue) { safe_rescue = rescue->outer; }

/* After an error: the calls of the handler are over, so their measures and depth do not count. */
static inline void safe_rescue_answer(SafeRescue* rescue, SafeHttpReq* request) {
    safe_rescue_end(rescue);
    __safe_recursion_depth = rescue->depth;
    for (SAFEDecreasesStack* s = safe_measures; s; s = s->next) s->sp = s->mark;
    safe_http_write_status(request->conn, request->ssl, 500);
    safe_http_teardown(request->conn, request->ssl);
}

static inline void safe_http_close(int server) {
    if (server >= 0) close(server);
#ifdef SAFE_ENABLE_TLS
    if (safe_tls_ctx) { SSL_CTX_free(safe_tls_ctx); safe_tls_ctx = NULL; }
#endif
}

/* ===== Generic values =====
 * A value whose type is a type variable (?T) is a pair: its concrete type and a slot, encoded like
 * a list element (COwnership.pack). A compact list<int> can therefore be read by generic code as it
 * is, once the list knows its element type. A list, set or map that holds values of different types
 * has the element type safe_type_any, and each slot points to a block with a SAFEGeneric.
 *
 * Collections in generic code always know their element type, unless they are empty. */

typedef enum {
    SAFE_TYPE_VOID, SAFE_TYPE_INT, SAFE_TYPE_UINT, SAFE_TYPE_FLOAT, SAFE_TYPE_STRING,
    SAFE_TYPE_BOOLEAN, SAFE_TYPE_BYTES, SAFE_TYPE_LIST, SAFE_TYPE_MAP, SAFE_TYPE_SET,
    SAFE_TYPE_TUPLE, SAFE_TYPE_OBJECT, SAFE_TYPE_ENUM, SAFE_TYPE_FUNCTION, SAFE_TYPE_ANY
} SAFETypeTag;

struct SAFEType {
    SAFETypeTag tag;
    uint8_t kind;            /* SAFE_KIND_* of the counted block in the slot, 0 if there is none */
    bool open;               /* contains a type variable */
    const char* name;
    const SAFEType* element; /* of a list or set, and the value type of a map */
    const SAFEType* key;
    const SAFEType* const* fields;      /* of a tuple */
    int count;
    char* (*text)(void* slot);          /* of a struct or enum */
    bool (*equals)(void* left, void* right);
};

typedef struct {
    const SAFEType* type;
    void* slot;
} SAFEGeneric;

/* For the short paths that nearly every value takes. The rest is in a function of its own. */
#define SAFE_FAST static inline __attribute__((always_inline))

static const SAFEType safe_type_void = {.tag = SAFE_TYPE_VOID, .name = "void"};
static const SAFEType safe_type_int = {.tag = SAFE_TYPE_INT, .name = "int"};
static const SAFEType safe_type_uint = {.tag = SAFE_TYPE_UINT, .name = "uint"};
static const SAFEType safe_type_float = {.tag = SAFE_TYPE_FLOAT, .name = "float"};
static const SAFEType safe_type_string = {.tag = SAFE_TYPE_STRING, .kind = SAFE_KIND_STRING, .name = "string"};
static const SAFEType safe_type_boolean = {.tag = SAFE_TYPE_BOOLEAN, .name = "boolean"};
static const SAFEType safe_type_bytes = {.tag = SAFE_TYPE_BYTES, .kind = SAFE_KIND_BYTES, .name = "bytes"};
static const SAFEType safe_type_any = {.tag = SAFE_TYPE_ANY, .kind = SAFE_KIND_OBJECT, .open = true, .name = "?"};

static char* safe_generic_text(SAFEGeneric value);
static bool safe_generic_equals(SAFEGeneric left, SAFEGeneric right);
static void* safe_generic_rebuild(SAFEGeneric value, const SAFEType* want);

static void safe_generic_fail(const char* message) {
    safe_fail("%s", message);
}

static void safe_generic_mismatch(const SAFEType* want, const SAFEType* have) {
    safe_fail("Expected %s but got %s", want->name, have ? have->name : "void");
}

static inline SAFEGeneric safe_generic_of(const SAFEType* type, void* slot) {
    return (SAFEGeneric){type, slot};
}

static inline SAFEGeneric safe_generic_void(void) {
    return (SAFEGeneric){&safe_type_void, NULL};
}

/* The counted block that a generic value refers to, or NULL. */
SAFE_FAST void* safe_generic_block(SAFEGeneric value) {
    return value.type && value.type->kind ? value.slot : NULL;
}

SAFE_FAST SAFEGeneric safe_generic_retain(SAFEGeneric value) {
    void* block = safe_generic_block(value);
    if (block) safe_retain(block);
    return value;
}

SAFE_FAST void safe_generic_release(SAFEGeneric value) {
    void* block = safe_generic_block(value);
    if (block) safe_release(block);
}

/* Turn an owned value into an owned slot of type `want`, or stop if its type does not match. */
SAFE_FAST void* safe_generic_convert(SAFEGeneric value, const SAFEType* want) {
    return value.type == want && !want->open ? value.slot : safe_generic_rebuild(value, want);
}

static void safe_generic_visit(void* body, void (*visit)(void*)) {
    visit(safe_generic_block(*(SAFEGeneric*)body));
}

static int safe_generic_id = 0;
__attribute__((constructor)) static void safe_generic_register(void) {
    safe_generic_id = safe_register_enum(safe_generic_visit);
}

/* A block that holds a generic value, taking over the caller's reference. */
static inline void* safe_generic_box(SAFEGeneric value) {
    SAFEGeneric* box = (SAFEGeneric*)safe_alloc(sizeof(SAFEGeneric), SAFE_KIND_OBJECT, 0);
    safe_header(box)->meta = (uint16_t)safe_generic_id;
    *box = value;
    return box;
}

/* The value in a slot of a collection with elements of `type`. Borrowed. */
SAFE_FAST SAFEGeneric safe_generic_at(const SAFEType* type, void* slot) {
    if (!type) return safe_generic_void();
    return type->tag == SAFE_TYPE_ANY ? *(SAFEGeneric*)slot : (SAFEGeneric){type, slot};
}

static inline const char* safe_type_label(const SAFEType* type) {
    static const char* const labels[] = {"VOID", "INT", "UINT", "FLOAT", "STRING", "BOOLEAN", "BYTES",
        "LIST", "MAP", "SET", "TUPLE", "OBJECT", "ENUM", "FUNCTION", "VOID"};
    return labels[type ? type->tag : SAFE_TYPE_VOID];
}

static inline char* safe_generic_typeof(SAFEGeneric value) {
    char* text = safe_string_new(safe_type_label(value.type));
    for (char* letter = text; *letter; letter++) *letter = (char)(*letter | 32);
    return text;
}

/* The slot of a borrowed value of type `want`, which must be a scalar, string, struct or enum. */
static inline void* safe_generic_expect(SAFEGeneric value, const SAFEType* want) {
    if (value.type != want) safe_generic_mismatch(want, value.type);
    return value.slot;
}

/* ----- Reading collections ----- */

/* A boolean fills one byte of its slot. */
static inline SAFEGeneric safe_generic_load(const SAFEType* type, SAFEValue slot) {
    return safe_generic_at(type,
        type && type->tag == SAFE_TYPE_BOOLEAN ? (void*)(int64_t)slot.bool_val : slot.ptr_val);
}

SAFE_FAST SAFEGeneric safe_list_get(SAFEList* list, int64_t index) {
    void* slot = *safe_list_slot(list, index);
    return safe_generic_at(list->element, slot);
}

static inline SAFEGeneric safe_set_get(SAFESet* set, int64_t index) {
    return safe_generic_load(set->element, set->data[index]);
}

/* The tag of the number or boolean `type` in a map whose keys have different types. */
static inline int safe_map_key_tag(const SAFEType* type) {
    return type->tag == SAFE_TYPE_UINT ? 5 : type->tag == SAFE_TYPE_BOOLEAN ? 2 : 1;
}

static inline bool safe_map_mixed(SAFEMap* map) {
    return map->key && map->key->tag == SAFE_TYPE_ANY;
}

static inline SAFEGeneric safe_map_key(SAFEMap* map, SAFEMapEntry* entry) {
    switch (entry->key_tag) {
        case 0: return safe_generic_of(&safe_type_string, entry->key.string_key);
        case 2: return safe_generic_of(&safe_type_boolean, (void*)entry->key.int_key);
        case 5: return safe_generic_of(&safe_type_uint, (void*)entry->key.int_key);
        case 3: return safe_generic_of(&safe_type_float, safe_float_slot(entry->key.float_key));
        case 4: return *(SAFEGeneric*)entry->key.block_key;
        default:
            return safe_generic_of(
                map->key && (map->key->tag == SAFE_TYPE_UINT || map->key->tag == SAFE_TYPE_BOOLEAN)
                    ? map->key : &safe_type_int,
                (void*)entry->key.int_key);
    }
}

static inline SAFEGeneric safe_map_value(SAFEMap* map, SAFEMapEntry* entry) {
    if (!entry) return safe_generic_void();
    void* slot = map->element && map->element->tag == SAFE_TYPE_BOOLEAN
        ? (void*)(int64_t)entry->value.bool_val : entry->value.ptr_val;
    return safe_generic_at(map->element, slot);
}

/* Equal values have the same words in their text, but not always in the same order or with the same
 * sign: a set in an enum can have another order, and 0.0 equals -0.0. */
static uint64_t safe_generic_hash(SAFEGeneric value) {
    char* text = safe_generic_text(value);
    uint64_t sum = 0, word = 0;
    for (const char* c = text; ; c++) {
        const bool part = isalnum((unsigned char)*c) || (unsigned char)*c >= 0x80 || *c == '.';
        if (part) word = (word ^ (unsigned char)*c) * 1099511628211ULL + 1;
        else if (word) { sum += word ^ (word >> 29); word = 0; }
        if (c == text + safe_string_len(text)) break;
    }
    safe_release(text);
    return sum;
}

static uint64_t safe_map_hash_block(void* key, int64_t capacity) {
    return safe_generic_hash(*(SAFEGeneric*)key) % (uint64_t)capacity;
}

static SAFEMapEntry* safe_map_find_block(SAFEMap* map, SAFEGeneric key) {
    if (map->length == 0) return NULL;
    SAFEMapEntry* entry = map->buckets[safe_generic_hash(key) % (uint64_t)map->capacity];
    while (entry && !(entry->key_tag == 4 && safe_generic_equals(safe_map_key(map, entry), key))) {
        entry = entry->next;
    }
    return entry;
}

static inline SAFEMapEntry* safe_map_entry(SAFEMap* map, SAFEGeneric key) {
    if (!map) return NULL;
    SAFEMapEntry* entry = NULL;
    switch (key.type ? key.type->tag : SAFE_TYPE_VOID) {
        case SAFE_TYPE_STRING: entry = safe_map_find(map, (char*)key.slot); break;
        case SAFE_TYPE_FLOAT: entry = safe_map_find_fkey(map, safe_slot_float(key.slot)); break;
        case SAFE_TYPE_INT: case SAFE_TYPE_UINT: case SAFE_TYPE_BOOLEAN:
            entry = safe_map_find_tagged(map, (int64_t)key.slot, safe_map_mixed(map) ? safe_map_key_tag(key.type) : 1);
            break;
        case SAFE_TYPE_BYTES: case SAFE_TYPE_ENUM: return safe_map_find_block(map, key);
        default: return NULL;
    }
    return entry && safe_generic_equals(safe_map_key(map, entry), key) ? entry : NULL;
}

static inline SAFEGeneric safe_map_get(SAFEMap* map, SAFEGeneric key) {
    SAFEMapEntry* entry = safe_map_entry(map, key);
    if (!entry) safe_generic_fail("Key not found in map");
    return safe_map_value(map, entry);
}

/* ----- Writing collections: the caller owns the collection alone and hands over the value ----- */

/* Let a list hold elements of different types. */
static void safe_list_mix(SAFEList* list) {
    void** slots = (void**)list->data;
    for (int64_t i = 0; i < list->length; i++) {
        SAFEGeneric value = safe_generic_of(list->element, slots[i]);
        /* An uncounted element is not released by the list, so the new block needs a reference. */
        if (!safe_kind_is_heap((uint8_t)safe_header(list)->meta)) safe_generic_retain(value);
        slots[i] = safe_generic_box(value);
    }
    list->element = &safe_type_any;
    safe_header(list)->meta = SAFE_KIND_OBJECT;
}

/* The slot for `value` in `list`, which changes to mixed elements if necessary. */
static inline void* safe_list_accept(SAFEList* list, SAFEGeneric value) {
    if (list->length == 0) {
        list->element = value.type;
        safe_header(list)->meta = value.type->kind;
        return value.slot;
    }
    if (list->element == value.type) return value.slot;
    if (list->element != &safe_type_any) safe_list_mix(list);
    return safe_generic_box(value);
}

static SAFEList* safe_list_grow(SAFEList* list, SAFEGeneric value) {
    SAFEList* result = list ? (SAFEList*)safe_own(list) : safe_list_new();
    void* slot = safe_list_accept(result, value);
    safe_list_push(result, slot);
    return result;
}

SAFE_FAST SAFEList* safe_list_add(SAFEList* list, SAFEGeneric value) {
    if (list && list->element == value.type && list->length > 0 && list->length < list->capacity
            && list->length < safe_policy.limits.list && safe_rc_count(safe_header(list)) == 1) {
        ((void**)list->data)[list->length++] = value.slot;
        return list;
    }
    return safe_list_grow(list, value);
}

static inline void safe_list_put(SAFEList* list, int64_t index, SAFEGeneric value) {
    safe_list_slot(list, index);
    void* slot = safe_list_accept(list, value);
    safe_list_store(list, index, slot);
}

/* Set the types of a map before `value` is stored, and return the slot for it. */
static inline void* safe_map_accept(SAFEMap* map, SAFEGeneric key, SAFEGeneric value) {
    const uint16_t keys = safe_header(map)->meta & 0xF0;
    if (map->length == 0) {
        map->key = key.type;
        map->element = value.type;
        safe_header(map)->meta = (uint16_t)(keys | value.type->kind);
        return value.slot;
    }
    if (map->key != key.type && !safe_map_mixed(map)) {
        const int tag = map->key ? safe_map_key_tag(map->key) : 1;
        for (SAFEMapEntry* e = map->head; e; e = e->order_next) if (e->key_tag == 1) e->key_tag = tag;
        map->key = &safe_type_any;
    }
    if (map->element == value.type) return value.slot;
    if (map->element != &safe_type_any) {
        const bool counted = safe_kind_is_heap(safe_header(map)->meta & 0xF);
        for (SAFEMapEntry* e = map->head; e; e = e->order_next) {
            SAFEGeneric old = safe_map_value(map, e);
            if (!counted) safe_generic_retain(old);
            e->value.ptr_val = safe_generic_box(old);
        }
        map->element = &safe_type_any;
        safe_header(map)->meta = (uint16_t)(keys | SAFE_KIND_OBJECT);
    }
    return safe_generic_box(value);
}

static void safe_map_put_block(SAFEMap* map, SAFEGeneric key, void* value, uint8_t kind) {
    SAFEMapEntry* entry = safe_map_find_block(map, key);
    if (entry) { safe_map_replace(map, entry, value); return; }
    safe_map_adopt(map, kind);
    entry = (SAFEMapEntry*)safe_xcalloc(1, sizeof(SAFEMapEntry));
    entry->key_tag = 4;
    entry->key.block_key = safe_generic_box(safe_generic_retain(key));
    entry->tag = 4;
    entry->value.ptr_val = value;
    safe_map_insert(map, entry);
}

/* The caller hands over the key too. */
static inline void safe_map_put(SAFEMap* map, SAFEGeneric key, SAFEGeneric value) {
    void* slot = safe_map_accept(map, key, value);
    const uint8_t kind = (uint8_t)(safe_header(map)->meta & 0xF);
    switch (key.type->tag) {
        case SAFE_TYPE_STRING: safe_map_put_ptr(map, (char*)key.slot, slot, kind); break;
        case SAFE_TYPE_FLOAT: safe_map_fkey_put_ptr(map, safe_slot_float(key.slot), slot, kind); break;
        case SAFE_TYPE_INT: case SAFE_TYPE_UINT: case SAFE_TYPE_BOOLEAN:
            safe_map_put_tagged(map, (int64_t)key.slot, safe_map_mixed(map) ? safe_map_key_tag(key.type) : 1, slot, kind);
            break;
        case SAFE_TYPE_BYTES: case SAFE_TYPE_ENUM: safe_map_put_block(map, key, slot, kind); break;
        default: safe_generic_fail("Map keys must be numbers, booleans or strings");
    }
    safe_generic_release(key);
}

/* The collection inside slot `slot` of a collection with elements of `*type`, ready to write to. On
 * return `*type` is the type of that inner collection. */
static inline void* safe_generic_own(const SAFEType** type, void** slot, bool counted) {
    if (*type && (*type)->tag == SAFE_TYPE_ANY) {
        SAFEGeneric* box = (SAFEGeneric*)*slot;
        if (safe_rc_count(safe_header(box)) > 1) {
            SAFEGeneric* copy = (SAFEGeneric*)safe_generic_box(safe_generic_retain(*box));
            safe_release(box);
            *slot = box = copy;
        }
        box->slot = safe_own(box->slot);
        *type = box->type;
        return box->slot;
    }
    *slot = counted ? safe_own(*slot) : safe_copy(*slot);
    return *slot;
}

static inline void* safe_generic_describe(void* body, const SAFEType* type) {
    if (!body || !type) return body;
    if (type->tag == SAFE_TYPE_LIST) {
        SAFEList* list = (SAFEList*)body;
        if (!list->element && list->length) list->element = type->element;
    } else if (type->tag == SAFE_TYPE_SET) {
        SAFESet* set = (SAFESet*)body;
        if (!set->element && set->length) set->element = type->element;
    } else if (type->tag == SAFE_TYPE_MAP) {
        SAFEMap* map = (SAFEMap*)body;
        if (!map->element && map->length) { map->key = type->key; map->element = type->element; }
    }
    return body;
}

static inline void* safe_list_inner(SAFEList* list, int64_t index) {
    const SAFEType* type = list->element;
    void* body = safe_generic_own(&type, safe_list_slot(list, index), safe_kind_is_heap(safe_header(list)->meta));
    return safe_generic_describe(body, type);
}

static inline void* safe_map_inner(SAFEMap* map, SAFEGeneric key) {
    SAFEMapEntry* entry = safe_map_entry(map, key);
    if (!entry) safe_generic_fail("Key not found in map");
    const SAFEType* type = map->element;
    void* body = safe_generic_own(&type, &entry->value.ptr_val, safe_kind_is_heap(safe_header(map)->meta & 0xF));
    return safe_generic_describe(body, type);
}

static inline bool safe_set_has(SAFESet* set, SAFEGeneric value) {
    for (int64_t i = 0; set && i < set->length; i++) {
        if (safe_generic_equals(safe_set_get(set, i), value)) return true;
    }
    return false;
}

/* The runtime tag that the functions for sets with a known type use. */
static inline int safe_set_tag(const SAFEType* type) {
    switch (type->tag) {
        case SAFE_TYPE_FLOAT: return 1;
        case SAFE_TYPE_STRING: return 2;
        case SAFE_TYPE_BOOLEAN: return 3;
        default: return 0;
    }
}

/* Add a value that is not in the set, which nothing else uses, taking over the reference. */
static void safe_set_push(SAFESet* set, SAFEGeneric value) {
    void* slot = value.slot;
    if (set->length == 0) {
        set->element = value.type;
        set->tag = safe_set_tag(value.type);
        safe_header(set)->meta = value.type->kind;
    } else if (set->element != value.type) {
        if (set->element != &safe_type_any) {
            const bool counted = safe_kind_is_heap((uint8_t)safe_header(set)->meta);
            for (int64_t i = 0; i < set->length; i++) {
                SAFEGeneric old = safe_set_get(set, i);
                if (!counted) safe_generic_retain(old);
                set->data[i].ptr_val = safe_generic_box(old);
            }
            set->element = &safe_type_any;
            set->tag = 0;
            safe_header(set)->meta = SAFE_KIND_OBJECT;
        }
        slot = safe_generic_box(value);
    }
    if (set->length >= set->capacity) {
        set->capacity *= 2;
        set->data = (SAFEValue*)safe_xrealloc(set->data, set->capacity * sizeof(SAFEValue));
    }
    set->data[set->length++].ptr_val = slot;
}

/* Add to a set that nothing else uses, taking over the reference. */
static void safe_set_include(SAFESet* set, SAFEGeneric value) {
    if (safe_set_has(set, value)) safe_release(safe_generic_block(value));
    else safe_set_push(set, value);
}

/* The elements of `left`, then those of `right`, that `keep` selects: 'u'nion, 'i'ntersection or
 * 'd'ifference. Both sets are borrowed. */
static SAFESet* safe_set_combine(SAFESet* left, SAFESet* right, char keep) {
    SAFESet* result = safe_set_new();
    for (int64_t i = 0; left && i < left->length; i++) {
        SAFEGeneric value = safe_set_get(left, i);
        if (keep == 'u' || safe_set_has(right, value) == (keep == 'i')) {
            safe_set_push(result, safe_generic_retain(value));
        }
    }
    for (int64_t i = 0; keep == 'u' && right && i < right->length; i++) {
        safe_set_include(result, safe_generic_retain(safe_set_get(right, i)));
    }
    return result;
}

/* ----- Equality, ordering, text ----- */

/* Stop the program if an argument is NaN. */
static inline void safe_generic_reject(SAFEGeneric value, const char* name) {
    if (value.type && value.type->tag == SAFE_TYPE_FLOAT && isnan(safe_slot_float(value.slot))) {
        safe_fail("NaN is not allowed as an argument to function '%s'", name);
    }
}

/* The value of an argument, which must not be NaN. */
static inline SAFEGeneric safe_generic_accept(SAFEGeneric value, const char* name) {
    safe_generic_reject(value, name);
    return value;
}

static inline double safe_float_accept(double value, const char* name) {
    if (isnan(value)) {
        safe_fail("NaN is not allowed as an argument to function '%s'", name);
    }
    return value;
}

static bool safe_generic_equals(SAFEGeneric left, SAFEGeneric right) {
    const SAFEType* type = left.type;
    if (!type || !right.type) return type == right.type;
    if (type->tag != right.type->tag) return false;
    switch (type->tag) {
        case SAFE_TYPE_VOID: return true;
        case SAFE_TYPE_FLOAT: {
            const double a = safe_slot_float(left.slot), b = safe_slot_float(right.slot);
            return safe_float_same(a, b);
        }
        case SAFE_TYPE_STRING: return safe_string_same((char*)left.slot, (char*)right.slot);
        case SAFE_TYPE_BYTES: {
            SAFEBytes* a = (SAFEBytes*)left.slot;
            SAFEBytes* b = (SAFEBytes*)right.slot;
            return a->length == b->length && memcmp(a->data, b->data, (size_t)a->length) == 0;
        }
        case SAFE_TYPE_LIST: {
            SAFEList* a = (SAFEList*)safe_generic_describe(left.slot, type);
            SAFEList* b = (SAFEList*)safe_generic_describe(right.slot, right.type);
            if (a == b) return true;
            if (safe_list_len(a) != safe_list_len(b)) return false;
            for (int64_t i = 0; i < safe_list_len(a); i++) {
                if (!safe_generic_equals(safe_list_get(a, i), safe_list_get(b, i))) return false;
            }
            return true;
        }
        case SAFE_TYPE_SET: {
            SAFESet* a = (SAFESet*)safe_generic_describe(left.slot, type);
            SAFESet* b = (SAFESet*)safe_generic_describe(right.slot, right.type);
            if (safe_set_len(a) != safe_set_len(b)) return false;
            for (int64_t i = 0; i < safe_set_len(a); i++) {
                if (!safe_set_has(b, safe_set_get(a, i))) return false;
            }
            return true;
        }
        case SAFE_TYPE_MAP: {
            SAFEMap* a = (SAFEMap*)safe_generic_describe(left.slot, type);
            SAFEMap* b = (SAFEMap*)safe_generic_describe(right.slot, right.type);
            if (safe_map_len(a) != safe_map_len(b)) return false;
            for (SAFEMapEntry* e = a ? a->head : NULL; e; e = e->order_next) {
                SAFEMapEntry* other = safe_map_entry(b, safe_map_key(a, e));
                if (!other || !safe_generic_equals(safe_map_value(a, e), safe_map_value(b, other))) return false;
            }
            return true;
        }
        case SAFE_TYPE_TUPLE: {
            SAFETuple* a = (SAFETuple*)left.slot;
            SAFETuple* b = (SAFETuple*)right.slot;
            if (type->count != right.type->count) return false;
            for (int i = 0; i < type->count; i++) {
                if (!safe_generic_equals(
                        safe_generic_load(type->fields[i], a->elements[i]),
                        safe_generic_load(right.type->fields[i], b->elements[i]))) return false;
            }
            return true;
        }
        case SAFE_TYPE_OBJECT:
        case SAFE_TYPE_ENUM: return type == right.type && type->equals(left.slot, right.slot);
        default: return left.slot == right.slot;
    }
}

static inline bool safe_type_numeric(const SAFEType* type) {
    return type && (type->tag == SAFE_TYPE_INT || type->tag == SAFE_TYPE_UINT || type->tag == SAFE_TYPE_FLOAT);
}

static void safe_generic_refuse(const char* action, SAFEGeneric left, const char* link, SAFEGeneric right) {
    char message[128];
    snprintf(message, sizeof(message), "Cannot %s %s%s%s", action, safe_type_label(left.type), link,
             right.type ? safe_type_label(right.type) : "");
    safe_generic_fail(message);
}

static double safe_generic_float(SAFEGeneric value) {
    switch (value.type ? value.type->tag : SAFE_TYPE_VOID) {
        case SAFE_TYPE_INT: case SAFE_TYPE_BOOLEAN: return (double)(int64_t)value.slot;
        case SAFE_TYPE_UINT: return (double)(uint64_t)value.slot;
        case SAFE_TYPE_FLOAT: return safe_slot_float(value.slot);
        case SAFE_TYPE_STRING: {
            return safe_float_val((const char*)value.slot);
        }
        default: safe_generic_refuse("convert", value, " to float", (SAFEGeneric){0}); return 0;
    }
}

/* `name` is the type that an error message names. */
static int64_t safe_generic_whole(SAFEGeneric value, const char* name) {
    switch (value.type ? value.type->tag : SAFE_TYPE_VOID) {
        case SAFE_TYPE_INT: case SAFE_TYPE_UINT: case SAFE_TYPE_BOOLEAN: return (int64_t)value.slot;
        case SAFE_TYPE_FLOAT: {
            return safe_whole(safe_slot_float(value.slot));
        }
        case SAFE_TYPE_STRING: {
            return safe_int_val((const char*)value.slot, name);
        }
        default: {
            char link[16];
            snprintf(link, sizeof(link), " to %s", name);
            safe_generic_refuse("convert", value, link, (SAFEGeneric){0});
            return 0;
        }
    }
}

static uint64_t safe_generic_uint(SAFEGeneric value) {
    const int64_t result = safe_generic_whole(value, "uint");
    if (result < 0) {
        const SAFETypeTag tag = value.type->tag;
        if (tag == SAFE_TYPE_FLOAT) safe_fail("Cannot convert negative float to uint");
        safe_fail("Cannot convert negative %s to uint: %lld",
                  tag == SAFE_TYPE_STRING ? "number" : "int", (long long)result);
    }
    return (uint64_t)result;
}

static int safe_generic_compare(SAFEGeneric left, SAFEGeneric right) {
    if (left.type == &safe_type_bytes && right.type == &safe_type_bytes) {
        SAFEBytes* a = (SAFEBytes*)left.slot;
        SAFEBytes* b = (SAFEBytes*)right.slot;
        const int order = memcmp(a->data, b->data, (size_t)(a->length < b->length ? a->length : b->length));
        return order ? order : (a->length > b->length) - (a->length < b->length);
    }
    if (!safe_type_numeric(left.type) || !safe_type_numeric(right.type)) {
        safe_generic_fail("Comparison requires numeric types");
    }
    if (left.type == &safe_type_float || right.type == &safe_type_float) {
        return safe_float_order(safe_generic_float(left), safe_generic_float(right));
    }
    return safe_compare_int(&left.slot, &right.slot);
}

/* The order that the builtin `sort` uses. */
static int safe_generic_order(const void* first, const void* second) {
    SAFEGeneric left = *(const SAFEGeneric*)first, right = *(const SAFEGeneric*)second;
    if (left.type == right.type && left.type) {
        if (left.type->tag == SAFE_TYPE_UINT) return safe_compare_uint(&left.slot, &right.slot);
        if (left.type->tag == SAFE_TYPE_STRING) return safe_string_order((char*)left.slot, (char*)right.slot);
        if (left.type->tag == SAFE_TYPE_BOOLEAN) return safe_compare_int(&left.slot, &right.slot);
    }
    if (!safe_type_numeric(left.type) || !safe_type_numeric(right.type)) {
        safe_generic_refuse("compare", left, " and ", right);
    }
    if (left.type == &safe_type_float || right.type == &safe_type_float) {
        return safe_float_rank(safe_generic_float(left), safe_generic_float(right));
    }
    return safe_generic_compare(left, right);
}

static SAFEList* safe_list_ordered(SAFEGeneric value) {
    SAFEList* list = (SAFEList*)safe_generic_describe(value.slot, value.type);
    SAFEList* result = safe_list_new();
    const int64_t length = safe_list_len(list);
    SAFEGeneric* values = (SAFEGeneric*)safe_xmalloc((size_t)(length + 1) * sizeof(SAFEGeneric));
    for (int64_t i = 0; i < length; i++) values[i] = safe_list_get(list, i);
    safe_sort(values, (size_t)length, sizeof(SAFEGeneric), safe_generic_order);
    for (int64_t i = 0; i < length; i++) result = safe_list_add(result, safe_generic_retain(values[i]));
    free(values);
    return result;
}

/* The text of a borrowed value. The caller owns the text. */
static char* safe_generic_text(SAFEGeneric value) {
    const SAFEType* type = value.type;
    switch (type ? type->tag : SAFE_TYPE_VOID) {
        case SAFE_TYPE_INT: return safe_string_val((int64_t)value.slot);
        case SAFE_TYPE_UINT: return safe_string_val_uint((uint64_t)value.slot);
        case SAFE_TYPE_FLOAT: return safe_string_val_float(safe_slot_float(value.slot));
        case SAFE_TYPE_STRING: return (char*)safe_retain(value.slot);
        case SAFE_TYPE_BOOLEAN: return safe_string_val_bool(value.slot != NULL);
        case SAFE_TYPE_BYTES: return safe_bytes_hex((SAFEBytes*)value.slot);
        case SAFE_TYPE_FUNCTION: return SAFE_TEXT("fn");
        case SAFE_TYPE_OBJECT:
        case SAFE_TYPE_ENUM: return type->text(value.slot);
        case SAFE_TYPE_LIST:
        case SAFE_TYPE_SET:
        case SAFE_TYPE_MAP:
        case SAFE_TYPE_TUPLE: break;
        default: return SAFE_TEXT("void");
    }
    safe_generic_describe(value.slot, type);
    const SAFETypeTag tag = type->tag;
    SAFEBuilder builder = safe_builder_new();
    safe_builder_add(&builder, tag == SAFE_TYPE_LIST ? "[" : tag == SAFE_TYPE_SET ? "#{" : tag == SAFE_TYPE_MAP ? "{" : "(");
    if (tag == SAFE_TYPE_MAP) {
        SAFEMap* map = (SAFEMap*)value.slot;
        for (SAFEMapEntry* entry = map ? map->head : NULL; entry; entry = entry->order_next) {
            if (entry != map->head) safe_builder_add(&builder, ", ");
            safe_builder_take(&builder, safe_generic_text(safe_map_key(map, entry)));
            safe_builder_add(&builder, ": ");
            safe_builder_take(&builder, safe_generic_text(safe_map_value(map, entry)));
        }
    } else {
        const int64_t count = tag == SAFE_TYPE_LIST ? safe_list_len((SAFEList*)value.slot)
            : tag == SAFE_TYPE_SET ? safe_set_len((SAFESet*)value.slot) : value.slot ? type->count : 0;
        for (int64_t i = 0; i < count; i++) {
            if (i > 0) safe_builder_add(&builder, ", ");
            safe_builder_take(&builder, safe_generic_text(
                tag == SAFE_TYPE_LIST ? safe_list_get((SAFEList*)value.slot, i)
                : tag == SAFE_TYPE_SET ? safe_set_get((SAFESet*)value.slot, i)
                : safe_generic_load(type->fields[i], ((SAFETuple*)value.slot)->elements[i])));
        }
    }
    safe_builder_add(&builder, tag == SAFE_TYPE_LIST ? "]" : tag == SAFE_TYPE_TUPLE ? ")" : "}");
    return safe_builder_finish(&builder);
}

/* The operator `in`. */
static bool safe_generic_in(SAFEGeneric value, SAFEGeneric whole) {
    safe_generic_describe(whole.slot, whole.type);
    switch (whole.type ? whole.type->tag : SAFE_TYPE_VOID) {
        case SAFE_TYPE_LIST: {
            SAFEList* list = (SAFEList*)whole.slot;
            for (int64_t i = 0; i < safe_list_len(list); i++) {
                if (safe_generic_equals(value, safe_list_get(list, i))) return true;
            }
            return false;
        }
        case SAFE_TYPE_SET: return safe_set_has((SAFESet*)whole.slot, value);
        case SAFE_TYPE_MAP: return safe_map_entry((SAFEMap*)whole.slot, value) != NULL;
        case SAFE_TYPE_STRING: {
            char* part = safe_generic_text(value);
            const bool found = safe_string_find((char*)whole.slot, part, 0) >= 0;
            safe_release(part);
            return found;
        }
        default:
            safe_generic_fail("'in' operator requires list, map, set, or string on right side");
            return false;
    }
}

static int64_t safe_generic_len(SAFEGeneric value) {
    switch (value.type ? value.type->tag : SAFE_TYPE_VOID) {
        case SAFE_TYPE_STRING: return safe_string_count((char*)value.slot);
        case SAFE_TYPE_BYTES: return safe_bytes_len((SAFEBytes*)value.slot);
        case SAFE_TYPE_LIST: return safe_list_len((SAFEList*)value.slot);
        case SAFE_TYPE_SET: return safe_set_len((SAFESet*)value.slot);
        case SAFE_TYPE_MAP: return safe_map_len((SAFEMap*)value.slot);
        default: safe_generic_refuse("take the length of", value, "", (SAFEGeneric){0}); return 0;
    }
}

/* `value[index]`. The caller owns the result. */
static SAFEGeneric safe_generic_index(SAFEGeneric value, SAFEGeneric index) {
    safe_generic_describe(value.slot, value.type);
    const SAFETypeTag tag = value.type ? value.type->tag : SAFE_TYPE_VOID;
    if (tag == SAFE_TYPE_MAP) {
        SAFEMapEntry* entry = safe_map_entry((SAFEMap*)value.slot, index);
        safe_map_slot(entry);
        return safe_generic_retain(safe_map_value((SAFEMap*)value.slot, entry));
    }
    const int64_t at = (int64_t)safe_generic_expect(index, &safe_type_int);
    if (tag == SAFE_TYPE_LIST) return safe_generic_retain(safe_list_get((SAFEList*)value.slot, at));
    if (tag == SAFE_TYPE_STRING) {
        return safe_generic_of(&safe_type_string, safe_string_at((char*)value.slot, at));
    }
    if (tag == SAFE_TYPE_TUPLE) {
        if (at < 0 || at >= value.type->count) safe_generic_fail("Tuple index out of bounds");
        return safe_generic_retain(safe_generic_load(value.type->fields[at], ((SAFETuple*)value.slot)->elements[at]));
    }
    safe_generic_refuse("index", value, "", (SAFEGeneric){0});
    return safe_generic_void();
}

/* The keys or the values of a map, as a list of its own. */
static SAFEList* safe_map_list(SAFEMap* map, bool keys) {
    SAFEList* result = safe_list_new();
    for (SAFEMapEntry* e = map ? map->head : NULL; e; e = e->order_next) {
        SAFEGeneric value = keys ? safe_map_key(map, e) : safe_map_value(map, e);
        result = safe_list_add(result, safe_generic_retain(value));
    }
    return result;
}

/* ----- Arithmetic. The result carries a reference, the operands are borrowed ----- */

static inline SAFEGeneric safe_generic_real(double value) {
    return safe_generic_of(&safe_type_float, safe_float_slot(value));
}

static inline int safe_generic_shift(SAFEGeneric value) {
    return safe_shift(safe_generic_whole(value, "int"));
}

/* `op` is the operator, with 'l' and 'r' for the shifts. */
static SAFEGeneric safe_generic_operate(char op, SAFEGeneric left, SAFEGeneric right) {
    const SAFETypeTag a = left.type ? left.type->tag : SAFE_TYPE_VOID;
    const SAFETypeTag b = right.type ? right.type->tag : SAFE_TYPE_VOID;
    if (op == '+' && a == SAFE_TYPE_BYTES && b == SAFE_TYPE_BYTES) {
        return safe_generic_of(&safe_type_bytes, safe_bytes_concat((SAFEBytes*)left.slot, (SAFEBytes*)right.slot));
    }
    if (op == '+' && (a == SAFE_TYPE_STRING || b == SAFE_TYPE_STRING)) {
        return safe_generic_of(&safe_type_string,
            safe_string_take(safe_generic_text(left), safe_generic_text(right)));
    }
    if ((a == SAFE_TYPE_FLOAT || b == SAFE_TYPE_FLOAT) && strchr("+-*/", op)) {
        if (op == '/') {
            const double divisor = safe_generic_float(right);
            if (divisor == 0.0) safe_generic_fail("Division by zero");
            return safe_generic_real(safe_generic_float(left) / divisor);
        }
        const double x = safe_generic_float(left);
        const double y = safe_generic_float(right);
        switch (op) {
            case '+': return safe_generic_real(x + y);
            case '-': return safe_generic_real(x - y);
            default: return safe_generic_real(x * y);
        }
    }
    const int shift = op == 'l' || op == 'r' ? safe_generic_shift(right) : 0;
    if (a == SAFE_TYPE_INT && b == SAFE_TYPE_INT) {
        const int64_t x = (int64_t)left.slot, y = (int64_t)right.slot;
        int64_t result = 0;
        switch (op) {
            case '+': result = safe_int_add(x, y); break;
            case '-': result = safe_int_sub(x, y); break;
            case '*': result = safe_int_mul(x, y); break;
            case '/': result = safe_int_div(x, y); break;
            case '%': result = safe_int_mod(x, y); break;
            case '&': result = x & y; break;
            case '|': result = x | y; break;
            case '^': result = x ^ y; break;
            case 'l': result = safe_int_shl(x, shift); break;
            default: result = safe_int_shr(x, shift); break;
        }
        return safe_generic_of(&safe_type_int, (void*)result);
    }
    if ((a == SAFE_TYPE_UINT || b == SAFE_TYPE_UINT)) {
        if ((op == '/' || op == '%') && safe_generic_uint(right) == 0) safe_generic_fail("Division by zero");
        const uint64_t x = safe_generic_uint(left);
        const uint64_t y = op == 'l' || op == 'r' ? 0 : safe_generic_uint(right);
        uint64_t result = 0;
        switch (op) {
            case '+': result = safe_uint_add(x, y); break;
            case '-': result = safe_uint_sub(x, y); break;
            case '*': result = safe_uint_mul(x, y); break;
            case '/': result = safe_uint_div(x, y); break;
            case '%': result = safe_uint_mod(x, y); break;
            case '&': result = x & y; break;
            case '|': result = x | y; break;
            case '^': result = x ^ y; break;
            case 'l': result = safe_uint_shl(x, shift); break;
            default: result = safe_uint_shr(x, shift); break;
        }
        return safe_generic_of(&safe_type_uint, (void*)result);
    }
    switch (op) {
        case '+': safe_generic_refuse("add", left, " and ", right); break;
        case '-': safe_generic_refuse("subtract", left, " and ", right); break;
        case '*': safe_generic_refuse("multiply", left, " and ", right); break;
        case '/': safe_generic_refuse("divide", left, " and ", right); break;
        case '%': safe_generic_refuse("modulo", left, " and ", right); break;
        case '&': safe_generic_fail("Bitwise AND requires int or uint types"); break;
        case '|': safe_generic_fail("Bitwise OR requires int or uint types"); break;
        case '^': safe_generic_fail("Bitwise XOR requires int or uint types"); break;
        case 'l': safe_generic_fail("Left shift requires int or uint types"); break;
        default: safe_generic_fail("Right shift requires int or uint types");
    }
    return safe_generic_void();
}

static inline bool safe_generic_is_int(SAFEGeneric value) {
    return value.type && value.type->tag == SAFE_TYPE_INT;
}

static inline SAFEGeneric safe_generic_abs(SAFEGeneric value) {
    return safe_generic_is_int(value)
        ? safe_generic_of(&safe_type_int, (void*)safe_abs_int((int64_t)value.slot))
        : safe_generic_real(fabs(safe_generic_float(value)));
}

static inline SAFEGeneric safe_generic_min(SAFEGeneric a, SAFEGeneric b) {
    return safe_generic_is_int(a) && safe_generic_is_int(b)
        ? safe_generic_of(&safe_type_int, (void*)safe_min_int((int64_t)a.slot, (int64_t)b.slot))
        : safe_generic_real(safe_min_float(safe_generic_float(a), safe_generic_float(b)));
}

static inline SAFEGeneric safe_generic_max(SAFEGeneric a, SAFEGeneric b) {
    return safe_generic_is_int(a) && safe_generic_is_int(b)
        ? safe_generic_of(&safe_type_int, (void*)safe_max_int((int64_t)a.slot, (int64_t)b.slot))
        : safe_generic_real(safe_max_float(safe_generic_float(a), safe_generic_float(b)));
}

static SAFEGeneric safe_generic_negate(SAFEGeneric value) {
    switch (value.type ? value.type->tag : SAFE_TYPE_VOID) {
        case SAFE_TYPE_INT: return safe_generic_operate('-', safe_generic_of(&safe_type_int, NULL), value);
        case SAFE_TYPE_FLOAT: return safe_generic_real(-safe_slot_float(value.slot));
        case SAFE_TYPE_UINT:
            return safe_generic_of(&safe_type_uint, (void*)safe_uint_negate((uint64_t)value.slot));
        default: safe_generic_refuse("negate", value, "", (SAFEGeneric){0}); return value;
    }
}

static SAFEGeneric safe_generic_complement(SAFEGeneric value) {
    const int64_t bits = ~(int64_t)value.slot;
    switch (value.type ? value.type->tag : SAFE_TYPE_VOID) {
        case SAFE_TYPE_INT: return safe_generic_of(&safe_type_int, (void*)bits);
        case SAFE_TYPE_UINT: return safe_generic_of(&safe_type_uint, (void*)(bits & INT64_MAX));
        default: safe_generic_refuse("complement", value, "", (SAFEGeneric){0}); return value;
    }
}

/* ----- Conversion between types with and without type variables ----- */

/* True if values of type `have` can be used as elements of type `want` without a change. */
static inline bool safe_type_fits(const SAFEType* have, const SAFEType* want) {
    return want->open || have == want;
}

/* An empty collection for a place of type `want`. Another place may use the old one. */
static void* safe_generic_empty(void* body, const SAFEType* want) {
    if (want->tag == SAFE_TYPE_LIST) {
        SAFEList* list = (SAFEList*)body;
        if (safe_rc_count(safe_header(body)) > 1) { safe_release(body); list = safe_list_new(); }
        list->element = want->element->open ? NULL : want->element;
        safe_header(list)->meta = want->element->open ? 0 : want->element->kind;
        return list;
    }
    if (want->tag == SAFE_TYPE_SET) {
        SAFESet* set = (SAFESet*)body;
        if (safe_rc_count(safe_header(body)) > 1) { safe_release(body); set = safe_set_new(); }
        set->element = want->element->open ? NULL : want->element;
        set->tag = want->element->open ? 0 : safe_set_tag(want->element);
        safe_header(set)->meta = want->element->open ? 0 : want->element->kind;
        return set;
    }
    SAFEMap* map = (SAFEMap*)body;
    if (safe_rc_count(safe_header(body)) > 1) { safe_release(body); map = safe_map_new(); }
    map->key = want->key->open ? NULL : want->key;
    map->element = want->element->open ? NULL : want->element;
    safe_header(map)->meta = want->element->open ? 0 : want->element->kind;
    return map;
}

/* The part of safe_generic_convert for values whose type is not exactly `want`. */
static void* safe_generic_rebuild(SAFEGeneric value, const SAFEType* want) {
    const SAFEType* have = value.type;
    if (want->tag == SAFE_TYPE_ANY) return safe_generic_box(value);
    if (!have || have->tag != want->tag) safe_generic_mismatch(want, have);
    safe_generic_describe(value.slot, have);
    switch (want->tag) {
        case SAFE_TYPE_LIST: {
            SAFEList* list = (SAFEList*)value.slot;
            if (!list) return NULL;
            if (list->length == 0) return safe_generic_empty(list, want);
            if (safe_type_fits(list->element, want->element)) return list;
            SAFEList* result = safe_list_new_typed(want->element->kind);
            result->element = want->element;
            for (int64_t i = 0; i < list->length; i++) {
                safe_list_push(result, safe_generic_convert(safe_generic_retain(safe_list_get(list, i)), want->element));
            }
            safe_release(list);
            return result;
        }
        case SAFE_TYPE_SET: {
            SAFESet* set = (SAFESet*)value.slot;
            if (!set) return NULL;
            if (set->length == 0) return safe_generic_empty(set, want);
            if (safe_type_fits(set->element, want->element)) return set;
            SAFESet* result = safe_set_new();
            for (int64_t i = 0; i < set->length; i++) {
                void* slot = safe_generic_convert(safe_generic_retain(safe_set_get(set, i)), want->element);
                safe_set_include(result, safe_generic_of(want->element, slot));
            }
            safe_release(set);
            return result;
        }
        case SAFE_TYPE_MAP: {
            SAFEMap* map = (SAFEMap*)value.slot;
            if (!map) return NULL;
            if (map->length == 0) return safe_generic_empty(map, want);
            if (!want->key->open) {
                for (SAFEMapEntry* e = map->head; e; e = e->order_next) {
                    SAFEGeneric key = safe_map_key(map, e);
                    if (key.type != want->key) safe_generic_mismatch(want->key, key.type);
                }
            }
            if (safe_type_fits(map->element, want->element)) return map;
            SAFEMap* result = safe_map_new();
            for (SAFEMapEntry* e = map->head; e; e = e->order_next) {
                void* slot = safe_generic_convert(safe_generic_retain(safe_map_value(map, e)), want->element);
                safe_map_put(result, safe_generic_retain(safe_map_key(map, e)), safe_generic_of(want->element, slot));
            }
            safe_release(map);
            return result;
        }
        case SAFE_TYPE_TUPLE: {
            if (have == want) return value.slot;
            SAFETuple* tuple = (SAFETuple*)value.slot;
            if (have->count != want->count) safe_generic_mismatch(want, have);
            uint64_t counted = 0;
            for (int i = 0; i < want->count; i++) if (want->fields[i]->kind) counted |= 1ULL << i;
            SAFETuple* result = (SAFETuple*)safe_alloc(sizeof(SAFETuple), SAFE_KIND_TUPLE, (uint16_t)counted);
#if SAFE_MAX_TUPLE_SIZE > 16
            result->counted = counted;
#endif
            result->count = tuple->count;
            for (int i = 0; i < want->count; i++) {
                SAFEGeneric element = safe_generic_load(have->fields[i], tuple->elements[i]);
                result->elements[i].ptr_val = safe_generic_convert(safe_generic_retain(element), want->fields[i]);
            }
            safe_release(tuple);
            return result;
        }
        default:
            if (have != want) safe_generic_mismatch(want, have);
            return value.slot;
    }
}

#endif /* SAFE_RUNTIME_H */
