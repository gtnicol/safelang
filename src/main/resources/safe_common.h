/*
 * What the runtimes for C and WebAssembly share, so that both give the results of the Java targets.
 * Nothing here allocates memory or stops the program.
 */
#ifndef SAFE_COMMON_H
#define SAFE_COMMON_H

#include <stdbool.h>
#include <stdint.h>
#include <string.h>

#include "safe_math.h"
#include "safe_unicode.h"

/* ===== Rounding to an int, like Java: NaN gives 0, and too large values the largest int ===== */

static inline int64_t safe_whole(double value) {
    if (value != value) return 0;
    if (value >= 9223372036854775807.0) return INT64_MAX;
    return value <= -9223372036854775808.0 ? INT64_MIN : (int64_t)value;
}

static inline int64_t safe_floor(double value) { return safe_whole(__builtin_floor(value)); }
static inline int64_t safe_ceil(double value) { return safe_whole(__builtin_ceil(value)); }

/* Halves go up. */
static inline int64_t safe_round(double value) {
    const double floor = __builtin_floor(value);
    return safe_whole(value - floor >= 0.5 ? floor + 1.0 : floor);
}

/* ===== Random numbers: the algorithm of java.util.Random ===== */

static uint64_t safe_random_state;
static bool safe_random_ready;

static inline void safe_random_seed(int64_t seed) {
    safe_random_state = ((uint64_t)seed ^ 0x5DEECE66DULL) & ((1ULL << 48) - 1);
    safe_random_ready = true;
}

static inline uint32_t safe_random_bits(int bits) {
    safe_random_state = (safe_random_state * 0x5DEECE66DULL + 0xBULL) & ((1ULL << 48) - 1);
    return (uint32_t)(safe_random_state >> (48 - bits));
}

static inline double safe_random_float(void) {
    const uint64_t high = (uint64_t)safe_random_bits(26) << 27;
    return (double)(high + safe_random_bits(27)) * 0x1.0p-53;
}

static inline uint64_t safe_random_long(void) {
    const uint64_t high = (uint64_t)safe_random_bits(32) << 32;
    return high + (uint64_t)(int64_t)(int32_t)safe_random_bits(32);
}

/* From `low` up to `high`, which is not included. */
static inline int64_t safe_random_between(int64_t low, int64_t high) {
    if (high <= low) return low;
    const uint64_t count = (uint64_t)high - (uint64_t)low, last = count - 1;
    uint64_t value = safe_random_long();
    if ((count & last) == 0) return (int64_t)((value & last) + (uint64_t)low);
    if (count > INT64_MAX) {
        while ((int64_t)value < low || (int64_t)value >= high) value = safe_random_long();
        return (int64_t)value;
    }
    for (;;) {
        const uint64_t half = value >> 1;
        value = half % count;
        if (half + last - value <= INT64_MAX) return (int64_t)(value + (uint64_t)low);
        value = safe_random_long();
    }
}

/* ===== Text in UTF-8 =====
 * A character is a code point. Text has a length and may contain zero bytes. */

/* The size of the character that starts with this byte. */
static inline int safe_utf8_size(char lead) {
    const unsigned char byte = (unsigned char)lead;
    return byte < 0xC0 ? 1 : byte < 0xE0 ? 2 : byte < 0xF0 ? 3 : 4;
}

/* Reads the valid character at `text`. */
static inline uint32_t safe_utf8_read(const char* text) {
    const unsigned char* byte = (const unsigned char*)text;
    switch (safe_utf8_size(*text)) {
        case 1: return byte[0];
        case 2: return (byte[0] & 0x1Fu) << 6 | (byte[1] & 0x3Fu);
        case 3: return (byte[0] & 0x0Fu) << 12 | (byte[1] & 0x3Fu) << 6 | (byte[2] & 0x3Fu);
        default: return (byte[0] & 0x07u) << 18 | (byte[1] & 0x3Fu) << 12 | (byte[2] & 0x3Fu) << 6 | (byte[3] & 0x3Fu);
    }
}

/* Writes a character and returns its size. */
static inline int safe_utf8_write(uint32_t point, char* out) {
    if (point < 0x80) return out[0] = (char)point, 1;
    int size = point < 0x800 ? 2 : point < 0x10000 ? 3 : 4;
    for (int i = size - 1; i > 0; i--, point >>= 6) out[i] = (char)(0x80 | (point & 0x3F));
    out[0] = (char)((size == 2 ? 0xC0 : size == 3 ? 0xE0 : 0xF0) | point);
    return size;
}

/* How many bytes at `text` belong together: a valid character, or, as a negative number, a part of one
 * that cannot be continued, which Java replaces by one U+FFFD. */
