/* KernelSU manager lookup, shared by dw_netd_root_full (preflight and final
 * checks) and bootstrap (late-load).
 *
 * The official manager (me.weishu.kernelsu) ships its own ksud next to its
 * APK, so the kernel module that gets loaded always matches the installed
 * manager. This mirrors the lookup in native/timer.c's ksu_stage.sh. */
#ifndef KSUD_H
#define KSUD_H

#include <dirent.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#define KSU_PACKAGE "me.weishu.kernelsu"

/* Name of the module as it appears in /proc/modules once late-load is done. */
#define KSU_MODULE "kernelsu "

/* Whether the KernelSU kernel module is loaded. */
static int ksu_module_loaded(void)
{
    FILE *f = fopen("/proc/modules", "r");
    char line[512];
    int found = 0;
    if (!f)
        return 0;
    while (fgets(line, sizeof(line), f)) {
        if (strncmp(line, KSU_MODULE, sizeof(KSU_MODULE) - 1) == 0) {
            found = 1;
            break;
        }
    }
    fclose(f);
    return found;
}

/* Copies the path of a usable ksud into out: the manager's own, or a
 * standalone copy. Returns -1 when there is none. */
static int ksu_find_ksud(char *out, size_t outsz)
{
    static const char *const fallbacks[] = {
        "/data/local/tmp/ksud",
        "/data/adb/ksu/bin/ksud",
    };
    /* /data/app/~~<id>/<package>-<id>/lib/arm64/libksud.so */
    DIR *app = opendir("/data/app");
    if (app) {
        struct dirent *top;
        char dir[256], path[512];
        while ((top = readdir(app)) != NULL) {
            if (top->d_name[0] == '.')
                continue;
            snprintf(dir, sizeof(dir), "/data/app/%s", top->d_name);
            DIR *pkg = opendir(dir);
            if (!pkg)
                continue;
            struct dirent *ent;
            while ((ent = readdir(pkg)) != NULL) {
                if (strncmp(ent->d_name, KSU_PACKAGE, sizeof(KSU_PACKAGE) - 1) != 0)
                    continue;
                snprintf(path, sizeof(path), "%s/%s/lib/arm64/libksud.so", dir, ent->d_name);
                if (access(path, X_OK) == 0) {
                    snprintf(out, outsz, "%s", path);
                    closedir(pkg);
                    closedir(app);
                    return 0;
                }
            }
            closedir(pkg);
        }
        closedir(app);
    }
    for (size_t i = 0; i < sizeof(fallbacks) / sizeof(fallbacks[0]); i++) {
        if (access(fallbacks[i], X_OK) == 0) {
            snprintf(out, outsz, "%s", fallbacks[i]);
            return 0;
        }
    }
    return -1;
}

/* Whether the KernelSU manager is installed. `pm path` goes through the
 * package manager, so this also works from the shell domain, which cannot
 * list /data/app. It needs a binder, which the kernel's usermodehelper does
 * not provide; bootstrap must rely on ksu_find_ksud(). */
static int ksu_manager_installed(void)
{
    FILE *f = popen("/system/bin/pm path " KSU_PACKAGE " 2>/dev/null", "r");
    char line[256];
    int found = 0;
    if (!f)
        return 0;
    if (fgets(line, sizeof(line), f) && strncmp(line, "package:", 8) == 0)
        found = 1;
    pclose(f);
    return found;
}

#endif
