/* Prints the result of every binary operator for every pair of values in a small table. */
#include <setjmp.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

static jmp_buf stopped;

/* An operator that stops the program ends only its own line here. */
#define exit(status) longjmp(stopped, status)
#include "safe_runtime.h"

#define COUNT 16

static const char* const operators[] = {
    "+", "-", "*", "/", "%", "&", "|", "^", "<<", ">>", "==", "!=", "<", "<=", ">", ">=", "in"};

static SAFEGeneric apply(const char* name, SAFEGeneric left, SAFEGeneric right) {
    bool result;
    if (!strcmp(name, "<<")) return safe_generic_operate('l', left, right);
    if (!strcmp(name, ">>")) return safe_generic_operate('r', left, right);
    if (!strcmp(name, "==")) result = safe_generic_equals(left, right);
    else if (!strcmp(name, "!=")) result = !safe_generic_equals(left, right);
    else if (!strcmp(name, "<")) result = safe_generic_compare(left, right) < 0;
    else if (!strcmp(name, "<=")) result = safe_generic_compare(left, right) <= 0;
    else if (!strcmp(name, ">")) result = safe_generic_compare(left, right) > 0;
    else if (!strcmp(name, ">=")) result = safe_generic_compare(left, right) >= 0;
    else if (!strcmp(name, "in")) result = safe_generic_in(left, right);
    else return safe_generic_operate(name[0], left, right);
    return safe_generic_of(&safe_type_boolean, (void*)(intptr_t)result);
}

int main(void) {
    static const SAFEType numbers = {
        .tag = SAFE_TYPE_LIST, .kind = SAFE_KIND_LIST, .name = "list<int>", .element = &safe_type_int};
    SAFEList* list = safe_list_new();
    list = safe_list_add(list, safe_generic_of(&safe_type_int, (void*)7));
    const SAFEGeneric values[COUNT] = {
        safe_generic_of(&safe_type_int, (void*)7),
        safe_generic_of(&safe_type_int, (void*)0),
        safe_generic_of(&safe_type_int, (void*)-3),
        safe_generic_of(&safe_type_int, (void*)INT64_MAX),
        safe_generic_of(&safe_type_uint, (void*)5),
        safe_generic_of(&safe_type_uint, (void*)0),
        safe_generic_real(2.5),
        safe_generic_real(0.0),
        safe_generic_real(NAN),
        safe_generic_of(&safe_type_string, SAFE_TEXT("ab")),
        safe_generic_of(&safe_type_string, SAFE_TEXT("b")),
        safe_generic_of(&safe_type_string, SAFE_TEXT("12")),
        safe_generic_of(&safe_type_string, SAFE_TEXT("-4")),
        safe_generic_real(-1e30),
        safe_generic_of(&safe_type_boolean, (void*)1),
        safe_generic_of(&numbers, list)};
    setvbuf(stdout, NULL, _IONBF, 0);
    dup2(STDOUT_FILENO, STDERR_FILENO);
    for (size_t o = 0; o < sizeof(operators) / sizeof(*operators); o++) {
        for (int i = 0; i < COUNT; i++) {
            for (int j = 0; j < COUNT; j++) {
                printf("%s %d %d: ", operators[o], i, j);
                if (!setjmp(stopped)) {
                    printf("%s\n", safe_generic_text(apply(operators[o], values[i], values[j])));
                }
            }
        }
    }
    return 0;
}
