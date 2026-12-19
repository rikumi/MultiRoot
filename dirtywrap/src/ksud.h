/* Root manager lookup, shared by dw_netd_root_full (preflight and final
 * checks) and bootstrap (late-load).
 *
 * KernelSU, SukiSU Ultra and SukiSU Nova are KernelSU-family managers: each
 * ships its own ksud, and late-load must use the one matching the installed
 * manager. The front end can select one explicitly; otherwise the first
 * installed candidate wins. Some builds rename libksud.so, so a library is
 * also recognised by the "late-load" command string it contains. */
#ifndef KSUD_H
#define KSUD_H

#include <dirent.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#define KSU_PACKAGE           "me.weishu.kernelsu"
#define SUKISU_ULTRA_PACKAGE  "com.sukisu.ultra"
#define SUKISU_NOVA_PACKAGE   "com.sukisu.nova"

static const char *const ksu_candidates[] = {
    KSU_PACKAGE,
    SUKISU_ULTRA_PACKAGE,
    SUKISU_NOVA_PACKAGE,
};

/* Name of the module as it appears in /proc/modules once late-load is done.
 * All three managers fork the same KernelSU module. */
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

/* Package names are passed in from the app; accept only characters that can
 * appear in an Android package name so they are safe in a shell command. */
static int ksu_valid_package(const char *p)
{
    if (!p || !*p)
        return 0;
    for (; *p; p++)
        if (!((*p >= 'a' && *p <= 'z') || (*p >= 'A' && *p <= 'Z') ||
              (*p >= '0' && *p <= '9') || *p == '.' || *p == '_'))
            return 0;
    return 1;
}

/* Same for a native library file name. */
static int ksu_valid_lib(const char *p)
{
    if (!p || !*p)
        return 0;
    for (; *p; p++)
        if (!((*p >= 'a' && *p <= 'z') || (*p >= 'A' && *p <= 'Z') ||
              (*p >= '0' && *p <= '9') || *p == '.' || *p == '_' || *p == '-'))
            return 0;
    return 1;
}

/* Stream search for a string inside a binary (ksud libraries may be
 * renamed, so the contents are the reliable identifier). */
static int ksu_file_has_string(const char *path, const char *needle)
{
    FILE *f = fopen(path, "rb");
    if (!f)
        return 0;
    size_t nlen = strlen(needle), matched = 0;
    unsigned char buf[8192];
    size_t r;
    int found = 0;
    while ((r = fread(buf, 1, sizeof(buf), f)) > 0) {
        for (size_t i = 0; i < r; i++) {
            if (buf[i] == (unsigned char)needle[matched]) {
                if (++matched == nlen) { found = 1; break; }
            } else {
                matched = (buf[i] == (unsigned char)needle[0]) ? 1 : 0;
            }
        }
        if (found) break;
    }
    fclose(f);
    return found;
}

/* Look for an executable ksud inside one /data/app/<hash>/<package-dir>.
 * libname, when given, is the exact library file name found by the front end;
 * otherwise libksud.so is tried first and then every arm64 library is
 * scanned for the "late-load" command string. */
static int ksu_try_app_dir(const char *dir, const char *ent,
                           const char *libname, char *out, size_t outsz)
{
    char libdir[512], path[640];
    if (libname && libname[0]) {
        snprintf(path, sizeof(path), "%s/%s/lib/arm64/%s", dir, ent, libname);
        if (access(path, X_OK) == 0) {
            snprintf(out, outsz, "%s", path);
            return 0;
        }
        return -1;
    }
    snprintf(libdir, sizeof(libdir), "%s/%s/lib/arm64", dir, ent);
    DIR *ld = opendir(libdir);
    if (!ld)
        return -1;
    struct dirent *le;
    int rc = -1;
    while ((le = readdir(ld)) != NULL) {
        if (strstr(le->d_name, ".so") == NULL)
            continue;
        snprintf(path, sizeof(path), "%s/%s", libdir, le->d_name);
        if (access(path, X_OK) != 0)
            continue;
        if (strcmp(le->d_name, "libksud.so") == 0 ||
            ksu_file_has_string(path, "late-load")) {
            snprintf(out, outsz, "%s", path);
            rc = 0;
            break;
        }
    }
    closedir(ld);
    return rc;
}

