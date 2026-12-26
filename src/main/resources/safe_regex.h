/*
 * Regular expressions with the syntax and the rules of RE2, for C and WebAssembly. This is
 * io.safelang.runtime.Regex in C: a change here needs one there.
 *
 * The file that includes this one defines:
 *   safe_room(old, used, size)     `size` bytes that start with the first `used` bytes of `old`,
 *                                  which is freed. `old` can be NULL.
 *   safe_room_free(room)
 *   safe_regex_stop(text, length)  stops the program with this message
 */
#ifndef SAFE_REGEX_H
#define SAFE_REGEX_H

#include <stdlib.h>

#include "safe_common.h"

static inline void* safe_room(void* old, size_t used, size_t size);
static inline void safe_room_free(void* room);
_Noreturn static inline void safe_regex_stop(const char* text, int length);

enum { SAFE_RE_FOLD = 1, SAFE_RE_LINES = 2, SAFE_RE_DOT = 4, SAFE_RE_UNGREEDY = 8 };
enum { SAFE_RE_REPEATS = 1000, SAFE_RE_DEPTH = 200, SAFE_RE_SIZE = 20000, SAFE_RE_SPANS = 100000,
    SAFE_RE_PLACES = 4000000 };

/* What a step does. SPLIT and JUMP have relative targets. */
enum {
    SAFE_RE_RANGE, SAFE_RE_CLASS, SAFE_RE_SPLIT, SAFE_RE_JUMP, SAFE_RE_SAVE, SAFE_RE_TEXT_START,
    SAFE_RE_TEXT_END, SAFE_RE_LINE_START, SAFE_RE_LINE_END, SAFE_RE_WORD, SAFE_RE_NO_WORD, SAFE_RE_MATCH
};

typedef struct { int kind, first, second; } SAFEStep;

/* What the parser knows about a part: can it be empty, and how often is its inside repeated? */
typedef struct { bool empty; int load; } SAFEPart;

typedef struct { SAFESpan* spans; int size, room; } SAFELetters;

typedef struct {
    const char* pattern;
    int length, position, flags, groups, depth;
    SAFEStep* steps;
    int size, room;
    SAFELetters spans;
} SAFERegex;

static inline void safe_regex_fail(const char* before, const char* part, int size, const char* after) {
    const size_t head = strlen(before), tail = strlen(after);
    char* text = (char*)safe_room(NULL, 0, head + (size_t)size + tail + 1);
    memcpy(text, before, head);
    memcpy(text + head, part, (size_t)size);
    memcpy(text + head + size, after, tail);
    safe_regex_stop(text, (int)(head + tail) + size);
}

/* Stops with the part of the pattern from `start` up to the current position. */
static inline void safe_regex_since(const SAFERegex* re, const char* problem, int start) {
    safe_regex_fail(problem, re->pattern + start, re->position - start, "");
}

static inline void safe_regex_whole(const SAFERegex* re, const char* problem) {
    safe_regex_fail(problem, re->pattern, re->length, "");
}

#define SAFE_RE_LARGE "Invalid regex pattern: pattern too large: "
#define SAFE_RE_BAD_CLASS "Invalid regex pattern: invalid character class range: "
#define SAFE_RE_BAD_SIZE "Invalid regex pattern: invalid repetition size: "
#define SAFE_RE_BAD_FLAGS "Invalid regex pattern: invalid perl operator: "

/* ===== Parser ===== */

static inline bool safe_regex_more(const SAFERegex* re) { return re->position < re->length; }

static inline bool safe_regex_at(const SAFERegex* re, const char* text) {
    const int size = (int)strlen(text);
    return size <= re->length - re->position && memcmp(re->pattern + re->position, text, (size_t)size) == 0;
}

static inline bool safe_regex_take(SAFERegex* re, const char* text) {
    if (!safe_regex_at(re, text)) return false;
    re->position += (int)strlen(text);
    return true;
}

static inline int safe_regex_next(SAFERegex* re) {
    const char* text = re->pattern + re->position;
    re->position += safe_utf8_size(*text);
    return (int)safe_utf8_read(text);
}

/* The place of `text` in the pattern from `start` on, or -1. */
static inline int safe_regex_seek(const SAFERegex* re, const char* text, int start) {
    const int size = (int)strlen(text);
    for (int i = start; i + size <= re->length; i++) {
        if (memcmp(re->pattern + i, text, (size_t)size) == 0) return i;
    }
    return -1;
}

/* Makes space for `count` more steps. */
static inline void safe_regex_grow(SAFERegex* re, int count) {
    const int needed = re->size + count;
    if (needed > SAFE_RE_SIZE) safe_regex_whole(re, SAFE_RE_LARGE);
    if (needed <= re->room) return;
    re->room = needed * 2 + 16;
    re->steps = (SAFEStep*)safe_room(
        re->steps, (size_t)re->size * sizeof(SAFEStep), (size_t)re->room * sizeof(SAFEStep));
}

