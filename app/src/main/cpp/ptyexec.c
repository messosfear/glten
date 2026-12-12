/*
 * ptyexec - run a program on a pseudo terminal and bridge it to stdin/stdout.
 *
 *   ptyexec <rows> <cols> <control-socket> <program> [args...]
 *
 * The program gets a fresh PTY as its stdin/stdout/stderr, so shells, editors
 * and anything else that asks for a terminal behave normally. Terminal data
 * travels over the inherited stdin/stdout pipes. Window size changes and kill
 * requests arrive out of band on an abstract unix socket called
 * <control-socket>, one command per line:
 *
 *   resize <rows> <cols>
 *   kill
 *
 * The process exits with the child's exit status.
 */

#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static volatile pid_t g_child = -1;
static volatile sig_atomic_t g_stop = 0;

static void on_signal(int sig) {
    g_stop = 1;
    if (g_child > 0) {
        kill(g_child, SIGKILL);
    }
    if (sig == SIGTERM || sig == SIGINT || sig == SIGHUP) {
        _exit(128 + sig);
    }
}

static void write_all(int fd, const char *buf, size_t len) {
    while (len > 0) {
        ssize_t n = write(fd, buf, len);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            return; /* EPIPE and friends: the other side went away. */
        }
        buf += n;
        len -= (size_t) n;
    }
}

static void set_winsize(int fd, int rows, int cols) {
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short) (rows > 0 ? rows : 24);
    ws.ws_col = (unsigned short) (cols > 0 ? cols : 80);
    ioctl(fd, TIOCSWINSZ, &ws);
}

/* Abstract-namespace unix socket: nothing is created on the filesystem, so it
 * survives in app storage that the shell cannot write to. */
