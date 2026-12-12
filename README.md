# MeowCode 手机版（Android）

把 [MeowCode](https://github.com/MuLiuSaMa/MeowCode) 1.6.0 桌面版原样搬到 Android：界面和功能、配置不变，横屏全屏显示，后台内置 Debian 13 终端（PTY + PRoot），不依赖 Termux。

**下载：** 见 [Releases](../../releases/latest)（`MeowCode-1.6.0-android.apk`，仅 arm64 手机）。

- `android/` Android 工程（Kotlin + Jetpack Compose + Gradle Kotlin DSL + CMake + JNI）
- `android-host/` 在 Debian 里运行原版 Electron 主进程的兼容层
- `bundle-parts/` 打进 APK 的程序包（`cat bundle-parts/* > android/app/src/main/assets/meowcode-app.tar.xz` 后即可用 Gradle 编译）