static inline int safe_utf8_next(const char* text, int length) {
    const unsigned char* byte = (const unsigned char*)text;
    if (byte[0] < 0x80) return 1;
    if (byte[0] < 0xC2 || byte[0] > 0xF4) return -1;
    const int size = safe_utf8_size(*text);
    if (length < 2) return -1;
    /* No long forms and nothing above U+10FFFF. */
    const unsigned char low = byte[0] == 0xE0 ? 0xA0 : byte[0] == 0xF0 ? 0x90 : 0x80;
    const unsigned char high = byte[0] == 0xF4 ? 0x8F : 0xBF;
    if (byte[1] < low || byte[1] > high) return -1;
    for (int i = 2; i < size; i++) if (i >= length || (byte[i] & 0xC0) != 0x80) return -i;
    return byte[0] == 0xED && byte[1] > 0x9F ? -3 : size; /* half of a surrogate pair */
}

static inline bool safe_utf8_valid(const char* text, int length) {
    for (int i = 0; i < length;) {
        const int size = safe_utf8_next(text + i, length - i);
        if (size < 0) return false;
        i += size;
    }
    return true;
}

/* Copies text and writes U+FFFD for what is not valid. Returns the length of the result, of at most three
 * times the length, or only calculates it if `out` is NULL. */
static inline int64_t safe_utf8_repair(const char* text, int length, char* out) {
    int64_t total = 0;
    for (int i = 0; i < length;) {
        const int size = safe_utf8_next(text + i, length - i);
        if (out) memcpy(out + total, size < 0 ? "\xEF\xBF\xBD" : text + i, (size_t)(size < 0 ? 3 : size));
        total += size < 0 ? 3 : size;
        i += size < 0 ? -size : size;
    }
    return total;
}

/* The number of characters. */
static inline int safe_utf8_count(const char* text, int length) {
    int count = 0;
    for (int i = 0; i < length; i++) count += (text[i] & 0xC0) != 0x80;
    return count;
}

/* Where a program was in texts that are not only ASCII, so that a loop over the characters does not
 * start at the beginning for each. */
typedef struct {
    const char* text;
    int length, count; /* how many characters are in the first `length` bytes */
    int index, offset; /* the character `index` starts at the byte `offset` */
} SAFEPlace;

static SAFEPlace safe_places[8];

static inline SAFEPlace* safe_place(const char* text) {
    return &safe_places[((uintptr_t)text >> 4) % 8];
}

/* To be called when the memory of a text is freed or gets a new text. */
static inline void safe_place_forget(const char* text) {
    SAFEPlace* place = safe_place(text);
    if (place->text == text) place->text = NULL;
}

static inline SAFEPlace* safe_place_find(const char* text, int length) {
    SAFEPlace* place = safe_place(text);
    if (place->text != text || place->length > length) *place = (SAFEPlace){text, 0, 0, 0, 0};
    place->count += safe_utf8_count(text + place->length, length - place->length);
    place->length = length;
    return place;
}

/* The byte where the character `index` starts, from 0 to the number of characters. */
static inline int safe_place_offset(const char* text, int length, int index) {
    SAFEPlace* place = safe_place_find(text, length);
    int at = place->index, offset = place->offset;
    if (index < at / 2) at = 0, offset = 0;
    else if (index > at + (place->count - at) / 2) at = place->count, offset = length;
    for (; at < index; at++) offset += safe_utf8_size(text[offset]);
    for (; at > index; at--) while ((text[--offset] & 0xC0) == 0x80) {}
    place->index = at;
    place->offset = offset;
    return offset;
}

/* The byte where `part` starts in `text`, at `from` or later, or -1. */
static inline int safe_text_find(const char* text, int length, const char* part, int size, int from) {
    if (size == 0) return from <= length ? from : -1;
    for (const int last = length - size; from <= last; from++) {
        const char* found = (const char*)memchr(text + from, part[0], (size_t)(last - from + 1));
        if (!found) return -1;
        from = (int)(found - text);
        if (memcmp(found, part, (size_t)size) == 0) return from;
    }
    return -1;
}

/* In the order of the code points. */
static inline int safe_text_compare(const char* a, int first, const char* b, int second) {
    const int order = memcmp(a, b, (size_t)(first < second ? first : second));
    return order ? order : (first > second) - (first < second);
}

/* Finds the characters of trimmed text: Java removes everything up to the space. */
static inline void safe_text_trim(const char* text, int length, int* start, int* end) {
    *start = 0;
    *end = length;
    while (*end > 0 && (unsigned char)text[*end - 1] <= ' ') --*end;
    while (*start < *end && (unsigned char)text[*start] <= ' ') ++*start;
}

