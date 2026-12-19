/*
 * hvkeyd - tiny evdev power-key bridge for HingeVeil.
 *
 * Runs as root (su) or shell (Shizuku UserService, AID_INPUT group) and
 * EVIOCGRABs the input device that carries KEY_POWER while the display is
 * interactive. That lets HingeVeil play its own screen-off animation before
 * asking the framework to sleep. Non-power keys sharing the device (volume
 * up/down on Duo's gpio-keys node) are forwarded back through `input`.
 *
 * Line protocol (stdin commands / stdout events):
 *   -> GRAB | UNGRAB | SLEEP | REPLAY | DOUBLETAP | PING | LONGPRESS_TIMEOUT <ms>
 *   <- READY node=... | PWR_DOWN | PWR_REPEAT | PWR_UP <held_ms> | PWR_LONG
 *      | PWR_UP_LONG <held_ms> | CHORD | PWR_UP_CHORD | FWD <key> <ms>
 *      | OK ... | ERR ... | SLEEPING
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

#define KEY_POWER_CODE 116
#define KEY_VOLUME_DOWN_CODE 114
#define KEY_VOLUME_UP_CODE 115
#define MAX_DEVICES 8

static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long) ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

static void emit(const char *fmt, ...) {
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf) - 2, fmt, ap);
    va_end(ap);
    if (n < 0) return;
    if (n > (int) sizeof(buf) - 2) n = (int) sizeof(buf) - 2;
    buf[n++] = '\n';
    ssize_t unused = write(STDOUT_FILENO, buf, (size_t) n);
    (void) unused;
}

static void spawn_input(char *const argv[]) {
    pid_t pid = fork();
    if (pid == 0) {
        setsid();
        int devnull = open("/dev/null", O_RDWR);
        if (devnull >= 0) {
            dup2(devnull, STDIN_FILENO);
            dup2(devnull, STDOUT_FILENO);
            dup2(devnull, STDERR_FILENO);
            if (devnull > 2) close(devnull);
        }
        execv("/system/bin/input", argv);
        _exit(127);
    }
}

static void spawn_keyevent(const char *arg1, const char *arg2) {
    if (arg2 != NULL) {
        char *const argv[] = {"input", "keyevent", (char *) arg1, (char *) arg2, NULL};
        spawn_input(argv);
    } else {
        char *const argv[] = {"input", "keyevent", (char *) arg1, NULL};
        spawn_input(argv);
    }
}

static void spawn_forward(const char *keyName, long long heldMs) {
    char dur[32];
    if (heldMs < 1) heldMs = 1;
    if (heldMs > 60000) heldMs = 60000;
    snprintf(dur, sizeof(dur), "%lld", heldMs);
    char *const argv[] = {"input", "keyevent", "--duration", dur, (char *) keyName, NULL};
    spawn_input(argv);
}

static const char *android_key_name(int code) {
    switch (code) {
        case 114: return "KEYCODE_VOLUME_DOWN";
        case 115: return "KEYCODE_VOLUME_UP";
        case 102: return "KEYCODE_HOME";
        case 158: return "KEYCODE_BACK";
        case 212: return "KEYCODE_CAMERA";
        case 28:  return "KEYCODE_ENTER";
        default:  return NULL;
    }
}

struct devinfo {
    char name[128];
    char event[32];
};

/* Parse /proc/bus/input/devices and pick nodes advertising KEY_POWER (bit 116). */
static int find_power_devices(struct devinfo *out, int maxOut, int *totalFound) {
    const char *devicesPath = getenv("HVKEYD_DEVICES_FILE");
    if (devicesPath == NULL || devicesPath[0] == '\0') {
        devicesPath = "/proc/bus/input/devices";
    }
    FILE *fp = fopen(devicesPath, "re");
    if (!fp) return 0;
    char *line = NULL;
    size_t cap = 0;
    ssize_t len;
    char curName[128] = "";
    char curEvent[32] = "";
    int curHasPower = 0;
    int count = 0;
    int total = 0;

    while (1) {
        len = getline(&line, &cap, fp);
        int eof = (len < 0);
        if (eof || len == 0 || (len == 1 && (line[0] == '\n' || line[0] == '\r'))) {
            if (curEvent[0] != '\0' && curHasPower) {
                total++;
                if (count < maxOut) {
                    snprintf(out[count].name, sizeof(out[count].name), "%s", curName);
                    snprintf(out[count].event, sizeof(out[count].event), "%s", curEvent);
                    count++;
                }
            }
            curName[0] = '\0';
            curEvent[0] = '\0';
            curHasPower = 0;
            if (eof) break;
            continue;
        }
        while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r')) line[--len] = '\0';
        if (strncmp(line, "N: Name=", 8) == 0) {
            const char *p = line + 8;
            if (*p == '"') p++;
            size_t n = strlen(p);
            if (n > 0 && p[n - 1] == '"') n--;
            if (n >= sizeof(curName)) n = sizeof(curName) - 1;
            memcpy(curName, p, n);
            curName[n] = '\0';
        } else if (strncmp(line, "H: Handlers=", 12) == 0) {
            char *save = NULL;
            for (char *tok = strtok_r(line + 12, " ", &save); tok != NULL;
                 tok = strtok_r(NULL, " ", &save)) {
                if (strncmp(tok, "event", 5) == 0) {
                    snprintf(curEvent, sizeof(curEvent), "/dev/input/%s", tok);
                    break;
                }
            }
        } else if (strncmp(line, "B: KEY=", 7) == 0) {
            char *tokens[64];
            int nt = 0;
            char *save = NULL;
            for (char *tok = strtok_r(line + 7, " ", &save); tok != NULL && nt < 64;
                 tok = strtok_r(NULL, " ", &save)) {
                tokens[nt++] = tok;
            }
            /* Rightmost token holds bits 0..63; bit 116 is word 1, bit 52. */
            int wordIndex = KEY_POWER_CODE / 64;
            int bitIndex = KEY_POWER_CODE % 64;
            if (nt > wordIndex) {
                char *w = tokens[nt - 1 - wordIndex];
                unsigned long long v = strtoull(w, NULL, 16);
                if ((v >> bitIndex) & 1ULL) curHasPower = 1;
            }
        }
    }
    free(line);
    fclose(fp);
    if (totalFound) *totalFound = total;
    return count;
}