static inline void safe_regex_add(SAFERegex* re, int kind, int first, int second) {
    safe_regex_grow(re, 1);
    re->steps[re->size++] = (SAFEStep){kind, first, second};
}

static inline void safe_regex_copy(SAFERegex* re, const SAFEStep* steps, int size) {
    safe_regex_grow(re, size);
    if (size > 0) memcpy(re->steps + re->size, steps, (size_t)size * sizeof(SAFEStep));
    re->size += size;
}

static inline void safe_regex_split(SAFERegex* re, int go, int leave, bool greedy) {
    safe_regex_add(re, SAFE_RE_SPLIT, greedy ? go : leave, greedy ? leave : go);
}

static inline bool safe_regex_word(int point) {
    return (point >= 'a' && point <= 'z') || (point >= 'A' && point <= 'Z')
        || (point >= '0' && point <= '9') || point == '_';
}

static inline int safe_regex_hex(int point) {
    if (point >= '0' && point <= '9') return point - '0';
    if (point >= 'a' && point <= 'f') return point - 'a' + 10;
    return point >= 'A' && point <= 'F' ? point - 'A' + 10 : -1;
}

static inline bool safe_regex_octal(const SAFERegex* re) {
    return safe_regex_more(re) && re->pattern[re->position] >= '0' && re->pattern[re->position] <= '7';
}

/* Reads a character after a backslash. */
static inline int safe_regex_escape(SAFERegex* re) {
    const int start = re->position++;
    if (!safe_regex_more(re)) safe_regex_fail("Invalid regex pattern: trailing \\", "", 0, "");
    const int letter = safe_regex_next(re);
    switch (letter) {
        case 'a': return 7;
        case 'f': return '\f';
        case 'n': return '\n';
        case 'r': return '\r';
        case 't': return '\t';
        case 'v': return 11;
        case 'x':
            if (safe_regex_take(re, "{")) {
                int value = 0;
                for (int size = 0; safe_regex_more(re); size++) {
                    const int digit = safe_regex_hex(safe_regex_next(re));
                    if (digit < 0) {
                        if (size > 0 && re->pattern[re->position - 1] == '}') return value;
                        break;
                    }
                    value = value * 16 + digit;
                    if (value > 0x10FFFF) break;
                }
            } else if (safe_regex_more(re)) {
                const int high = safe_regex_hex(safe_regex_next(re));
                const int low = safe_regex_more(re) ? safe_regex_hex(safe_regex_next(re)) : -1;
                if (high >= 0 && low >= 0) return high * 16 + low;
            }
            break;
        default:
            /* A digit other than 0 by itself would refer to a group, which RE2 does not have. */
            if (letter == '0' || (letter >= '1' && letter <= '7' && safe_regex_octal(re))) {
                int value = letter - '0';
                for (int i = 0; i < 2 && safe_regex_octal(re); i++) {
                    value = value * 8 + re->pattern[re->position++] - '0';
                }
                return value;
            }
            if (letter < 0x80 && (letter == '_' || !safe_regex_word(letter))) return letter;
    }
    safe_regex_since(re, "Invalid regex pattern: invalid escape sequence: ", start);
    return 0;
}

/* ===== Classes ===== */

static inline void safe_letters_add(const SAFERegex* re, SAFELetters* set, uint32_t low, uint32_t high) {
    if (set->size == SAFE_RE_SPANS) safe_regex_whole(re, SAFE_RE_LARGE);
    if (set->size == set->room) {
        set->room = set->room * 2 + 16;
        set->spans = (SAFESpan*)safe_room(
            set->spans, (size_t)set->size * sizeof(SAFESpan), (size_t)set->room * sizeof(SAFESpan));
    }
    set->spans[set->size++] = (SAFESpan){low, high};
}

static inline int safe_span_order(const void* left, const void* right) {
    const uint32_t a = ((const SAFESpan*)left)->low, b = ((const SAFESpan*)right)->low;
    return (a > b) - (a < b);
}

/* Puts the characters in order, without overlaps. */
static inline void safe_letters_sort(SAFELetters* set) {
    if (set->size == 0) return;
    bool sorted = true;
    for (int i = 1; i < set->size; i++) sorted &= set->spans[i - 1].low <= set->spans[i].low;
    if (!sorted) qsort(set->spans, (size_t)set->size, sizeof(SAFESpan), safe_span_order);
    int last = 0;
    for (int i = 1; i < set->size; i++) {
        const SAFESpan span = set->spans[i];
        if (span.low > set->spans[last].high + 1) set->spans[++last] = span;
        else if (span.high > set->spans[last].high) set->spans[last].high = span.high;
    }
    set->size = last + 1;
}

