/* Reads lines of an address and the expected answer, and prints the lines whose answer differs. */
#include "safe_runtime.h"

int main(int count, char** arguments) {
    FILE* file = count > 1 ? fopen(arguments[1], "r") : NULL;
    if (!file) return 2;
    char line[256], text[128], expected[16];
    int lines = 0;
    while (fgets(line, sizeof(line), file)) {
        if (line[0] == '#') continue;
        struct sockaddr_in four = {.sin_family = AF_INET};
        struct sockaddr_in6 six = {.sin6_family = AF_INET6};
        const struct sockaddr* address = NULL;
        if (sscanf(line, "%127s %15s", text, expected) != 2) return 3;
        if (inet_pton(AF_INET, text, &four.sin_addr) == 1) address = (struct sockaddr*)&four;
        else if (inet_pton(AF_INET6, text, &six.sin6_addr) == 1) address = (struct sockaddr*)&six;
        else return 4;
        const char* actual = safe_address_refused(address) ? "refused" : "allowed";
        if (strcmp(actual, expected) != 0) printf("%s is %s\n", text, actual);
        lines++;
    }
    fclose(file);
    printf("checked %d", lines);
    return 0;
}
