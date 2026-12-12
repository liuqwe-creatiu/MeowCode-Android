package com.meowcode.android.pty

/** JNI 封装：forkpty / resize / waitpid / kill */
object Pty {
    init {
        System.loadLibrary("ptyjni")
    }

    const val SIGHUP = 1
    const val SIGINT = 2
    const val SIGKILL = 9
    const val SIGTERM = 15

    /** 返回 [masterFd, pid] */
    @JvmStatic
    external fun nativeStart(
        cmd: String,
        argv: Array<String>,
        env: Array<String>,
        cwd: String,
        rows: Int,
        cols: Int,
    ): IntArray

    @JvmStatic external fun nativeResize(fd: Int, rows: Int, cols: Int)
    @JvmStatic external fun nativeWaitFor(pid: Int): Int
    @JvmStatic external fun nativeKill(pid: Int, signal: Int)
    @JvmStatic external fun nativeClose(fd: Int)
}