/* Adds all characters that are not in the sorted set `from`. */
static inline void safe_letters_inverse(const SAFERegex* re, SAFELetters* set, const SAFELetters* from) {
    uint32_t low = 0;
    for (int i = 0; i < from->size; i++) {
        if (from->spans[i].low > low) safe_letters_add(re, set, low, from->spans[i].low - 1);
        low = from->spans[i].high + 1;
    }
    if (low <= 0x10FFFF) safe_letters_add(re, set, low, 0x10FFFF);
}

/* The next character in the circle of cases, or the character itself. */
static inline uint32_t safe_fold_next(uint32_t point) {
    int low = 0, high = (int)(sizeof(safe_fold_runs) / sizeof(SAFECase));
    while (low < high) {
        const int middle = (low + high) / 2;
        const SAFECase run = safe_fold_runs[middle];
        if (point < run.first) high = middle;
        else if (point > run.last) low = middle + 1;
        else return (point - run.first) % (uint32_t)run.step == 0 ? point + (uint32_t)run.delta : point;
    }
    return point;
}

/* Adds characters, with their other cases if the flag is set. */
static inline void safe_letters_fold(const SAFERegex* re, SAFELetters* set, uint32_t low, uint32_t high) {
    safe_letters_add(re, set, low, high);
    if (!(re->flags & SAFE_RE_FOLD)) return;
    const int count = (int)(sizeof(safe_fold_runs) / sizeof(SAFECase));
    for (int i = 0; i < count; i++) {
        const SAFECase run = safe_fold_runs[i];
        if (run.first > high || run.last < low) continue;
        for (uint32_t point = run.first; point <= run.last && point <= high; point += (uint32_t)run.step) {
            if (point < low) continue;
            for (uint32_t other = safe_fold_next(point); other != point; other = safe_fold_next(other)) {
                safe_letters_add(re, set, other, other);
            }
        }
    }
}

/* Moves `part` into `set`, or the characters that are not in it. */
static inline void safe_letters_move(const SAFERegex* re, SAFELetters* set, SAFELetters* part, bool negative) {
    if (negative) {
        safe_letters_sort(part);
        safe_letters_inverse(re, set, part);
    } else {
        for (int i = 0; i < part->size; i++) safe_letters_add(re, set, part->spans[i].low, part->spans[i].high);
    }
    safe_room_free(part->spans);
}

/* Adds the spans whose first and last characters are in `pairs`. */
static inline void safe_letters_pairs(
        const SAFERegex* re, SAFELetters* set, const char* pairs, int count, bool negative) {
    SAFELetters part = {NULL, 0, 0};
    for (int i = 0; i < count; i++) {
        safe_letters_fold(re, &part, (uint32_t)pairs[2 * i], (uint32_t)pairs[2 * i + 1]);
    }
    safe_letters_move(re, set, &part, negative);
}

/* Adds the class that is here, such as \d or \pL. */
static inline bool safe_regex_named(SAFERegex* re, SAFELetters* set) {
    if (safe_regex_at(re, "\\p") || safe_regex_at(re, "\\P")) {
        const int start = re->position++;
        bool negative = safe_regex_next(re) == 'P';
        if (!safe_regex_more(re)) safe_regex_since(re, SAFE_RE_BAD_CLASS, start);
        int begin = re->position, end;
        if (safe_regex_next(re) == '{') {
            begin = re->position;
            end = safe_regex_seek(re, "}", begin);
            re->position = end < 0 ? re->length : end + 1;
            if (end < 0) safe_regex_since(re, SAFE_RE_BAD_CLASS, start);
        } else {
            end = re->position;
        }
        if (begin < end && re->pattern[begin] == '^') {
            negative = !negative;
            begin++;
        }
        const char* name = re->pattern + begin;
        const size_t size = (size_t)(end - begin);
        SAFELetters part = {NULL, 0, 0};
        if (size == 3 && memcmp(name, "Any", 3) == 0) safe_letters_add(re, &part, 0, 0x10FFFF);
        const int count = (int)(sizeof(safe_alphabets) / sizeof(SAFEAlphabet));
        for (int i = 0; i < count; i++) {
            const SAFEAlphabet* known = &safe_alphabets[i];
            /* A category also belongs to the one with its first letter. */
            const bool same = strlen(known->name) == size && memcmp(known->name, name, size) == 0;
            if (!same && !(size == 1 && strlen(known->name) == 2 && known->name[0] == *name)) continue;
            for (int k = 0; k < known->count; k++) {
                const SAFESpan span = safe_alphabet_spans[known->start + k];
                safe_letters_fold(re, &part, span.low, span.high);
            }
        }
        if (part.size == 0) safe_regex_since(re, SAFE_RE_BAD_CLASS, start);
        safe_letters_move(re, set, &part, negative);
        return true;
    }
    if (!safe_regex_at(re, "\\") || re->position + 1 == re->length) return false;
    const char letter = re->pattern[re->position + 1];
    switch (letter) {
        case 'd': case 'D': safe_letters_pairs(re, set, "09", 1, letter < 'a'); break;
        case 's': case 'S': safe_letters_pairs(re, set, "\t\n\f\r  ", 3, letter < 'a'); break;
        case 'w': case 'W': safe_letters_pairs(re, set, "09AZ__az", 4, letter < 'a'); break;
        default: return false;
    }
    re->position += 2;
    return true;
}

