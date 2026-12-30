/* Un message pour KornLinux, dans le tube $KORN_BUS : un mot puis le nom de l'écran, « texte :1 ». */
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

static void tell(const char *what) {
    const char *bus = getenv("KORN_BUS"), *display = getenv("DISPLAY");
    /* Sans lecteur, open échoue au lieu de bloquer le logiciel. */
    int fd = bus && display ? open(bus, O_WRONLY | O_NONBLOCK | O_CLOEXEC) : -1;
    if (fd < 0) return;
    char line[64];
    int length = snprintf(line, sizeof line, "%s %s\n", what, display);
    if (length >= (int) sizeof line || write(fd, line, length) != length) fprintf(stderr, "KornLinux : message perdu\n");
    close(fd);
}
