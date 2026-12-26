/*
 * Strings for the runtimes for C and WebAssembly. The file that includes this has safe_xmalloc, safe_xrealloc,
 * safe_retain and safe_release.
 */
#ifndef SAFE_TEXT_H
#define SAFE_TEXT_H

/* ===== Strings =====
 * A string is a counted block with a length and room for more characters in front of the header. Its value in C is
 * the address of its first character, and it ends with a zero byte, so C functions can read it, but it can also
 * contain zero bytes. It is always valid UTF-8. `meta` of the header is 1 if every character has one byte, 2 if not,
 * and 0 if nobody has asked yet. A plain C literal has no header: it can be read, but it must never become a value
 * of the program. */
typedef struct {
    uint32_t length; /* without the zero byte */
    uint32_t room;   /* for characters, also without it */
    SAFEHeader header;
    char text[];
} SAFEString;

/* A string that exists as long as the program. */
#define SAFE_TEXT_BLOCK(name, value) \
    static struct { uint32_t length, room; SAFEHeader header; char text[sizeof(value)]; } name = \
        {sizeof(value) - 1, sizeof(value) - 1, {SAFE_REFS_IMMORTAL, SAFE_KIND_STRING, 0, 0}, value}
#define SAFE_TEXT(value) ({ SAFE_TEXT_BLOCK(block, value); (char*)block.text; })

static inline SAFEString* safe_string_block(const char* text) {
    return (SAFEString*)(text - offsetof(SAFEString, text));
}

static inline int64_t safe_string_len(const char* s) {
    return s ? safe_string_block(s)->length : 0;
}

static inline void safe_string_check(size_t length) {
    safe_size_check("string", length);
}

/* A string of `length` characters, which the caller fills in and owns. Every string starts here. */
static inline char* safe_string_alloc(size_t length) {
    safe_string_check(length);
    SAFEString* block = (SAFEString*)safe_xmalloc(sizeof(SAFEString) + length + 1);
    *block = (SAFEString){(uint32_t)length, (uint32_t)length, {1, SAFE_KIND_STRING, 0, 0}};
    block->text[length] = '\0';
    return block->text;
}

/* A string with a copy of `length` characters. The caller owns it. */
static inline char* safe_string_part(const char* text, size_t length) {
    char* result = safe_string_alloc(length);
    memcpy(result, text, length);
    return result;
}

/* A string with a copy of text from outside, where U+FFFD replaces what is not UTF-8. The caller owns it. */
static inline char* safe_string_outside(const char* text, size_t length) {
    safe_string_check(length);
    if (safe_utf8_valid(text, (int)length)) return safe_string_part(text, length);
    char* result = safe_string_alloc((size_t)safe_utf8_repair(text, (int)length, NULL));
    safe_utf8_repair(text, (int)length, result);
    return result;
}

/* As safe_string_outside, for C text. */
static inline char* safe_string_new(const char* text) {
    return safe_string_outside(text, strlen(text));
}

/* Does every character have one byte? */
static inline bool safe_string_plain(const char* s) {
    SAFEString* block = safe_string_block(s);
    if (!block->header.meta) {
        block->header.meta = safe_utf8_count(s, (int)block->length) == (int)block->length ? 1 : 2;
    }
    return block->header.meta == 1;
}

/* The number of characters. */
static inline int64_t safe_string_count(const char* s) {
    const int64_t length = safe_string_len(s);
    return !s || safe_string_plain(s) ? length : safe_place_find(s, (int)length)->count;
}

/* The byte where the character `index` starts. */
static inline int64_t safe_string_offset(const char* s, int64_t index) {
    return safe_string_plain(s) ? index : safe_place_offset(s, (int)safe_string_len(s), (int)index);
}

static inline bool safe_string_same(const char* a, const char* b) {
    const int64_t length = safe_string_len(a);
    return a == b || (length == safe_string_len(b) && memcmp(a, b, (size_t)length) == 0);
}

static inline int safe_string_order(const char* a, const char* b) {
    return safe_text_compare(a, (int)safe_string_len(a), b, (int)safe_string_len(b));
}

static inline int64_t safe_string_find(const char* s, const char* part, int64_t from) {
    return safe_text_find(s, (int)safe_string_len(s), part, (int)safe_string_len(part), (int)from);
}

/* `text` with `length` more characters, which must not be a part of it. Takes over the caller's reference to `text`,
 * and extends its block if nothing else refers to it. */
static inline char* safe_string_extend(char* text, const char* more, size_t length) {
    SAFEString* block = safe_string_block(text);
    const size_t old = block->length;
    const size_t total = old + length;
    safe_string_check(total);
    if (safe_rc_count(&block->header) != 1) {
        char* result = safe_string_alloc(total);
        memcpy(result, text, old);
        memcpy(result + old, more, length);
        safe_release(text);
        return result;
    }
    if (block->header.meta == 1 && safe_utf8_count(more, (int)length) != (int)length) block->header.meta = 0;
    if (total > block->room) {
        if (block->header.meta == 2) safe_place_forget(text);
        block->room = (uint32_t)(total + total / 2);
        block = (SAFEString*)safe_xrealloc(block, sizeof(SAFEString) + block->room + 1);
    }
    memcpy(block->text + old, more, length);
    block->text[total] = '\0';
    block->length = (uint32_t)total;
    return block->text;
}

/* As safe_string_extend, with a string that the caller hands over too. */
static inline char* safe_string_take(char* text, char* more) {
    char* result = safe_string_extend(text, more, (size_t)safe_string_len(more));
    safe_release(more);
    return result;
}

/* Text that is put together from parts. */
typedef struct {
    char* text;
} SAFEBuilder;

static inline SAFEBuilder safe_builder_new(void) {
    return (SAFEBuilder){SAFE_TEXT("")};
}

/* Add C text. */
static inline void safe_builder_add(SAFEBuilder* builder, const char* text) {
    builder->text = safe_string_extend(builder->text, text, strlen(text));
}

/* Add a string that the caller hands over. */
static inline void safe_builder_take(SAFEBuilder* builder, char* text) {
    builder->text = safe_string_take(builder->text, text);
}

static inline char* safe_builder_finish(SAFEBuilder* builder) {
    return builder->text;
}

#endif