/* Takes over `set` as a step. */
static inline void safe_regex_class(SAFERegex* re, SAFELetters* set, bool negative) {
    const int start = re->spans.size;
    safe_letters_sort(set);
    safe_letters_move(re, &re->spans, set, negative);
    safe_regex_add(re, SAFE_RE_CLASS, start, re->spans.size - start);
}

static inline void safe_regex_literal(SAFERegex* re, int point) {
    SAFELetters set = {NULL, 0, 0};
    if (re->flags & SAFE_RE_FOLD) safe_letters_fold(re, &set, (uint32_t)point, (uint32_t)point);
    if (set.size > 1) {
        safe_regex_class(re, &set, false);
    } else {
        safe_room_free(set.spans);
        safe_regex_add(re, SAFE_RE_RANGE, point, point);
    }
}

/* Reads a class in square brackets, after the first. */
static inline void safe_regex_characters(SAFERegex* re, int start) {
    static const struct { const char* name; const char* pairs; int count; } classes[] = {
        {"alnum", "09AZaz", 3}, {"alpha", "AZaz", 2}, {"ascii", "\0\177", 1}, {"blank", "\t\t  ", 2},
        {"cntrl", "\0\037\177\177", 2}, {"digit", "09", 1}, {"graph", "!~", 1}, {"lower", "az", 1},
        {"print", " ~", 1}, {"punct", "!/:@[`{~", 4}, {"space", "\t\r  ", 2}, {"upper", "AZ", 1},
        {"word", "09AZ__az", 4}, {"xdigit", "09AFaf", 3}};
    SAFELetters set = {NULL, 0, 0};
    const bool negative = safe_regex_take(re, "^");
    for (bool first = true; first || !safe_regex_at(re, "]"); first = false) {
        if (!safe_regex_more(re)) safe_regex_since(re, "Invalid regex pattern: missing ]: ", start);
        const int begin = re->position;
        const int end = safe_regex_at(re, "[:") ? safe_regex_seek(re, ":]", begin + 2) : -1;
        if (end >= 0) {
            re->position = end + 2;
            const bool inverse = re->pattern[begin + 2] == '^';
            const char* name = re->pattern + begin + (inverse ? 3 : 2);
            const size_t size = (size_t)(re->pattern + end - name);
            size_t i = 0;
            const size_t count = sizeof(classes) / sizeof(classes[0]);
            while (i < count && (strlen(classes[i].name) != size || memcmp(classes[i].name, name, size))) i++;
            if (i == count) safe_regex_since(re, SAFE_RE_BAD_CLASS, begin);
            else safe_letters_pairs(re, &set, classes[i].pairs, classes[i].count, inverse);
            continue;
        }
        if (safe_regex_named(re, &set)) continue;
        const int low = safe_regex_at(re, "\\") ? safe_regex_escape(re) : safe_regex_next(re);
        int high = low;
        if (safe_regex_at(re, "-") && !safe_regex_at(re, "-]") && re->position + 1 < re->length) {
            re->position++;
            high = safe_regex_at(re, "\\") ? safe_regex_escape(re) : safe_regex_next(re);
            if (high < low) safe_regex_since(re, SAFE_RE_BAD_CLASS, begin);
        }
        safe_letters_fold(re, &set, (uint32_t)low, (uint32_t)high);
    }
    re->position++;
    safe_regex_class(re, &set, negative);
}

/* ===== Groups and repetitions ===== */

static inline SAFEPart safe_regex_alternatives(SAFERegex* re);