/* The other case of each character by itself. Returns the length, or only calculates it if `out` is NULL. */
static int64_t safe_text_case(const char* text, int length, bool upper, char* out) {
    const SAFECase* runs = upper ? safe_upper_runs : safe_lower_runs;
    const SAFECases* specials = upper ? safe_upper_specials : safe_lower_specials;
    const int count = upper ? sizeof(safe_upper_runs) / sizeof(SAFECase) : sizeof(safe_lower_runs) / sizeof(SAFECase);
    const int others = upper ? sizeof(safe_upper_specials) / sizeof(SAFECases) : sizeof(safe_lower_specials) / sizeof(SAFECases);
    int64_t total = 0;
    char part[4];
    for (int i = 0; i < length; i += safe_utf8_size(text[i])) {
        const char letter = text[i];
        if ((unsigned char)letter < 0x80) {
            const bool change = upper ? letter >= 'a' && letter <= 'z' : letter >= 'A' && letter <= 'Z';
            if (out) out[total] = change ? letter ^ 0x20 : letter;
            total++;
            continue;
        }
        uint32_t points[3] = {safe_utf8_read(text + i), 0, 0};
        int low = 0, high = count;
        while (low < high) {
            const int middle = (low + high) / 2;
            if (runs[middle].last < points[0]) low = middle + 1;
            else high = middle;
        }
        if (low < count && runs[low].first <= points[0] && (points[0] - runs[low].first) % (uint32_t)runs[low].step == 0) {
            points[0] += (uint32_t)runs[low].delta;
        } else {
            for (int k = 0; k < others; k++) {
                if (specials[k].from == points[0]) {
                    memcpy(points, specials[k].to, sizeof(points));
                    break;
                }
            }
        }
        for (int k = 0; k < 3 && (k == 0 || points[k]); k++) {
            const int size = safe_utf8_write(points[k], part);
            if (out) memcpy(out + total, part, (size_t)size);
            total += size;
        }
    }
    return total;
}

/* ===== Text to numbers ===== */

/* The value of an int without anything around it. */
static inline bool safe_parse_int(const char* text, int length, int64_t* result) {
    const bool negative = length > 0 && text[0] == '-';
    int i = length > 0 && (text[0] == '-' || text[0] == '+') ? 1 : 0;
    if (i == length) return false;
    const uint64_t most = negative ? 1ULL << 63 : INT64_MAX;
    uint64_t value = 0;
    for (; i < length; i++) {
        if (text[i] < '0' || text[i] > '9') return false;
        const uint64_t digit = (uint64_t)(text[i] - '0');
        if (value > (most - digit) / 10) return false;
        value = value * 10 + digit;
    }
    *result = (int64_t)(negative ? 0 - value : value);
    return true;
}

#define SAFE_DIGITS 800

typedef struct {
    char digits[SAFE_DIGITS]; /* values from 0 to 9, without leading zeros */
    int length;
    int point; /* how many digits are before the decimal point */
} SAFEDecimal;

/* The decimal digits of `number` * 2^`exponent`, for a number above 0. */
static void safe_decimal(uint64_t number, int exponent, SAFEDecimal* result) {
    uint32_t parts[SAFE_DIGITS / 9 + 1]; /* 9 digits each, the lowest first */
    int count = 0;
    for (; number; number /= 1000000000) parts[count++] = (uint32_t)(number % 1000000000);
    /* For a negative exponent, n / 2^k = n * 5^k / 10^k. */
    const uint32_t base = exponent < 0 ? 5 : 2;
    for (int left = exponent < 0 ? -exponent : exponent; left > 0;) {
        uint32_t factor = 1;
        for (int i = 0; i < 12 && left > 0; i++, left--) factor *= base;
        uint64_t carry = 0;
        for (int i = 0; i < count; i++) {
            carry += (uint64_t)parts[i] * factor;
            parts[i] = (uint32_t)(carry % 1000000000);
            carry /= 1000000000;
        }
        if (carry) parts[count++] = (uint32_t)carry;
    }
    result->length = 0;
    for (int i = count - 1; i >= 0; i--) {
        for (uint32_t place = 100000000; place; place /= 10) {
            const char digit = (char)(parts[i] / place % 10);
            if (digit || result->length) result->digits[result->length++] = digit;
        }
    }
    result->point = result->length + (exponent < 0 ? exponent : 0);
}

