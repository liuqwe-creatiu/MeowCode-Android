/*
 * 原生 PTY：通过 forkpty() 创建真正的伪终端，并在子进程中 execve PRoot。
 */
#include <jni.h>
#include <pty.h>
#include <unistd.h>
#include <stdlib.h>
#include <string.h>
#include <signal.h>
#include <errno.h>
#include <stdio.h>
#include <fcntl.h>
#include <dirent.h>
#include <termios.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <android/log.h>

#define TAG "ptyjni"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static void throw_io(JNIEnv *env, const char *msg) {
    jclass cls = (*env)->FindClass(env, "java/io/IOException");
    if (cls) (*env)->ThrowNew(env, cls, msg);
}

static char *dup_jstring(JNIEnv *env, jstring s) {
    if (!s) return NULL;
    const char *c = (*env)->GetStringUTFChars(env, s, NULL);
    char *r = strdup(c);
    (*env)->ReleaseStringUTFChars(env, s, c);
    return r;
}

static char **to_cstr_array(JNIEnv *env, jobjectArray arr) {
    if (!arr) return NULL;
    jsize n = (*env)->GetArrayLength(env, arr);
    char **out = calloc((size_t) n + 1, sizeof(char *));
    for (jsize i = 0; i < n; i++) {
        jstring s = (jstring) (*env)->GetObjectArrayElement(env, arr, i);
        out[i] = dup_jstring(env, s);
        (*env)->DeleteLocalRef(env, s);
    }
    out[n] = NULL;
    return out;
}

static void free_cstr_array(char **a) {
    if (!a) return;
    for (char **p = a; *p; p++) free(*p);
    free(a);
}

JNIEXPORT jintArray JNICALL
Java_com_meowcode_android_pty_Pty_nativeStart(JNIEnv *env, jclass clazz,
                                              jstring jcmd, jobjectArray jargv,
                                              jobjectArray jenvp, jstring jcwd,
                                              jint rows, jint cols) {
    char *cmd = dup_jstring(env, jcmd);
    char *cwd = dup_jstring(env, jcwd);
    char **argv = to_cstr_array(env, jargv);
    char **envp = to_cstr_array(env, jenvp);

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short) rows;
    ws.ws_col = (unsigned short) cols;

    int master = -1;
    pid_t pid = forkpty(&master, NULL, NULL, &ws);
    if (pid < 0) {
        char buf[128];
        snprintf(buf, sizeof(buf), "forkpty failed: %s", strerror(errno));
        free(cmd); free(cwd); free_cstr_array(argv); free_cstr_array(envp);
        throw_io(env, buf);
        return NULL;
    }

    if (pid == 0) {
        /* ---- 子进程：只能调用 async-signal-safe 的函数 ---- */
        sigset_t set;
        sigemptyset(&set);
        sigprocmask(SIG_SETMASK, &set, NULL);
        for (int sig = 1; sig < 32; sig++) signal(sig, SIG_DFL);

        /* 关闭从 ART 继承的多余 fd */
        for (int fd = 3; fd < 1024; fd++) close(fd);

        struct termios tio;
        if (tcgetattr(STDIN_FILENO, &tio) == 0) {
            tio.c_iflag |= IUTF8;
            tio.c_iflag &= ~(IXON | IXOFF);
            tcsetattr(STDIN_FILENO, TCSANOW, &tio);
        }
        if (cwd && chdir(cwd) != 0) { /* ignore */ }

        execve(cmd, argv, envp);

        char msg[512];
        int len = snprintf(msg, sizeof(msg), "\r\n[exec %s failed: %s]\r\n", cmd, strerror(errno));
        if (len > 0) write(STDOUT_FILENO, msg, (size_t) len);
        _exit(127);
    }

    free(cmd); free(cwd); free_cstr_array(argv); free_cstr_array(envp);

    jint res[2] = { master, (jint) pid };
    jintArray arr = (*env)->NewIntArray(env, 2);
    (*env)->SetIntArrayRegion(env, arr, 0, 2, res);
    return arr;
}

JNIEXPORT void JNICALL
Java_com_meowcode_android_pty_Pty_nativeResize(JNIEnv *env, jclass clazz, jint fd, jint rows, jint cols) {
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short) rows;
    ws.ws_col = (unsigned short) cols;
    if (ioctl(fd, TIOCSWINSZ, &ws) != 0) LOGE("TIOCSWINSZ failed: %s", strerror(errno));
}

JNIEXPORT jint JNICALL
Java_com_meowcode_android_pty_Pty_nativeWaitFor(JNIEnv *env, jclass clazz, jint pid) {
    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return -1;
    }
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}

JNIEXPORT void JNICALL
Java_com_meowcode_android_pty_Pty_nativeKill(JNIEnv *env, jclass clazz, jint pid, jint sig) {
    /* forkpty 里调用了 setsid，子进程是进程组组长：整组发送信号 */
    kill(-pid, sig);
    kill(pid, sig);
}

JNIEXPORT void JNICALL
Java_com_meowcode_android_pty_Pty_nativeClose(JNIEnv *env, jclass clazz, jint fd) {
    close(fd);
}