/* Reads flags. Returns true if they are for the rest of the group, and not for a part of it. */
static inline bool safe_regex_flags(SAFERegex* re, int start) {
    int result = re->flags;
    bool remove = false, some = false;
    while (safe_regex_more(re)) {
        const int letter = safe_regex_next(re);
        const int flag = letter == 'i' ? SAFE_RE_FOLD : letter == 'm' ? SAFE_RE_LINES
            : letter == 's' ? SAFE_RE_DOT : letter == 'U' ? SAFE_RE_UNGREEDY : 0;
        if (flag) {
            some = true;
            result = remove ? result & ~flag : result | flag;
        } else if (letter == '-' && !remove) {
            remove = true;
            some = false;
        } else if ((letter == ':' || letter == ')') && (some || !remove)) {
            re->flags = result;
            return letter == ')';
        } else {
            break;
        }
    }
    safe_regex_since(re, SAFE_RE_BAD_FLAGS, start);
    return false;
}

/* Reads the name of a group, from its opening bracket. */
static inline void safe_regex_name(SAFERegex* re, int start) {
    const int begin = ++re->position;
    while (safe_regex_more(re) && safe_regex_word((unsigned char)re->pattern[re->position])) re->position++;
    if (re->position == begin || !safe_regex_take(re, ">")) {
        const int end = safe_regex_seek(re, ">", begin);
        re->position = end < 0 ? re->length : end + 1;
        safe_regex_since(re, "Invalid regex pattern: invalid named capture group: ", start);
    }
}

/* Returns false if this only sets flags. */
static inline bool safe_regex_group(SAFERegex* re, int start, SAFEPart* part) {
    const int outer = re->flags;
    int number = 0;
    if (safe_regex_take(re, "?")) {
        const int left = re->length - re->position;
        if ((safe_regex_at(re, "P<") && left > 2)
                || (safe_regex_at(re, "<") && left > 1 && !safe_regex_at(re, "<=") && !safe_regex_at(re, "<!"))) {
            safe_regex_take(re, "P");
            safe_regex_name(re, start);
            number = ++re->groups;
        } else if (safe_regex_take(re, "<=") || safe_regex_take(re, "<!")) {
            safe_regex_since(re, SAFE_RE_BAD_FLAGS, start);
        } else if (safe_regex_flags(re, start)) {
            return false;
        }
    } else {
        number = ++re->groups;
    }
    if (++re->depth > SAFE_RE_DEPTH) {
        safe_regex_whole(re, "Invalid regex pattern: expression nests too deeply: ");
    }
    if (number > 0) safe_regex_add(re, SAFE_RE_SAVE, 2 * number, 0);
    *part = safe_regex_alternatives(re);
    if (!safe_regex_take(re, ")")) safe_regex_whole(re, "Invalid regex pattern: missing ): ");
    if (number > 0) safe_regex_add(re, SAFE_RE_SAVE, 2 * number + 1, 0);
    re->depth--;
    re->flags = outer;
    return true;
}

/* One part of a sequence. Returns false if it only sets flags. */
static inline bool safe_regex_part(SAFERegex* re, SAFEPart* part) {
    const int start = re->position, point = safe_regex_next(re);
    int kind = -1;
    SAFELetters set = {NULL, 0, 0};
    *part = (SAFEPart){false, 1};
    switch (point) {
        case '(': return safe_regex_group(re, start, part);
        case '[': safe_regex_characters(re, start); return true;
        case '.':
            if (re->flags & SAFE_RE_DOT) {
                safe_regex_add(re, SAFE_RE_RANGE, 0, 0x10FFFF);
            } else {
                safe_letters_add(re, &set, '\n', '\n');
                safe_regex_class(re, &set, true);
            }
            return true;
        case '^': kind = re->flags & SAFE_RE_LINES ? SAFE_RE_LINE_START : SAFE_RE_TEXT_START; break;
        case '$': kind = re->flags & SAFE_RE_LINES ? SAFE_RE_LINE_END : SAFE_RE_TEXT_END; break;
        case '\\':
            if (safe_regex_take(re, "b")) kind = SAFE_RE_WORD;
            else if (safe_regex_take(re, "B")) kind = SAFE_RE_NO_WORD;
            else if (safe_regex_take(re, "A")) kind = SAFE_RE_TEXT_START;
            else if (safe_regex_take(re, "z")) kind = SAFE_RE_TEXT_END;
            if (kind >= 0) break;
            re->position = start;
            if (safe_regex_named(re, &set)) safe_regex_class(re, &set, false);
            else safe_regex_literal(re, safe_regex_escape(re));
            return true;
        default: safe_regex_literal(re, point); return true;
    }
    safe_regex_add(re, kind, 0, 0);
    part->empty = true;
    return true;
}

static inline int safe_regex_number(SAFERegex* re) {
    const int start = re->position;
    int value = 0;
    while (safe_regex_more(re) && re->pattern[re->position] >= '0' && re->pattern[re->position] <= '9') {
        if (value >= 100000000) return -1;
        value = value * 10 + re->pattern[re->position++] - '0';
    }
    const int size = re->position - start;
    return size == 0 || (size > 1 && re->pattern[start] == '0') ? -1 : value;
}