/* Copies the path of a usable ksud into out. package/libname may be NULL or
 * empty to search all three managers. Returns -1 when there is none. */
static int ksu_find_ksud(const char *package, const char *libname,
                         char *out, size_t outsz)
{
    static const char *const fallbacks[] = {
        "/data/local/tmp/ksud",
        "/data/adb/ksu/bin/ksud",
    };
    const char *want = (package && *package) ? package : NULL;
    const char *lib = (libname && *libname) ? libname : NULL;
    if (want && !ksu_valid_package(want))
        want = NULL;
    /* An absolute lib is a full ksud path resolved by the front end; use it
     * directly instead of scanning /data/app from this domain. */
    if (lib && lib[0] == '/') {
        if (strncmp(lib, "/data/", 6) == 0 && access(lib, X_OK) == 0) {
            snprintf(out, outsz, "%s", lib);
            return 0;
        }
        return -1;
    }
    if (lib && !ksu_valid_lib(lib))
        lib = NULL;

    /* /data/app/~~<id>/<package>-<id>/lib/arm64/<lib> */
    DIR *app = opendir("/data/app");
    if (app) {
        struct dirent *top;
        char dir[256];
        while ((top = readdir(app)) != NULL) {
            if (top->d_name[0] == '.')
                continue;
            snprintf(dir, sizeof(dir), "/data/app/%s", top->d_name);
            DIR *pkg = opendir(dir);
            if (!pkg)
                continue;
            struct dirent *ent;
            while ((ent = readdir(pkg)) != NULL) {
                if (want) {
                    if (strncmp(ent->d_name, want, strlen(want)) != 0)
                        continue;
                } else {
                    int candidate = 0;
                    for (size_t i = 0; i < sizeof(ksu_candidates)/sizeof(ksu_candidates[0]); i++)
                        if (strncmp(ent->d_name, ksu_candidates[i], strlen(ksu_candidates[i])) == 0) {
                            candidate = 1;
                            break;
                        }
                    if (!candidate)
                        continue;
                }
                if (ksu_try_app_dir(dir, ent->d_name, lib, out, outsz) == 0) {
                    closedir(pkg);
                    closedir(app);
                    return 0;
                }
            }
            closedir(pkg);
        }
        closedir(app);
    }
    for (size_t i = 0; i < sizeof(fallbacks)/sizeof(fallbacks[0]); i++) {
        if (access(fallbacks[i], X_OK) == 0) {
            snprintf(out, outsz, "%s", fallbacks[i]);
            return 0;
        }
    }
    return -1;
}

/* Whether a manager is installed. `pm path` works from the shell domain,
 * which cannot list /data/app. bootstrap must rely on ksu_find_ksud() because
 * the kernel's usermodehelper has no binder. */
static int ksu_manager_installed(const char *package)
{
    if (!package || !*package) {
        for (size_t i = 0; i < sizeof(ksu_candidates)/sizeof(ksu_candidates[0]); i++)
            if (ksu_manager_installed(ksu_candidates[i]))
                return 1;
        return 0;
    }
    if (!ksu_valid_package(package))
        return 0;
    char cmd[256];
    snprintf(cmd, sizeof(cmd), "/system/bin/pm path %s 2>/dev/null", package);
    FILE *f = popen(cmd, "r");
    char line[256];
    int found = 0;
    if (f) {
        if (fgets(line, sizeof(line), f) && strncmp(line, "package:", 8) == 0)
            found = 1;
        pclose(f);
    }
    return found;
}

#endif
