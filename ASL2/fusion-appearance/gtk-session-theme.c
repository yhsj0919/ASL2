/* GTK3 fusion appearance, adapted from the archived ASL session theme module. */
#include <gtk/gtk.h>
#include <gmodule.h>

static const char *appearance_directory(void)
{
    return g_getenv("NG_FUSION_APPEARANCE");
}

static void apply_color_scheme(GdkScreen *screen)
{
    char *scheme = NULL;
    char *scheme_path = g_build_filename(appearance_directory(), "color-scheme", NULL);
    gboolean loaded = g_file_get_contents(scheme_path, &scheme, NULL, NULL);
    g_free(scheme_path);
    if (!loaded)
        return;

    g_strchomp(scheme);
    gboolean dark = g_str_equal(scheme, "prefer-dark");
    int variant = dark ? 2 : 1;
    if (GPOINTER_TO_INT(g_object_get_data(G_OBJECT(screen), "asl-color-variant")) == variant) {
        g_free(scheme);
        return;
    }
    g_object_set_data(G_OBJECT(screen), "asl-color-variant", GINT_TO_POINTER(variant));
    GtkSettings *settings = gtk_settings_get_for_screen(screen);
    char *theme = NULL;
    g_object_get(settings, "gtk-theme-name", &theme, NULL);
    /* The X11 defaults may name Yaru even on the minimal Ubuntu image. */
    if (g_strcmp0(theme, "Yaru") == 0 || g_strcmp0(theme, "Yaru-dark") == 0) {
        const char *variant = dark ? "Yaru-dark" : "Yaru";
        const char *stylesheet = dark ? "/usr/share/themes/Yaru-dark/gtk-3.0/gtk.css"
                                      : "/usr/share/themes/Yaru/gtk-3.0/gtk.css";
        if (!g_file_test(stylesheet, G_FILE_TEST_IS_REGULAR))
            variant = "Adwaita";
        g_object_set(settings, "gtk-theme-name", variant, NULL);
    } else if (!theme || g_str_equal(theme, "Default") ||
               g_str_equal(theme, "Adwaita") || g_str_equal(theme, "Adwaita-dark")) {
        g_object_set(settings, "gtk-theme-name", "Adwaita", NULL);
    }
    g_object_set(settings, "gtk-application-prefer-dark-theme", dark,
                 "gtk-decoration-layout", ":minimize,close", NULL);

    GtkCssProvider *caption = g_object_get_data(G_OBJECT(screen), "asl-caption-css");
    gtk_css_provider_load_from_data(caption,
        dark ? "@define-color asl_caption_bg #1c1c1e;" : "@define-color asl_caption_bg #f2f2f2;",
        -1, NULL);
    g_free(theme);
    g_free(scheme);
}

static gboolean refresh_scheme(gpointer data)
{
    apply_color_scheme(GDK_SCREEN(data));
    return G_SOURCE_CONTINUE;
}

static void stop_refresh(gpointer source)
{
    g_source_remove(GPOINTER_TO_UINT(source));
}

/* A window may destroy its action map synchronously inside an activation.
 * Keep only actions still emitting a signal alive through this event dispatch.
 * The caller can then inspect the result of the close request. */
static gboolean finish_activation(gpointer action)
{
    return G_SOURCE_REMOVE;
}

static void retain_active_actions(GtkWidget *window, gpointer unused)
{
    gchar **names = g_action_group_list_actions(G_ACTION_GROUP(window));
    for (gchar **name = names; name && *name; ++name) {
        GAction *action = g_action_map_lookup_action(G_ACTION_MAP(window), *name);
        if (action && g_signal_get_invocation_hint(action))
            g_idle_add_full(G_PRIORITY_DEFAULT_IDLE, finish_activation, g_object_ref(action), g_object_unref);
    }
    g_strfreev(names);
}

static gboolean watch_action_window(GSignalInvocationHint *hint, guint count,
                                    const GValue *values, gpointer unused)
{
    GtkWidget *widget = g_value_get_object(values);
    if (GTK_IS_APPLICATION_WINDOW(widget) && G_IS_ACTION_MAP(widget) && G_IS_ACTION_GROUP(widget) &&
        !g_signal_handler_find(widget, G_SIGNAL_MATCH_FUNC, 0, 0, NULL, retain_active_actions, NULL))
        g_signal_connect(widget, "destroy", G_CALLBACK(retain_active_actions), NULL);
    return TRUE;
}

G_MODULE_EXPORT void gtk_module_init(gint *argc, gchar ***argv)
{
    gpointer widget_class = g_type_class_ref(GTK_TYPE_WIDGET);
    guint realize = g_signal_lookup("realize", GTK_TYPE_WIDGET);
    if (realize)
        g_signal_add_emission_hook(realize, 0, watch_action_window, NULL, NULL);
    g_type_class_unref(widget_class);
}

G_MODULE_EXPORT void gtk_module_display_init(GdkDisplay *display)
{
    GdkScreen *screen = gdk_display_get_default_screen(display);
    const char *directory = appearance_directory();
    if (!screen || !directory)
        return;

    const char *session_dpi = g_getenv("NG_X11_DPI");
    if (session_dpi) {
        char *end;
        gint64 dpi = g_ascii_strtoll(session_dpi, &end, 10);
        if (*end == '\0' && dpi > 0 && dpi <= G_MAXINT / 1024)
            g_object_set(gtk_settings_get_for_screen(screen), "gtk-xft-dpi", (gint)dpi * 1024, NULL);
    }

    GtkCssProvider *style = gtk_css_provider_new();
    char *style_path = g_build_filename(directory, "window.css", NULL);
    if (gtk_css_provider_load_from_path(style, style_path, NULL))
        gtk_style_context_add_provider_for_screen(screen, GTK_STYLE_PROVIDER(style),
                                                  GTK_STYLE_PROVIDER_PRIORITY_USER - 1);
    g_object_unref(style);
    g_free(style_path);

    GtkCssProvider *caption = gtk_css_provider_new();
    g_object_set_data_full(G_OBJECT(screen), "asl-caption-css", caption, g_object_unref);
    gtk_style_context_add_provider_for_screen(screen, GTK_STYLE_PROVIDER(caption),
                                              GTK_STYLE_PROVIDER_PRIORITY_USER + 1);
    /* The guest may miss inotify events for an Android-side atomic rename.
       Only restyle on a scheme change, and stop when the screen is destroyed. */
    guint source = g_timeout_add_seconds(1, refresh_scheme, screen);
    g_object_set_data_full(G_OBJECT(screen), "asl-color-scheme-source", GUINT_TO_POINTER(source), stop_refresh);
    apply_color_scheme(screen);
}