static int safe_decimal_compare(const SAFEDecimal* a, const SAFEDecimal* b) {
    if (a->point != b->point) return a->point < b->point ? -1 : 1;
    for (int i = 0; i < a->length || i < b->length; i++) {
        const int x = i < a->length ? a->digits[i] : 0, y = i < b->length ? b->digits[i] : 0;
        if (x != y) return x < y ? -1 : 1;
    }
    return 0;
}

/* Compares a decimal with the number in the middle between the double of `bits` and the next one. */
static int safe_decimal_middle(const SAFEDecimal* value, uint64_t bits) {
    SAFEDecimal middle;
    const int scale = (int)(bits >> 52);
    const uint64_t number = (bits & 0xfffffffffffffULL) | (scale ? 1ULL << 52 : 0);
    safe_decimal(number * 2 + 1, (scale ? scale : 1) - 1076, &middle);
    return safe_decimal_compare(value, &middle);
}

/* The double that is nearest to a decimal above 0. */
static double safe_decimal_value(const SAFEDecimal* value) {
    if (value->point > 310) return __builtin_inf();
    if (value->point < -330) return 0.0;
    /* An estimate from the first 18 digits, which is only a few steps away. */
    uint64_t number = 0;
    int exponent = value->point;
    for (int i = 0; i < 18; i++, exponent--) number = number * 10 + (uint64_t)(i < value->length ? value->digits[i] : 0);
    double estimate = (double)number;
    if (value->length <= 15 && exponent + 18 - value->length >= -22 && exponent + 18 - value->length <= 22) {
        /* Both parts are exact, so there is only one rounding. */
        uint64_t whole = 0;
        for (int i = 0; i < value->length; i++) whole = whole * 10 + (uint64_t)value->digits[i];
        double power = 1.0;
        const int places = exponent + 18 - value->length;
        for (int i = 0; i < (places < 0 ? -places : places); i++) power *= 10.0;
        return places < 0 ? (double)whole / power : (double)whole * power;
    }
    while (exponent != 0) {
        const int step = exponent > 22 ? 22 : exponent < -22 ? -22 : exponent;
        double power = 1.0;
        for (int i = 0; i < (step < 0 ? -step : step); i++) power *= 10.0;
        estimate = step < 0 ? estimate / power : estimate * power;
        exponent -= step;
    }
    const uint64_t infinity = 0x7ffULL << 52;
    uint64_t bits;
    memcpy(&bits, &estimate, sizeof bits);
    for (;;) { /* a value in the middle belongs to the even neighbor */
        if (bits < infinity) {
            const int above = safe_decimal_middle(value, bits);
            if (above > 0 || (above == 0 && (bits & 1))) {
                bits++;
                continue;
            }
        }
        if (bits > 0) {
            const int below = safe_decimal_middle(value, bits - 1);
            if (below < 0 || (below == 0 && (bits & 1))) {
                bits--;
                continue;
            }
        }
        memcpy(&estimate, &bits, sizeof estimate);
        return estimate;
    }
}

/* The value of a float, with spaces around it. */
static inline bool safe_parse_float(const char* text, int length, double* result) {
    int i = 0;
    while (length > 0 && (unsigned char)text[length - 1] <= ' ') length--;
    while (i < length && (unsigned char)text[i] <= ' ') i++;
    const bool negative = i < length && text[i] == '-';
    if (i < length && (text[i] == '-' || text[i] == '+')) i++;
    if (length - i == 3 && memcmp(text + i, "NaN", 3) == 0) {
        *result = __builtin_nan("");
        return true;
    }
    if (length - i == 8 && memcmp(text + i, "Infinity", 8) == 0) {
        *result = negative ? -__builtin_inf() : __builtin_inf();
        return true;
    }
    SAFEDecimal value = {.length = 0, .point = 0};
    bool point = false, digits = false;
    for (; i < length && ((text[i] >= '0' && text[i] <= '9') || (text[i] == '.' && !point)); i++) {
        if (text[i] == '.') {
            point = true;
            continue;
        }
        digits = true;
        const char digit = (char)(text[i] - '0');
        if (digit || value.length) {
            if (value.length < SAFE_DIGITS) value.digits[value.length++] = digit;
            else if (digit) value.digits[SAFE_DIGITS - 1] = 1; /* only shows that there is more */
            if (!point) value.point++;
        } else if (point) {
            value.point--;
        }
    }
    if (!digits) return false;
    if (i < length && (text[i] == 'e' || text[i] == 'E')) {
        i++;
        const bool below = i < length && text[i] == '-';
        if (i < length && (text[i] == '-' || text[i] == '+')) i++;
        if (i == length) return false;
        int exponent = 0;
        for (; i < length && text[i] >= '0' && text[i] <= '9'; i++) {
            if (exponent < 100000000) exponent = exponent * 10 + (text[i] - '0');
        }
        value.point += below ? -exponent : exponent;
    }
    if (i < length) return false;
    const double number = value.length ? safe_decimal_value(&value) : 0.0;
    *result = negative ? -number : number;
    return true;
}

