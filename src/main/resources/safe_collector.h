/*
 * The cycle collector for the runtimes for C and WebAssembly (Bacon-Rajan synchronous trial deletion).
 *
 * Reference counting alone leaks cycles (a.next=b; b.next=a). safe_release passes a container that lost a reference to
 * safe_collect_possible_root. When the buffer is full, and at the end of the program, safe_collect_cycles finds the
 * containers that only refer to each other.
 *
 * The file that includes this one defines:
 *   safe_cyclic(header)          can the block be a part of a cycle?
 *   safe_children(body, visit)   calls visit for every counted block that this one refers to
 *   safe_free_buffers(body)      frees the memory that belongs to a block, without its children
 */
#ifndef SAFE_COLLECTOR_H
#define SAFE_COLLECTOR_H

/* Possible-roots buffer. */
static void** safe_roots = NULL;
static size_t safe_roots_len = 0;
static size_t safe_roots_cap = 0;
#ifndef SAFE_GC_THRESHOLD
#define SAFE_GC_THRESHOLD 1024
#endif

static inline void safe_collect_possible_root(void* body) {
    SAFEHeader* hdr = safe_header(body);
    if (hdr->refs == SAFE_REFS_IMMORTAL) return;
    if (!safe_cyclic(hdr)) return;
    if (safe_rc_color(hdr) == SAFE_COLOR_PURPLE) return; /* already a candidate */
    safe_rc_set_color(hdr, SAFE_COLOR_PURPLE);
    if (!safe_rc_buffered(hdr)) {
        safe_rc_set_buffered(hdr, 1);
        if (safe_roots_len == safe_roots_cap) {
            size_t ncap = safe_roots_cap ? safe_roots_cap * 2 : 256;
            safe_roots = (void**)safe_xrealloc(safe_roots, ncap * sizeof(void*));
            safe_roots_cap = ncap;
        }
        safe_roots[safe_roots_len++] = body;
        if (safe_roots_len >= SAFE_GC_THRESHOLD) safe_collect_cycles();
    }
}

/* Growable list of blocks. The passes use one as an explicit stack, because a
 * long chain of objects would exhaust the C stack if they recursed. */
typedef struct {
    void** items;
    size_t length;
    size_t capacity;
} SAFEBlocks;

static SAFEBlocks safe_gc_pending = {0}; /* blocks whose children are still to be visited */

static void safe_blocks_push(SAFEBlocks* blocks, void* body) {
    if (blocks->length == blocks->capacity) {
        blocks->capacity = blocks->capacity ? blocks->capacity * 2 : 256;
        blocks->items = (void**)safe_xrealloc(blocks->items, blocks->capacity * sizeof(void*));
    }
    blocks->items[blocks->length++] = body;
}

/* --- Trial-deletion passes --- */
static void safe_gc_push(void* child) {
    if (child && safe_header(child)->refs != SAFE_REFS_IMMORTAL) safe_blocks_push(&safe_gc_pending, child);
}

static void safe_gc_trial_dec(void* child) {
    if (!child) return;
    SAFEHeader* h = safe_header(child);
    if (h->refs == SAFE_REFS_IMMORTAL) return;
    if (safe_rc_count(h) > 0) safe_rc_set_count(h, safe_rc_count(h) - 1);
    safe_gc_push(child);
}
static void safe_mark_gray(void* root) {
    safe_gc_push(root);
    while (safe_gc_pending.length > 0) {
        void* body = safe_gc_pending.items[--safe_gc_pending.length];
        SAFEHeader* hdr = safe_header(body);
        if (safe_rc_color(hdr) == SAFE_COLOR_GRAY) continue;
        safe_rc_set_color(hdr, SAFE_COLOR_GRAY);
        safe_children(body, safe_gc_trial_dec);
    }
}

