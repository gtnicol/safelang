/* Reads lines of the expected answer and a URL, and prints the lines whose answer differs. */
#define SAFE_ENABLE_HTTP 1
#include "safe_runtime.h"

int main(int count, char** arguments) {
    FILE* file = count > 1 ? fopen(arguments[1], "r") : NULL;
    if (!file) return 2;
    safe_init_policy_from_env();
    char line[256];
    int lines = 0;
    while (fgets(line, sizeof(line), file)) {
        if (line[0] == '#') continue;
        line[strcspn(line, "\n")] = '\0';
        char* url = strchr(line, ' ');
        *url++ = '\0';
        url = safe_string_new(url);
        CURLU* parsed = safe_check_egress(url);
        const char* actual = parsed ? "allowed" : "refused";
        if (strcmp(actual, line) != 0) printf("%s is %s\n", url, actual);
        curl_url_cleanup(parsed);
        safe_release(url);
        lines++;
    }
    fclose(file);
    printf("checked %d", lines);
    return 0;
}
