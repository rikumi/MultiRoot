// DWRoot bootstrap: runs as root via dfroot.ko's call_usermodehelper.
// Reads a simple key=value config (written by the exploit before running the
// chain) and late-loads the installed KernelSU manager.
#include <dirent.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/utsname.h>
#include <sys/wait.h>
#include <unistd.h>

#include "ksud.h"

#define BLKROSET    0x125d
#define BLKROGET    0x125e
#define KSUD        "/data/adb/ksud"
#define MODULES_DIR "/data/adb/modules"

/* stage directory: adb/shell layout or app (device-protected storage) layout.
 * Probed at runtime by the presence of dwroot.conf. */
static const char *g_stage = NULL;

static const char *stage_path(const char *name)
{
    static char buf[256];
    snprintf(buf, sizeof(buf), "%s/%s", g_stage, name);
    return buf;
}

struct config {
    char kmi[32];         // e.g. android15-6.6
    char run_id[24];      // unique per exploit run
    char ksu_package[64]; // selected root manager, empty = auto
    char ksu_lib[64];     // its ksud library file name, empty = search
    int  soft_reboot;
    int  disable_modules;
    int  allow_shell;
};

static void defaults(struct config *c) {
    c->kmi[0] = '\0';
    c->run_id[0] = '\0';
    c->ksu_package[0] = '\0';
    c->ksu_lib[0] = '\0';
    c->soft_reboot = 0;
    c->disable_modules = 0;
    c->allow_shell = 1;
}

static void detect_kmi(char *out, size_t outsz) {
    struct utsname u;
    out[0] = '\0';
    if (uname(&u) != 0) return;
    const char *m = strstr(u.release, "android");
    if (!m) return;
    int andr = atoi(m + 7), maj = 0, min = 0;
    if (sscanf(u.release, "%d.%d", &maj, &min) == 2 && andr > 0)
        snprintf(out, outsz, "android%d-%d.%d", andr, maj, min);
}

static int read_config(struct config *c) {
    defaults(c);
    if (!g_stage) return -1;
    int fd = open(stage_path("dwroot.conf"), O_RDONLY);
    if (fd < 0) return -1;
    char buf[2048];
    int n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return -1;
    buf[n] = '\0';

    char *save = NULL;
    for (char *line = strtok_r(buf, "\n", &save); line;
         line = strtok_r(NULL, "\n", &save)) {
        char *eq = strchr(line, '=');
        if (!eq) continue;
        *eq = '\0';
        const char *key = line, *val = eq + 1;
        if (!strcmp(key, "kmi"))
            snprintf(c->kmi, sizeof(c->kmi), "%s", val);
        else if (!strcmp(key, "soft_reboot"))
            c->soft_reboot = !strcmp(val, "1");
        else if (!strcmp(key, "disable_modules"))
            c->disable_modules = !strcmp(val, "1");
        else if (!strcmp(key, "allow_shell"))
            c->allow_shell = !strcmp(val, "1");
        else if (!strcmp(key, "run_id"))
            snprintf(c->run_id, sizeof(c->run_id), "%s", val);
        else if (!strcmp(key, "ksu_package"))
            snprintf(c->ksu_package, sizeof(c->ksu_package), "%s", val);
        else if (!strcmp(key, "ksu_lib"))
            snprintf(c->ksu_lib, sizeof(c->ksu_lib), "%s", val);
    }
    if (c->kmi[0] == '\0')
        detect_kmi(c->kmi, sizeof(c->kmi));
    return 0;
}

static int adopt_zygote_env(void)
{
    FILE *f = popen("pidof zygote64 zygote", "r");
    if (!f) return -1;
    int pid = 0;
    fscanf(f, "%d", &pid);
    pclose(f);
    if (!pid) return -1;

    char path[32];
    snprintf(path, sizeof(path), "/proc/%d/environ", pid);
    int fd = open(path, O_RDONLY);
    if (fd < 0) return -1;
    static char buf[16384];
    int n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return -1;
    buf[n] = '\0';
    for (char *p = buf, *end = buf + n; p < end; p += strlen(p) + 1)
        putenv(p);
    return 0;
}

static int should_ro(const char *name)
{
    size_t len = strlen(name);
    if (!strcmp(name, "super"))  return 1;
    if (!strcmp(name, "misc"))   return 1;
    if (!strcmp(name, "steady")) return 1; /* Oplus-specific partition */
    if (len >= 2 && name[len - 2] == '_' &&
        (name[len - 1] == 'a' || name[len - 1] == 'b'))
        return 1;
    return 0;
}

