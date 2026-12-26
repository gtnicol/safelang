/* Runs the program named by the first argument and prints the most memory it used. */
#include <stdio.h>
#include <sys/resource.h>
#include <sys/wait.h>
#include <unistd.h>

int main(int count, char** arguments) {
    (void)count;
    if (fork() == 0) {
        execv(arguments[1], arguments + 1);
        _exit(127);
    }
    int status = 0;
    struct rusage usage;
    wait(&status);
    getrusage(RUSAGE_CHILDREN, &usage);
    printf("peak %ld\n", usage.ru_maxrss);
    return WIFEXITED(status) ? WEXITSTATUS(status) : 1;
}