int main(int argc, char **argv) {
    struct devinfo devs[MAX_DEVICES];
    int total = 0;
    int n = find_power_devices(devs, MAX_DEVICES, &total);

    if (argc > 1 && strcmp(argv[1], "--list") == 0) {
        printf("power_key_devices=%d\n", total);
        for (int i = 0; i < n; i++) {
            printf("%s name=\"%s\"\n", devs[i].event, devs[i].name);
        }
        return total > 0 ? 0 : 2;
    }

    if (n <= 0) {
        emit("ERR no input device advertising KEY_POWER (total=%d)", total);
        return 2;
    }

    int chosen = 0;
    for (int i = 0; i < n; i++) {
        if (strstr(devs[i].name, "gpio") != NULL || strstr(devs[i].name, "key") != NULL) {
            chosen = i;
            break;
        }
    }

    int fd = open(devs[chosen].event, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        emit("ERR open %s failed errno=%d (%s)", devs[chosen].event, errno, strerror(errno));
        return 1;
    }

    signal(SIGCHLD, SIG_IGN);
    signal(SIGPIPE, SIG_IGN);

    emit("READY node=%s name=\"%s\"", devs[chosen].event, devs[chosen].name);

    int grabbed = 0;
    int powerDown = 0;
    int longSent = 0;
    int chordSent = 0;
    long long powerDownMs = 0;
    long long longpressTimeoutMs = 500;
    static long long keyDownMs[KEY_CNT];
    for (int i = 0; i < KEY_CNT; i++) keyDownMs[i] = -1;

    char inbuf[1024];
    size_t inlen = 0;

    while (1) {
        int timeout = 200;
        if (grabbed && powerDown && !longSent && !chordSent && longpressTimeoutMs > 0) {
            long long elapsed = now_ms() - powerDownMs;
            long long rem = longpressTimeoutMs - elapsed;
            if (rem <= 0) {
                longSent = 1;
                spawn_keyevent("--longpress", "KEYCODE_POWER");
                emit("PWR_LONG");
                timeout = 200;
            } else {
                timeout = (int) (rem > 200 ? 200 : rem);
            }
        }

        struct pollfd pfds[2];
        pfds[0].fd = STDIN_FILENO;
        pfds[0].events = POLLIN;
        pfds[1].fd = fd;
        pfds[1].events = POLLIN;
        int pr = poll(pfds, 2, timeout);
        if (pr < 0) {
            if (errno == EINTR) continue;
            emit("ERR poll errno=%d", errno);
            break;
        }

        if (pfds[0].revents & (POLLIN | POLLHUP)) {
            ssize_t r = read(STDIN_FILENO, inbuf + inlen, sizeof(inbuf) - 1 - inlen);
            if (r <= 0) {
                if (r == 0) break; /* app closed the pipe -> exit, kernel drops grab */
                if (errno != EINTR && errno != EAGAIN) break;
            } else {
                inlen += (size_t) r;
                inbuf[inlen] = '\0';
                char *start = inbuf;
                char *nl;
                while ((nl = strchr(start, '\n')) != NULL) {
                    *nl = '\0';
                    size_t clen = strlen(start);
                    while (clen > 0 && start[clen - 1] == '\r') start[--clen] = '\0';
                    if (strcmp(start, "GRAB") == 0) {
                        if (!grabbed) {
                            int ok = -1;
                            int lastErrno = 0;
                            for (int attempt = 0; attempt < 8; attempt++) {
                                ok = ioctl(fd, EVIOCGRAB, (void *) 1);
                                if (ok == 0) break;
                                lastErrno = errno;
                                if (lastErrno != EBUSY && lastErrno != EAGAIN) break;
                                struct timespec ts = {0, 100 * 1000 * 1000};
                                nanosleep(&ts, NULL);
                            }
                            if (ok == 0) {
                                grabbed = 1;
                                powerDown = 0;
                                longSent = 0;
                                chordSent = 0;
                                for (int i = 0; i < KEY_CNT; i++) keyDownMs[i] = -1;
                                emit("OK GRAB");
                            } else {
                                emit("ERR grab errno=%d (%s)", lastErrno, strerror(lastErrno));
                            }
                        } else {
                            emit("OK GRAB");
                        }
                    } else if (strcmp(start, "UNGRAB") == 0) {
                        if (grabbed) {
                            ioctl(fd, EVIOCGRAB, (void *) 0);
                            grabbed = 0;
                        }
                        powerDown = 0;
                        longSent = 0;
                        chordSent = 0;
                        for (int i = 0; i < KEY_CNT; i++) keyDownMs[i] = -1;
                        emit("OK UNGRAB");
                    } else if (strcmp(start, "SLEEP") == 0) {
                        spawn_keyevent("KEYCODE_SLEEP", NULL);
                        emit("SLEEPING");
                    } else if (strcmp(start, "REPLAY") == 0) {
                        spawn_keyevent("KEYCODE_POWER", NULL);
                        emit("OK REPLAY");
                    } else if (strcmp(start, "DOUBLETAP") == 0) {
                        spawn_keyevent("--doubletap", "KEYCODE_POWER");
                        emit("OK DOUBLETAP");
                    } else if (strncmp(start, "LONGPRESS_TIMEOUT ", 18) == 0) {
                        long long v = atoll(start + 18);
                        if (v < 150) v = 150;
                        if (v > 5000) v = 5000;
                        longpressTimeoutMs = v;
                        emit("OK LONGPRESS_TIMEOUT %lld", longpressTimeoutMs);
                    } else if (strcmp(start, "PING") == 0) {
                        emit("PONG");
                    } else if (clen > 0) {
                        emit("ERR unknown_cmd %s", start);
                    }
                    start = nl + 1;
                }
                size_t consumed = (size_t) (start - inbuf);
                if (consumed > 0) {
                    inlen -= consumed;
                    memmove(inbuf, start, inlen);
                }
                if (inlen >= sizeof(inbuf) - 1) inlen = 0;
            }
        }

        if (pfds[1].revents & POLLIN) {
            struct input_event evs[16];
            ssize_t r = read(fd, evs, sizeof(evs));
            if (r > 0) {
                int cnt = (int) (r / (ssize_t) sizeof(struct input_event));
                for (int i = 0; i < cnt; i++) {
                    struct input_event *ev = &evs[i];
                    if (ev->type != EV_KEY) continue;
                    int code = ev->code;
                    int value = ev->value;
                    if (!grabbed) continue;
                    long long t = now_ms();
                    if (code == KEY_POWER_CODE) {
                        if (value == 1) {
                            powerDown = 1;
                            powerDownMs = t;
                            longSent = 0;
                            chordSent = 0;
                            emit("PWR_DOWN");
                        } else if (value == 2) {
                            emit("PWR_REPEAT");
                        } else if (value == 0) {
                            if (!powerDown) continue;
                            long long held = t - powerDownMs;
                            powerDown = 0;
                            if (chordSent) {
                                emit("PWR_UP_CHORD");
                            } else if (longSent) {
                                emit("PWR_UP_LONG %lld", held);
                            } else if (longpressTimeoutMs > 0 && held >= longpressTimeoutMs) {
                                longSent = 1;
                                spawn_keyevent("--longpress", "KEYCODE_POWER");
                                emit("PWR_LONG");
                            } else {
                                emit("PWR_UP %lld", held);
                            }
                        }
                        continue;
                    }
                    if (code == KEY_VOLUME_DOWN_CODE && powerDown && !longSent) {
                        if (value == 1 && !chordSent) {
                            chordSent = 1;
                            char *const cargv[] = {
                                "input", "keycombination", "-t", "0",
                                "KEYCODE_VOLUME_DOWN", "KEYCODE_POWER", NULL
                            };
                            spawn_input(cargv);
                            emit("CHORD");
                        }
                        if (value == 2) continue;
                        keyDownMs[code] = -1;
                        continue;
                    }
                    if (code < 0 || code >= KEY_CNT) continue;
                    if (value == 1) {
                        keyDownMs[code] = t;
                    } else if (value == 0) {
                        long long down = keyDownMs[code];
                        keyDownMs[code] = -1;
                        if (down >= 0) {
                            long long held = t - down;
                            const char *aname = android_key_name(code);
                            if (aname != NULL) {
                                spawn_forward(aname, held);
                                emit("FWD %s %lld", aname, held);
                            } else {
                                emit("UNMAPPED %d", code);
                            }
                        }
                    }
                }
            } else if (r < 0 && errno != EAGAIN && errno != EINTR) {
                emit("ERR read errno=%d", errno);
                break;
            }
        }
    }

    if (grabbed) ioctl(fd, EVIOCGRAB, (void *) 0);
    close(fd);
    return 0;
}