static void safe_gc_restore(void* child) {
    if (!child) return;
    SAFEHeader* h = safe_header(child);
    if (h->refs == SAFE_REFS_IMMORTAL) return;
    safe_rc_set_count(h, safe_rc_count(h) + 1);
    if (safe_rc_color(h) != SAFE_COLOR_BLACK) {
        safe_rc_set_color(h, SAFE_COLOR_BLACK);
        safe_gc_push(child);
    }
}
/* Called from safe_scan, so it only drains what it pushed itself. */
static void safe_scan_black(void* root) {
    const size_t base = safe_gc_pending.length;
    safe_rc_set_color(safe_header(root), SAFE_COLOR_BLACK);
    safe_gc_push(root);
    while (safe_gc_pending.length > base) {
        safe_children(safe_gc_pending.items[--safe_gc_pending.length], safe_gc_restore);
    }
}
static void safe_scan(void* root) {
    safe_gc_push(root);
    while (safe_gc_pending.length > 0) {
        void* body = safe_gc_pending.items[--safe_gc_pending.length];
        SAFEHeader* hdr = safe_header(body);
        if (safe_rc_color(hdr) != SAFE_COLOR_GRAY) continue;
        if (safe_rc_count(hdr) > 0) {
            safe_scan_black(body);
        } else {
            safe_rc_set_color(hdr, SAFE_COLOR_WHITE);
            safe_children(body, safe_gc_push);
        }
    }
}

/* Count of blocks reclaimed from cycles — for tests / SAFE_HEAP_REPORT. */
static size_t safe_gc_collected = 0;

/* Move the white blocks reachable from root to dead. Nothing is freed here: a
 * later root may still link to a block that an earlier root gathered. */
static void safe_gather_white(void* root, SAFEBlocks* dead) {
    safe_gc_push(root);
    while (safe_gc_pending.length > 0) {
        void* body = safe_gc_pending.items[--safe_gc_pending.length];
        SAFEHeader* hdr = safe_header(body);
        if (safe_rc_color(hdr) != SAFE_COLOR_WHITE) continue;
        safe_rc_set_color(hdr, SAFE_COLOR_BLACK); /* gather each block once */
        safe_blocks_push(dead, body);
        safe_children(body, safe_gc_push);
    }
}

/* Guards against re-entrant collection: disposing a corpse below releases its
 * children, which can re-buffer possible roots and re-hit SAFE_GC_THRESHOLD.
 * A nested safe_collect_cycles would then free objects the outer pass is still
 * iterating — a use-after-free. The nested call becomes a no-op; the freshly
 * buffered roots are collected on the next (non-nested) run. */
static int safe_gc_running = 0;

/* Run the trial-deletion cycle collector over the buffered possible roots. */
static void safe_collect_cycles(void) {
    if (safe_gc_running) return;
    safe_gc_running = 1;
    /* Snapshot the roots and give the global buffer a fresh start, so possible
     * roots buffered by child releases DURING this collection accumulate for the
     * NEXT run instead of mutating (or reallocating) the set we are iterating. */
    void** work = safe_roots;
    size_t work_len = safe_roots_len;
    safe_roots = NULL;
    safe_roots_len = 0;
    safe_roots_cap = 0;

    /* MarkRoots: gray every still-purple, still-referenced root; drop the rest.
     * Corpses that refcounting already reduced to count 0 are set aside. Disposing
     * one now would release children whose counts are under trial deletion. */
    SAFEBlocks corpses = {0};
    size_t kept = 0;
    for (size_t i = 0; i < work_len; i++) {
        void* s = work[i];
        SAFEHeader* h = safe_header(s);
        safe_rc_set_buffered(h, 0);
        if (safe_rc_color(h) == SAFE_COLOR_PURPLE && safe_rc_count(h) > 0) {
            safe_mark_gray(s);
            work[kept++] = s;
        } else if (safe_rc_color(h) == SAFE_COLOR_BLACK && safe_rc_count(h) == 0) {
            safe_blocks_push(&corpses, s);
        }
    }
    work_len = kept;
    /* ScanRoots: restore counts for externally reachable subgraphs (black),
     * leave true garbage white. */
    for (size_t i = 0; i < work_len; i++) safe_scan(work[i]);
    /* CollectRoots: gather every white block, then free them all. */
    SAFEBlocks dead = {0};
    for (size_t i = 0; i < work_len; i++) safe_gather_white(work[i], &dead);
    for (size_t i = 0; i < dead.length; i++) {
        safe_free_buffers(dead.items[i]);
        safe_free_block(dead.items[i]);
    }
    safe_gc_collected += dead.length;
    for (size_t i = 0; i < corpses.length; i++) {
        safe_dispose(corpses.items[i]);
        safe_free_block(corpses.items[i]);
    }
    free(dead.items);
    free(corpses.items);
    free(safe_gc_pending.items);
    safe_gc_pending = (SAFEBlocks){0};
    free(work);
    safe_gc_running = 0;
}

#endif