static int set_partitions_ro(void)
{
    DIR *dir = opendir("/dev/block/by-name");
    if (!dir)
        return -1;

    struct dirent *ent;
    while ((ent = readdir(dir))) {
        if (!should_ro(ent->d_name))
            continue;

        char path[128];
        snprintf(path, sizeof(path), "/dev/block/by-name/%s", ent->d_name);

        int fd = open(path, O_RDONLY);
        if (fd < 0)
            continue;

        struct stat st;
        if (fstat(fd, &st) == 0 && S_ISBLK(st.st_mode)) {
            int on = 1;
            ioctl(fd, BLKROSET, &on);
        }
        close(fd);
    }

    closedir(dir);
    return 0;
}

/* A soft reboot does not clear BLKROSET, so everything set_partitions_ro()
 * locked stays read-only until the device really reboots. misc is the one
 * exception: vold's commitChanges(), which ActivityManagerService runs at the
 * end of every boot, marks the boot slot in misc on some devices even without
 * a pending checkpoint (Oplus). With misc read-only that write fails and
 * system_server reboots the device with "Checkpoint commit failed" instead of
 * finishing the soft reboot. Returns 0 once misc is confirmed writable. */
static int clear_misc_ro(void)
{
    int fd = open("/dev/block/by-name/misc", O_RDONLY);
    if (fd < 0)
        return -1;

    int rc = -1, off = 0, ro = 1;
    if (ioctl(fd, BLKROSET, &off) == 0 &&
        ioctl(fd, BLKROGET, &ro) == 0 && ro == 0)
        rc = 0;
    close(fd);
    return rc;
}

static int late_load_running(void)
{
    DIR *d = opendir("/proc");
    if (!d)
        return 0;
    struct dirent *e;
    char path[64], buf[256];
    int found = 0;
    while ((e = readdir(d)) != NULL) {
        char *end;
        strtol(e->d_name, &end, 10);
        if (*end) continue;
        snprintf(path, sizeof(path), "/proc/%s/cmdline", e->d_name);
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        int n = read(fd, buf, sizeof(buf) - 1);
        close(fd);
        if (n <= 0) continue;
        buf[n] = '\0';
        for (int i = 0; i < n; i++)
            if (!buf[i]) buf[i] = ' ';
        if (strstr(buf, "ksud") && strstr(buf, "late-load")) {
            found = 1;
            break;
        }
    }
    closedir(d);
    return found;
}

static int run_ctx(const char *ctx, char *const argv[])
{
    pid_t pid = fork();
    if (pid < 0)
        return -1;
    if (pid == 0) {
        if (ctx) {
            int fd = open("/proc/self/attr/exec", O_WRONLY);
            if (fd >= 0) { write(fd, ctx, strlen(ctx)); close(fd); }
        }
        execv(argv[0], argv);
        _exit(127);
    }
    int status;
    waitpid(pid, &status, 0);
    return WIFEXITED(status) ? WEXITSTATUS(status) : -1;
}

static void touch(const char *path)
{
    int fd = open(path, O_CREAT | O_WRONLY, 0666);
    if (fd >= 0)
        close(fd);
}

/* persistent log - unlike /dev markers this survives soft-reboot */
static void blog(const char *msg)
{
    int fd = open("/dev/dfblog", O_CREAT | O_WRONLY | O_APPEND, 0666);
    if (fd < 0) return;
    write(fd, msg, strlen(msg));
    write(fd, "\n", 1);
    close(fd);
}

/* Mark every installed module disabled before ksud runs. A broken module
 * otherwise loads on the next boot and bootloops the device. */
static int disable_modules(void)
{
    DIR *dir = opendir(MODULES_DIR);
    if (!dir)
        return -1;

    struct dirent *ent;
    while ((ent = readdir(dir))) {
        if (ent->d_name[0] == '.')
            continue;
        char path[256];
        snprintf(path, sizeof(path), MODULES_DIR "/%s/disable", ent->d_name);
        touch(path);
    }
    closedir(dir);
    return 0;
}