/* ===== Numbers to text ===== */

/* `exact` with `length` digits: the nearest, where a half goes to the even digit, or the next one above. */
static void safe_decimal_round(const SAFEDecimal* exact, int length, bool above, SAFEDecimal* result) {
    result->point = exact->point;
    result->length = length;
    for (int i = 0; i < length; i++) result->digits[i] = i < exact->length ? exact->digits[i] : 0;
    if (length >= exact->length) return;
    if (!above) {
        const char next = exact->digits[length];
        bool half = next == 5;
        for (int i = length + 1; half && i < exact->length; i++) half = exact->digits[i] == 0;
        if (next < 5 || (half && result->digits[length - 1] % 2 == 0)) return;
    }
    int i = length - 1;
    while (i >= 0 && result->digits[i] == 9) result->digits[i--] = 0;
    if (i >= 0) {
        result->digits[i]++;
    } else {
        result->digits[0] = 1;
        result->point++;
    }
}

#define SAFE_FLOAT_TEXT 32

/* Writes the text of Double.toString: the shortest one, of at least 2 digits, that is read as the same
 * value. Returns its length. */
static int safe_float_text(double value, char* text) {
    uint64_t bits;
    memcpy(&bits, &value, sizeof bits);
    const int scale = (int)(bits >> 52 & 0x7ff);
    const uint64_t fraction = bits & 0xfffffffffffffULL;
    int size = 0;
    if (value != value) return memcpy(text, "NaN", 4), 3;
    if (bits >> 63) text[size++] = '-';
    if (scale == 0x7ff) return memcpy(text + size, "Infinity", 9), size + 8;
    if (scale == 0 && fraction == 0) return memcpy(text + size, "0.0", 4), size + 3;

    /* In quarters of the last bit, the texts from 2 below to 2 above give this value. Below a power of two,
     * doubles are twice as close. The limits belong to an even value. */
    const uint64_t number = (scale ? fraction | 1ULL << 52 : fraction) * 4;
    const int exponent = (scale ? scale : 1) - 1075 - 2;
    const int limit = fraction % 2 == 0 ? 0 : -1;
    SAFEDecimal exact, low, high, shortest;
    safe_decimal(number, exponent, &exact);
    safe_decimal(number - (fraction == 0 && scale > 1 ? 1 : 2), exponent, &low);
    safe_decimal(number + 2, exponent, &high);
    for (int step = 4; step < 36; step++) {
        safe_decimal_round(&exact, step / 2, step % 2, &shortest);
        if (safe_decimal_compare(&low, &shortest) <= limit && safe_decimal_compare(&shortest, &high) <= limit) break;
    }
    while (shortest.length > 1 && shortest.digits[shortest.length - 1] == 0) shortest.length--;

    const bool plain = shortest.point > -3 && shortest.point <= 7; /* from 0.001 up to 10 million */
    const int point = plain ? shortest.point : 1;
    for (int i = point < 1 ? point - 1 : 0; i < point || i <= shortest.length - 1 || i == point; i++) {
        if (i == point) text[size++] = '.';
        text[size++] = (char)('0' + (i >= 0 && i < shortest.length ? shortest.digits[i] : 0));
    }
    if (!plain) {
        int power = shortest.point - 1;
        text[size++] = 'E';
        if (power < 0) {
            text[size++] = '-';
            power = -power;
        }
        if (power >= 100) text[size++] = (char)('0' + power / 100);
        if (power >= 10) text[size++] = (char)('0' + power / 10 % 10);
        text[size++] = (char)('0' + power % 10);
    }
    text[size] = '\0';
    return size;
}

/* ===== Sorting, which keeps the order of equal elements ===== */

/* `room` has space for as many elements. */
static void safe_sort_part(char* items, char* room, size_t count, size_t size, int (*compare)(const void*, const void*)) {
    if (count < 2) return;
    const size_t half = count / 2;
    char *left = items, *middle = items + half * size, *right = middle, *end = items + count * size;
    safe_sort_part(items, room, half, size, compare);
    safe_sort_part(middle, room, count - half, size, compare);
    if (compare(middle - size, middle) <= 0) return;
    for (char* out = room; out < room + count * size; out += size) {
        const bool first = right == end || (left < middle && compare(left, right) <= 0);
        memcpy(out, first ? left : right, size);
        if (first) left += size; else right += size;
    }
    memcpy(items, room, count * size);
}

#endif