static int listen_control(const char *name) {
    struct sockaddr_un addr;
    size_t name_len = strlen(name);

    if (name_len + 1 > sizeof(addr.sun_path)) {
        return -1;
    }

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        return -1;
    }

    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path + 1, name, name_len);

    socklen_t addr_len = (socklen_t) (offsetof(struct sockaddr_un, sun_path) + 1 + name_len);
    if (bind(fd, (struct sockaddr *) &addr, addr_len) < 0 || listen(fd, 4) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void handle_command(int master, char *line) {
    int rows, cols;

    if (sscanf(line, "resize %d %d", &rows, &cols) == 2) {
        set_winsize(master, rows, cols);
        if (g_child > 0) {
            kill(g_child, SIGWINCH);
        }
    } else if (strncmp(line, "kill", 4) == 0 && g_child > 0) {
        kill(g_child, SIGKILL);
    }
}

int main(int argc, char **argv) {
    if (argc < 5) {
        fprintf(stderr, "usage: ptyexec <rows> <cols> <control-socket> <program> [args...]\n");
        return 2;
    }

    int rows = atoi(argv[1]);
    int cols = atoi(argv[2]);
    const char *control_name = argv[3];
    char **child_argv = &argv[4];

    int master = posix_openpt(O_RDWR | O_NOCTTY);
    if (master < 0) {
        perror("posix_openpt");
        return 1;
    }
    if (grantpt(master) < 0 || unlockpt(master) < 0) {
        perror("grantpt/unlockpt");
        return 1;
    }
    const char *slave_name = ptsname(master);
    if (slave_name == NULL) {
        perror("ptsname");
        return 1;
    }
    set_winsize(master, rows, cols);

    int slave = open(slave_name, O_RDWR | O_NOCTTY);
    if (slave < 0) {
        perror("open slave");
        return 1;
    }

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_signal;
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGHUP, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);

    pid_t pid = fork();
    if (pid < 0) {
        perror("fork");
        return 1;
    }
    if (pid == 0) {
        close(master);
        setsid();
        ioctl(slave, TIOCSCTTY, 0);
        dup2(slave, STDIN_FILENO);
        dup2(slave, STDOUT_FILENO);
        dup2(slave, STDERR_FILENO);
        if (slave > STDERR_FILENO) {
            close(slave);
        }
        /* Do not outlive the app that owns the session. */
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        signal(SIGPIPE, SIG_DFL);
        execvp(child_argv[0], child_argv);
        fprintf(stderr, "ptyexec: cannot execute %s: %s\n", child_argv[0], strerror(errno));
        _exit(127);
    }

    g_child = pid;
    close(slave);
    /* Re-apply: the child may have reset the terminal while starting. */
    set_winsize(master, rows, cols);

    int control = listen_control(control_name);
    int client = -1;
    char line[128];
    size_t line_len = 0;
    char buf[16384];
    int stdin_open = 1;
    int master_open = 1;
    int status = 0;

    while (!g_stop) {
        struct pollfd fds[3];
        int master_idx = -1, stdin_idx = -1, control_idx = -1, count = 0;

        if (master_open) {
            fds[count].fd = master;
            fds[count].events = POLLIN;
            master_idx = count++;
        }
        if (stdin_open) {
            fds[count].fd = STDIN_FILENO;
            fds[count].events = POLLIN;
            stdin_idx = count++;
        }
        int control_fd = client >= 0 ? client : control;
        if (control_fd >= 0) {
            fds[count].fd = control_fd;
            fds[count].events = POLLIN;
            control_idx = count++;
        }

        int ready = poll(fds, (nfds_t) count, 200);
        if (ready < 0) {
            if (errno == EINTR) {
                continue;
            }
            break;
        }

        if (master_idx >= 0 && (fds[master_idx].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t n = read(master, buf, sizeof(buf));
            if (n > 0) {
                write_all(STDOUT_FILENO, buf, (size_t) n);
            } else if (n == 0 || (errno != EINTR && errno != EAGAIN)) {
                master_open = 0;
            }
        }

        if (stdin_idx >= 0 && (fds[stdin_idx].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t n = read(STDIN_FILENO, buf, sizeof(buf));
            if (n > 0) {
                write_all(master, buf, (size_t) n);
            } else if (n == 0 || (errno != EINTR && errno != EAGAIN)) {
                /* Forward end-of-input as ^D so the shell can log out. */
                write_all(master, "\004", 1);
                stdin_open = 0;
            }
        }

        if (control_idx >= 0 && (fds[control_idx].revents & POLLIN)) {
            if (client < 0) {
                client = accept4(control, NULL, NULL, SOCK_CLOEXEC);
                if (client >= 0) {
                    close(control);
                    control = -1;
                }
            } else {
                ssize_t n = read(client, buf, sizeof(buf));
                if (n <= 0) {
                    close(client);
                    client = -1;
                    line_len = 0;
                } else {
                    for (ssize_t i = 0; i < n; i++) {
                        if (buf[i] == '\n') {
                            line[line_len] = '\0';
                            handle_command(master, line);
                            line_len = 0;
                        } else if (line_len + 1 < sizeof(line)) {
                            line[line_len++] = buf[i];
                        }
                    }
                }
            }
        }

        if (waitpid(pid, &status, WNOHANG) == pid) {
            g_child = -1;
            /* Drain whatever the child wrote before it exited. */
            while (master_open) {
                ssize_t n = read(master, buf, sizeof(buf));
                if (n > 0) {
                    write_all(STDOUT_FILENO, buf, (size_t) n);
                } else {
                    break;
                }
            }
            break;
        }
    }

    if (g_child > 0) {
        kill(g_child, SIGKILL);
        waitpid(g_child, &status, 0);
        g_child = -1;
    }

    if (client >= 0) {
        close(client);
    }
    if (control >= 0) {
        close(control);
    }
    close(master);

    if (WIFEXITED(status)) {
        return WEXITSTATUS(status);
    }
    if (WIFSIGNALED(status)) {
        return 128 + WTERMSIG(status);
    }
    return 1;
}
