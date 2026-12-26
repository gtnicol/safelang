/* Cycle collector scenarios that no well-typed SAFE program is known to construct. */
#include "safe_runtime.h"

static SAFEList* node(void) { return safe_list_new_typed(SAFE_KIND_LIST); }

static void expect(const char* name, size_t expected) {
    safe_gc_collected = 0;
    safe_collect_cycles();
    printf("%s %d\n", name, safe_gc_collected == expected);
}

int main(void) {
    /* Two garbage cycles with a link from the later root to the earlier one. */
    SAFEList* a = node();
    SAFEList* b = node();
    safe_list_append(a, a);
    safe_list_append(b, b);
    safe_list_append(b, a);
    safe_release(a);
    safe_release(b);
    expect("linked", 2);

    /* A child shared by two garbage cycles. */
    SAFEList* shared = node();
    a = node();
    b = node();
    safe_list_append(a, a);
    safe_list_append(a, shared);
    safe_list_append(b, b);
    safe_list_append(b, shared);
    safe_release(shared);
    safe_release(a);
    safe_release(b);
    expect("shared", 3);

    /* A released root and a garbage cycle holding the same child. */
    shared = node();
    a = node();
    safe_list_append(a, a);
    safe_list_append(a, shared);
    SAFEList* dead = node();
    safe_list_append(dead, shared);
    safe_release(shared);
    safe_release(a);
    safe_retain(dead);
    safe_release(dead);
    safe_release(dead);
    expect("released", 1);
    expect("remainder", 0);

    /* A live object reachable from garbage survives. */
    SAFEList* live = node();
    a = node();
    safe_list_append(a, a);
    safe_list_append(a, live);
    safe_release(a);
    expect("live", 1);
    printf("count %d\n", (int)safe_rc_count(safe_header(live)));
    safe_release(live);

    /* A long cycle must not exhaust the C stack. */
    SAFEList* first = node();
    SAFEList* last = first;
    for (int i = 1; i < 1000000; i++) {
        SAFEList* next = node();
        safe_list_append(next, last);
        safe_release(last);
        last = next;
    }
    safe_list_append(first, last);
    safe_release(last);
    expect("deep", 1000000);

    /* A closure whose last of 18 captures leads back to it. */
    void** captures = (void**)safe_alloc(18 * sizeof(void*), SAFE_KIND_RAW, 0);
    for (int i = 0; i < 18; i++) captures[i] = node();
    a = (SAFEList*)captures[17];
    SAFEClosure* closure = safe_closure_box(safe_closure_new_meta(NULL, captures, 0, 18));
    safe_header(a)->meta = SAFE_KIND_CLOSURE;
    safe_list_append(a, closure);
    safe_release(closure);
    expect("captured", 20);
    return 0;
}