/* Reads a repetition: how often at least and at most, or -1 without a limit. */
static inline bool safe_regex_repetition(SAFERegex* re, int* least, int* most) {
    *least = 0;
    *most = -1;
    if (safe_regex_take(re, "*")) return true;
    if (safe_regex_take(re, "+")) return *least = 1;
    if (safe_regex_take(re, "?")) return *most = 1;
    const int start = re->position;
    if (safe_regex_take(re, "{") && (*least = safe_regex_number(re)) >= 0) {
        *most = *least;
        if (safe_regex_take(re, "}")) return true;
        if (safe_regex_take(re, ",")) {
            *most = -1;
            if (safe_regex_take(re, "}")) return true;
            if ((*most = safe_regex_number(re)) >= 0 && safe_regex_take(re, "}")) return true;
        }
    }
    re->position = start; /* a brace without numbers is a character */
    return false;
}

/* Repeats the steps from `start`. */
static inline SAFEPart safe_regex_repeat(
        SAFERegex* re, int start, SAFEPart part, int least, int most, bool greedy, int begin) {
    /* The operators *, + and ? do not count. */
    const bool counted = re->pattern[begin] == '{';
    const int factor = !counted ? 1 : most >= 0 ? most : least > 1 ? least : 1;
    if (most != 0 && part.load * factor > SAFE_RE_REPEATS) safe_regex_since(re, SAFE_RE_BAD_SIZE, begin);
    const int size = re->size - start;
    SAFEStep* body = (SAFEStep*)safe_room(NULL, 0, (size_t)(size + 1) * sizeof(SAFEStep));
    if (size > 0) memcpy(body, re->steps + start, (size_t)size * sizeof(SAFEStep));
    re->size = start;
    for (int i = 0; i < (most < 0 ? least - 1 : least); i++) safe_regex_copy(re, body, size);
    if (most < 0) {
        if (least == 0) safe_regex_split(re, 1, size + 2, greedy);
        safe_regex_copy(re, body, size);
        /* A body that can be empty needs (x+)?, or its empty match would come too early. */
        if (least == 0 && !part.empty) safe_regex_add(re, SAFE_RE_JUMP, -(size + 1), 0);
        else safe_regex_split(re, -size, 1, greedy);
    } else {
        for (int left = most - least; left > 0; left--) {
            safe_regex_split(re, 1, left * (size + 1), greedy);
            safe_regex_copy(re, body, size);
        }
    }
    safe_room_free(body);
    return (SAFEPart){part.empty || least == 0, most == 0 ? 1 : part.load * factor};
}

static inline SAFEPart safe_regex_sequence(SAFERegex* re) {
    SAFEPart whole = {true, 1}, last = {true, 1};
    int start = -1;      /* of the last part, which a repetition applies to */
    int repetition = -1; /* where the last one is in the pattern, if nothing follows it */
    bool quoted = false;
    while (safe_regex_more(re)) {
        const int begin = re->position;
        if (quoted) {
            if (safe_regex_take(re, "\\E")) {
                quoted = false;
                continue;
            }
        } else {
            if (safe_regex_at(re, "|") || safe_regex_at(re, ")")) break;
            if (safe_regex_take(re, "\\Q")) {
                quoted = true;
                repetition = -1;
                continue;
            }
            int least, most;
            if (safe_regex_repetition(re, &least, &most)) {
                const bool greedy = !safe_regex_take(re, "?");
                if (repetition >= 0) {
                    safe_regex_since(re, "Invalid regex pattern: bad repetition operator: ", repetition);
                }
                if (least > SAFE_RE_REPEATS || most > SAFE_RE_REPEATS || (most >= 0 && most < least)) {
                    safe_regex_since(re, SAFE_RE_BAD_SIZE, begin);
                }
                if (start < 0) {
                    safe_regex_since(
                        re, "Invalid regex pattern: no argument for repetition operator: ", begin);
                }
                last = safe_regex_repeat(
                    re, start, last, least, most, greedy == !(re->flags & SAFE_RE_UNGREEDY), begin);
                repetition = begin;
                continue;
            }
            repetition = -1;
        }
        const int place = re->size;
        SAFEPart part = {false, 1};
        if (quoted) safe_regex_literal(re, safe_regex_next(re));
        else if (!safe_regex_part(re, &part)) continue; /* flags only */
        whole.empty &= last.empty;
        if (last.load > whole.load) whole.load = last.load;
        last = part;
        start = place;
    }
    return (SAFEPart){whole.empty && last.empty, last.load > whole.load ? last.load : whole.load};
}

