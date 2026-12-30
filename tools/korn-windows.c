/* Surveille les fenêtres d'un logiciel : KornLinux n'a pas de barre des tâches, et sans fenêtre l'écran resterait noir.
 * « reduit :1 » : le logiciel a demandé de réduire sa fenêtre. « ferme :1 » : sa dernière fenêtre vient de partir ;
 * « vide :1 » : aucune autre n'a suivi. « fenetre :1 » : une est revenue. */
#include <X11/Xatom.h>
#include <X11/Xlib.h>
#include <X11/Xutil.h>
#include <poll.h>
#include <time.h>
#include "korn-bus.h"

static Display *display;
static Atom clients, state, active, type, normal, change;

/* Une fenêtre peut disparaître pendant qu'on la lit. */
static int ignore(Display *d, XErrorEvent *e) { return 0; }

/* Lit la propriété [name] ; [count] vaut zéro si elle n'existe pas. À libérer avec XFree. */
static unsigned long *read_property(Window window, Atom name, unsigned long *count) {
    Atom actual; int format; unsigned long left; unsigned char *data = NULL;
    *count = 0;
    if (XGetWindowProperty(display, window, name, 0, 1024, False, AnyPropertyType, &actual, &format, count, &left, &data) != Success || format != 32) *count = 0;
    return (unsigned long *) data;
}

static int first_is(Window window, Atom name, unsigned long value, int missing) {
    unsigned long count, *data = read_property(window, name, &count);
    int result = count ? data[0] == value : missing;
    if (data) XFree(data);
    return result;
}

static long now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000 + t.tv_nsec / 1000000; }

/* Suit toutes les fenêtres et compte les vraies : une image de démarrage ou un menu n'en est pas une. */
static int follow(void) {
    unsigned long count, *windows = read_property(DefaultRootWindow(display), clients, &count);
    int found = 0;
    for (unsigned long i = 0; i < count; i++) {
        XSelectInput(display, windows[i], PropertyChangeMask);
        found += first_is(windows[i], type, normal, 1);
    }
    if (windows) XFree(windows);
    return found;
}

static void restore(Window window) {
    XEvent event = { .xclient = { .type = ClientMessage, .window = window, .message_type = active, .format = 32, .data.l = { 2 } } };
    XSendEvent(display, DefaultRootWindow(display), False, SubstructureRedirectMask | SubstructureNotifyMask, &event);
    XFlush(display);
}

int main(void) {
    if (!(display = XOpenDisplay(NULL))) return 1;
    XSetErrorHandler(ignore);
    clients = XInternAtom(display, "_NET_CLIENT_LIST", False);
    state = XInternAtom(display, "WM_STATE", False);
    active = XInternAtom(display, "_NET_ACTIVE_WINDOW", False);
    type = XInternAtom(display, "_NET_WM_WINDOW_TYPE", False);
    normal = XInternAtom(display, "_NET_WM_WINDOW_TYPE_NORMAL", False);
    change = XInternAtom(display, "WM_CHANGE_STATE", False);
    /* Les demandes de réduire passent par la racine, pour openbox : les écouter aussi prévient avant que la fenêtre parte. */
    XSelectInput(display, DefaultRootWindow(display), PropertyChangeMask | SubstructureNotifyMask);
    /* Au lancement, le logiciel a tout son temps pour montrer sa première fenêtre. */
    int shown = follow() > 0, told = !shown;
    long emptied = 0, reduced = -1000;
    for (;;) {
        /* Entre deux fenêtres, un logiciel peut n'en avoir aucune un instant. */
        long left = emptied + 2000 - now();
        struct pollfd wait = { ConnectionNumber(display), POLLIN, 0 };
        if (!shown && !told && (left <= 0 || (!XPending(display) && !poll(&wait, 1, left)))) { tell("vide"); told = 1; continue; }
        XEvent event;
        XNextEvent(display, &event);
        if (event.type == ClientMessage && event.xclient.message_type == change && event.xclient.data.l[0] == IconicState) {
            tell("reduit");
            reduced = now();
        }
        if (event.type != PropertyNotify) continue;
        Window window = event.xproperty.window;
        if (event.xproperty.atom == clients) {
            int before = shown;
            shown = follow() > 0;
            if (before && !shown) { tell("ferme"); emptied = now(); }
            if (shown && !before) { tell("fenetre"); told = 0; }
        } else if (event.xproperty.atom == state && window != DefaultRootWindow(display) && first_is(window, state, IconicState, 0)) {
            restore(window);
            if (now() - reduced > 1000) tell("reduit");
        }
    }
}
