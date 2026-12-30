/* Module de saisie GTK 3 : prévient KornLinux quand un champ de texte est actif, pour ouvrir le clavier du téléphone.
 * Messages écrits dans le tube $KORN_BUS : « module :1 », « texte :1 », « rien :1 ». */
#include <gtk/gtk.h>
#include <gtk/gtkimmodule.h>
#include <string.h>
#include "korn-bus.h"

typedef GtkIMContextSimple KornContext;
typedef GtkIMContextSimpleClass KornContextClass;

G_DEFINE_DYNAMIC_TYPE(KornContext, korn_context, GTK_TYPE_IM_CONTEXT_SIMPLE)

/* GTK laisse ces deux fonctions vides dans la classe parente : les appeler sans vérifier fait planter le logiciel. */
static void focus_in(GtkIMContext *context) {
    GtkIMContextClass *parent = GTK_IM_CONTEXT_CLASS(korn_context_parent_class);
    if (parent->focus_in) parent->focus_in(context);
    tell("texte");
}

static void focus_out(GtkIMContext *context) {
    GtkIMContextClass *parent = GTK_IM_CONTEXT_CLASS(korn_context_parent_class);
    if (parent->focus_out) parent->focus_out(context);
    tell("rien");
}

static void korn_context_class_init(KornContextClass *class) {
    GTK_IM_CONTEXT_CLASS(class)->focus_in = focus_in;
    GTK_IM_CONTEXT_CLASS(class)->focus_out = focus_out;
}
static void korn_context_class_finalize(KornContextClass *class) {}
static void korn_context_init(KornContext *context) {}

static const GtkIMContextInfo info = { "korn", "KornLinux", "korn", "", "" };
static const GtkIMContextInfo *infos[] = { &info };

G_MODULE_EXPORT void im_module_init(GTypeModule *module) { g_type_module_use(module); korn_context_register_type(module); }
G_MODULE_EXPORT void im_module_exit(void) {}
G_MODULE_EXPORT void im_module_list(const GtkIMContextInfo ***contexts, int *count) { *contexts = infos; *count = 1; }
G_MODULE_EXPORT GtkIMContext *im_module_create(const char *id) {
    if (strcmp(id, "korn")) return NULL;
    tell("module");
    return g_object_new(korn_context_get_type(), NULL);
}