static inline SAFEPart safe_regex_alternatives(SAFERegex* re) {
    SAFEPart whole = {false, 1};
    int jump = -1; /* the last jump to the end, whose second number is the one before it */
    while (true) {
        const int start = re->size;
        const SAFEPart part = safe_regex_sequence(re);
        whole.empty |= part.empty;
        if (part.load > whole.load) whole.load = part.load;
        if (!safe_regex_take(re, "|")) break;
        safe_regex_grow(re, 2);
        memmove(re->steps + start + 1, re->steps + start, (size_t)(re->size - start) * sizeof(SAFEStep));
        re->steps[start] = (SAFEStep){SAFE_RE_SPLIT, 1, re->size + 2 - start};
        re->size++;
        safe_regex_add(re, SAFE_RE_JUMP, 0, jump);
        jump = re->size - 1;
    }
    while (jump >= 0) {
        const int before = re->steps[jump].second;
        re->steps[jump] = (SAFEStep){SAFE_RE_JUMP, re->size - jump, 0};
        jump = before;
    }
    return whole;
}

/* ===== Search ===== */

typedef struct {
    SAFERegex regex;
    const char* text;
    int length, slots, limit;
    int64_t count;
    /* The threads at one place of the text, in order: the step where each waits, and its borders. */
    int *threads, *borders, size;
    int *others, *spare;
    int *seen, round; /* the last round that has reached a step */
    int *stack;
    int *found, *fresh;
    int from, end; /* where the next search starts, and the end of the last match */
} SAFESearch;

/* Only with `captures`, the matches have the borders of the groups. */
static inline SAFESearch safe_regex_open(
        const char* text, int length, const char* pattern, int size, bool captures, int limit) {
    SAFESearch s;
    memset(&s, 0, sizeof(s));
    s.regex.pattern = pattern;
    s.regex.length = size;
    safe_regex_alternatives(&s.regex);
    if (safe_regex_more(&s.regex)) safe_regex_whole(&s.regex, "Invalid regex pattern: unexpected ): ");
    safe_regex_add(&s.regex, SAFE_RE_MATCH, 0, 0);
    const size_t steps = (size_t)s.regex.size;
    if (steps * (size_t)(s.regex.groups + 1) > SAFE_RE_PLACES) safe_regex_whole(&s.regex, SAFE_RE_LARGE);
    s.text = text;
    s.length = length;
    s.limit = limit;
    s.end = -1;
    s.slots = captures ? 2 * s.regex.groups + 2 : 2;
    const size_t places = steps * (size_t)s.slots;
    int* room = (int*)safe_room(NULL, 0, (2 * places + 6 * steps + 1 + 2 * (size_t)s.slots) * sizeof(int));
    s.threads = room;
    s.others = s.threads + steps;
    s.seen = s.others + steps;
    s.stack = s.seen + steps;
    s.found = s.stack + 3 * steps + 1;
    s.fresh = s.found + s.slots;
    s.borders = s.fresh + s.slots;
    s.spare = s.borders + places;
    memset(s.seen, 0, steps * sizeof(int));
    return s;
}

static inline void safe_regex_close(SAFESearch* s) {
    safe_room_free(s->threads < s->others ? s->threads : s->others);
    safe_room_free(s->regex.steps);
    safe_room_free(s->regex.spans.spans);
}

static inline bool safe_regex_holds(const SAFESearch* s, int kind, int at) {
    const bool start = at == 0, end = at == s->length;
    switch (kind) {
        case SAFE_RE_TEXT_START: return start;
        case SAFE_RE_TEXT_END: return end;
        case SAFE_RE_LINE_START: return start || s->text[at - 1] == '\n';
        case SAFE_RE_LINE_END: return end || s->text[at] == '\n';
        default: {
            const bool before = !start && safe_regex_word((unsigned char)s->text[at - 1]);
            const bool after = !end && safe_regex_word((unsigned char)s->text[at]);
            return (before != after) == (kind == SAFE_RE_WORD);
        }
    }
}

static inline void safe_regex_budget(int limit) {
    char digits[12];
    int start = 12;
    for (int left = limit; left > 0; left /= 10) digits[--start] = (char)('0' + left % 10);
    safe_regex_fail("Regex evaluation exceeded the ", digits + start, 12 - start, "-step budget");
}