int main(void)
{
    /* The kernel executes us from <stage>/bootstrap, so our own path is the
     * most reliable way to locate dwroot.conf - including an app sandbox. */
    static char selfdir[256];
    ssize_t n = readlink("/proc/self/exe", selfdir, sizeof(selfdir) - 1);
    if (n > 0) {
        selfdir[n] = '\0';
        char *slash = strrchr(selfdir, '/');
        if (slash) *slash = '\0';
        char p[288];
        snprintf(p, sizeof(p), "%s/dwroot.conf", selfdir);
        if (access(p, F_OK) == 0) g_stage = selfdir;
    }
    if (!g_stage) {
        static const char *const candidates[] = {
            "/data/local/tmp/dwroot",
            "/data/user_de/0/dw.root",
        };
        for (size_t i = 0; i < sizeof(candidates)/sizeof(candidates[0]); i++) {
            char p[192];
            snprintf(p, sizeof(p), "%s/dwroot.conf", candidates[i]);
            if (access(p, F_OK) == 0) { g_stage = candidates[i]; break; }
        }
    }
    touch("/dev/dfm1");
    blog("bootstrap: start");
    struct config cfg;
    if (read_config(&cfg) != 0) {
        touch("/dev/dfme0");
        blog("bootstrap: config read FAILED");
        return 1;
    }
    blog("bootstrap: config ok");

    touch("/dev/dfm2");
    if (adopt_zygote_env())
        touch("/dev/dfmw0");

    touch("/dev/dfm3");
    if (set_partitions_ro())
        touch("/dev/dfmw1");

    if (cfg.disable_modules) {
        touch("/dev/dfm4");
        if (disable_modules()) {
            touch("/dev/dfme1");
            return 1;
        }
    }

    touch("/dev/dfm5");
    blog("bootstrap: late-load starting");

    char ksud[512];
    int ll_rc = -1;
    if (ksu_find_ksud(cfg.ksu_package[0] ? cfg.ksu_package : NULL,
                      cfg.ksu_lib[0] ? cfg.ksu_lib : NULL,
                      ksud, sizeof(ksud)) != 0) {
        blog("[ksu] ksud missing (root manager not installed)");
    } else {
        char line[640];
        snprintf(line, sizeof(line), "[ksu] ksud=%s", ksud);
        blog(line);

        char *late_load_argv[16];
        int i = 0;
        late_load_argv[i++] = ksud;
        late_load_argv[i++] = "late-load";
        if (cfg.kmi[0] != '\0') {
            late_load_argv[i++] = "--kmi";
            late_load_argv[i++] = cfg.kmi;
        }
        if (cfg.allow_shell)
            late_load_argv[i++] = "--allow-shell";
        char pkg[64];
        snprintf(pkg, sizeof(pkg), "%s",
                 cfg.ksu_package[0] ? cfg.ksu_package : KSU_PACKAGE);
        late_load_argv[i++] = "--package-name";
        late_load_argv[i++] = pkg;
        late_load_argv[i] = NULL;

        ll_rc = run_ctx(NULL, late_load_argv);
        snprintf(line, sizeof(line), "[ksu] late-load rc=%d", ll_rc);
        blog(line);
    }

    /* The last KSU_* line of the log is this run's verdict. Front ends look
     * for it, so a run must never end without writing one. The module list,
     * not the exit code of ksud, decides. */
    int loaded = 0;
    for (int i = 0; i < 50 && !(loaded = ksu_module_loaded()); i++)
        usleep(100000);

    /* Before anything can soft-reboot. The other partitions stay read-only
     * until a real reboot, as upstream intends. */
    if (clear_misc_ro() == 0)
        blog("bootstrap: misc writable again");
    else
        blog("bootstrap: WARNING - misc still read-only, soft reboot will fail");

    if (loaded) {
        touch("/dev/dfm6");
        blog("KSU_LOADED");
        blog("bootstrap: late-load OK");
        /* post-late-load hook: su is now available; root.sh uses it to
         * install manager APKs and run any other root customization. */
        if (0 && access(stage_path("root.sh"), F_OK) == 0) {
            touch("/dev/rootsh_seen");
            int r = run_ctx("u:r:ksu:s0", (char *[]){ "/system/bin/sh", (char *)stage_path("root.sh"), NULL });
            char b[64];
            snprintf(b, sizeof(b), "bootstrap: root.sh exit=%d", r);
            blog(b);
            touch("/dev/dfmr");
        }
        if (cfg.soft_reboot) {
            while (late_load_running()) sleep(1);
            run_ctx("u:r:ksu:s0", (char *[]){ KSUD, "soft-reboot", NULL });
        }
    } else {
        /* Non-fatal for the chain: SELinux is already permissive from the LKM. */
        blog("KSU_MISSING");
        blog("bootstrap: late-load FAILED (non-fatal)");
    }

    char done[64];
    snprintf(done, sizeof(done), "/dev/dwdone%s", cfg.run_id);
    touch(done);
    return 0;
}