/* Follows a thread to all steps that wait for a character. Changes `places`. */
static inline void safe_regex_visit(SAFESearch* s, int start, int* places, int at) {
    int* stack = s->stack;
    int top = 0;
    stack[top++] = start;
    while (top > 0) {
        const int index = stack[--top];
        if (index < 0) { /* the border of a group gets its old value */
            places[~index] = stack[--top];
            continue;
        }
        if (s->seen[index] == s->round) continue;
        s->seen[index] = s->round;
        if (++s->count > s->limit) safe_regex_budget(s->limit);
        const SAFEStep step = s->regex.steps[index];
        switch (step.kind) {
            case SAFE_RE_JUMP: stack[top++] = index + step.first; break;
            case SAFE_RE_SPLIT:
                stack[top++] = index + step.second;
                stack[top++] = index + step.first;
                break;
            case SAFE_RE_SAVE:
                if (step.first < s->slots) {
                    stack[top++] = places[step.first];
                    stack[top++] = ~step.first;
                    places[step.first] = at;
                }
                stack[top++] = index + 1;
                break;
            case SAFE_RE_RANGE: case SAFE_RE_CLASS: case SAFE_RE_MATCH:
                s->threads[s->size] = index;
                memcpy(s->borders + (size_t)s->size++ * (size_t)s->slots, places,
                    (size_t)s->slots * sizeof(int));
                break;
            default:
                if (safe_regex_holds(s, step.kind, at)) stack[top++] = index + 1;
        }
    }
}

static inline bool safe_regex_accepts(const SAFESearch* s, SAFEStep step, int point) {
    if (step.kind == SAFE_RE_RANGE) return point >= step.first && point <= step.second;
    if (point < 0) return false;
    int low = step.first, high = low + step.second;
    while (low < high) {
        const int middle = (low + high) / 2;
        const SAFESpan span = s->regex.spans.spans[middle];
        if ((uint32_t)point < span.low) high = middle;
        else if ((uint32_t)point > span.high) low = middle + 1;
        else return true;
    }
    return false;
}

/*
 * Finds the first match that starts at `from` or later. `found` then has the start and the end of
 * the match and of each group. A group that takes no part has -1.
 */
static inline bool safe_regex_find(SAFESearch* s, int from) {
    bool found = false;
    s->size = 0;
    s->round++;
    for (int at = from;;) {
        if (!found) {
            for (int i = 0; i < s->slots; i++) s->fresh[i] = -1;
            s->fresh[0] = at;
            safe_regex_visit(s, 0, s->fresh, at);
        }
        const bool last = at == s->length;
        if (s->size == 0 && (found || last)) return found;
        const int point = last ? -1 : (int)safe_utf8_read(s->text + at);
        const int after = last ? at : at + safe_utf8_size(s->text[at]);

        int *waiting = s->threads, *places = s->borders;
        const int total = s->size;
        s->threads = s->others;
        s->borders = s->spare;
        s->others = waiting;
        s->spare = places;
        s->size = 0;
        s->round++;
        for (int i = 0; i < total; i++, places += s->slots) {
            const SAFEStep step = s->regex.steps[waiting[i]];
            if (step.kind == SAFE_RE_MATCH) {
                memcpy(s->found, places, (size_t)s->slots * sizeof(int));
                s->found[1] = at;
                found = true;
                break; /* the other threads have a lower priority */
            }
            if (safe_regex_accepts(s, step, point)) safe_regex_visit(s, waiting[i] + 1, places, after);
        }
        if (last) return found;
        at = after;
    }
}

/* The next match from left to right. An empty match directly after another match does not count. */
static inline bool safe_regex_step(SAFESearch* s) {
    while (safe_regex_find(s, s->from)) {
        const bool empty = s->found[0] == s->found[1];
        if (!empty || s->found[0] != s->end) {
            s->from = s->end = s->found[1];
            return true;
        }
        if (s->end == s->length) return false;
        s->from = s->end + safe_utf8_size(s->text[s->end]);
    }
    return false;
}

/*
 * Reads the next piece of a replacement: $1 is the first group, and a backslash makes the next
 * character plain. Returns the place after it.
 */
static inline int safe_regex_expand(
        const SAFESearch* s, const char* text, int length, int at, const char** piece, int* size) {
    const char letter = text[at++];
    *piece = text + at - 1;
    *size = 1;
    if (letter == '\\') {
        if (at == length) safe_regex_fail("character to be escaped is missing", "", 0, "");
        *piece = text + at++;
    } else if (letter == '$') {
        if (at == length) safe_regex_fail("Illegal group reference: group index is missing", "", 0, "");
        if (text[at] < '0' || text[at] > '9') safe_regex_fail("Illegal group reference", "", 0, "");
        int group = text[at++] - '0';
        if (group > s->regex.groups) safe_regex_fail("No group ", text + at - 1, 1, "");
        /* More digits belong to the number as long as there is such a group. */
        while (at < length && text[at] >= '0' && text[at] <= '9'
                && group * 10 + text[at] - '0' <= s->regex.groups) {
            group = group * 10 + text[at++] - '0';
        }
        *piece = s->text + s->found[2 * group];
        *size = s->found[2 * group] < 0 ? 0 : s->found[2 * group + 1] - s->found[2 * group];
    }
    return at;
}

#endif
