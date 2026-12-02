# 直装分身（AppLauncher-Dual）

基于 VirtualApp（VA 14）改造的**免 root** 单分身启动器：不用重打包、不用改签名，直接选一个已安装的 APK 就能在虚拟环境里再跑一份，并支持 SO 注入、LSPosed 模块加载。

- 宿主包名：`com.applauncher.dual`
- 目标平台：Android 10 ~ Android 16（arm64-v8a），已在 Android 16 / HyperOS 3 平板实机验证
- 免 root：所有能力都在应用自己的沙箱内完成

## 功能

- **直装分身**：列表里选 APK，免拷贝安装，启动即分身（单分身 / user0）
- **外部存储重定向（核心）**：guest 看到的 `/sdcard`、`/storage/emulated/0`、`/mnt/sdcard` 全部落到启动器自己的虚拟卡根，根下统一 `Android/{data,media,obb}/<包名>`
  - Java 层：hook `ContextImpl` 的 `getExternalFilesDir(s)`、`getExternalCacheDir(s)`、`getObbDir(s)`、`getExternalMediaDirs`、`Environment.getExternalStorageDirectory/getExternalStoragePublicDirectory`，以及 `java.io.File` 全部构造函数
  - Native 层：`libvaio.so` 扫描 `/proc/self/maps`，对全部非系统 `.so` 打 GOT 导入表，改写 `open/openat/stat/lstat/access/faccessat/mkdir/mkdirat/rename/renameat/unlink/unlinkat/opendir`
  - 全自动适配：任何 App 都不用单独配置
  - 不建软链接，不依赖 root
- **三种数据目录可选**（设置页可切）
  - `Android/data`（默认，兼容最好）
  - `Android/media`（电脑 / 文件管理器可直接打开，LevelDB 类存档可能报警）
  - 自定义绝对路径（media 模式下生效）
  - 设置页会显示「当前生效：<完整路径>」
- **SO 注入**：内置 / 外置 `.so` 顺序加载，可配置延迟（2s~7s）
- **LSPosed 模块**：内置 Vector 载荷，免装框架即可加载模块
- **模拟定位**：给分身内的 App 喂自定义经纬度

## 数据目录结构

```
<虚拟卡根>/
└── Android/
    ├── data/<包名>/      # files、cache、databases …
    ├── media/<包名>/
    └── obb/<包名>/
```

默认虚拟卡根：

- data 模式：`/storage/emulated/0/Android/data/com.applauncher.dual/files/Android_va/0`
- media 模式：`/storage/emulated/0/Android/media/com.applauncher.dual/0`

分身私有目录仍然是 VA 的标准位置：`/data/user/0/com.applauncher.dual/files/vm/data/user/0/<包名>`。

## 构建

要求：JDK 17、Android SDK（platform 33+ / build-tools）、NDK 26.x（编译 native 补丁时用）。

```bash
# 只打 arm64-v8a
ABI_LIST=arm64-v8a bash build_arch.sh
# 产物：out/直装分身-v1.0-arm64-v8a.apk
```

`app/libs/arm64-v8a/` 下的预编译 `.so`（`libvaio.so`、`libtcore.so`、`libtinjector.so`、`libbytehook.so`、`libshadowhook.so`、`libsoloader.so`）已随仓库提供；`libvaio.so` 的源码在 `engine/vaio.cpp`，改完按 NDK clang++ 重新编译再替换即可。

## 常见问题

**Q：为什么不用 root / 软链接？**
A：软链接在 Android 10+ 的分区存储下容易踩 SELinux 和 `open` 校验；本项目的做法是纯 hook 改写路径，全程在应用权限内。

**Q：游戏存档会不会丢？**
A：存档落在虚拟卡根下，切模式（data ↔ media）等于换了一个卡根，旧存档不会自动搬过去。切换前先把 `<旧根>/Android/data/<包名>` 整个目录拷到新根对应位置。

**Q：`Android/media` 下多了 `Android/Android/...` 空目录？**
A：这是 VA 启动阶段按 `root + "/Android"` 建骨架留下的空壳，已由 `ExtRoot` / `ExtStorageHook` 的清扫线程自动删除（只删全空目录，不动数据）。

## 引用与许可

- 上游：[VirtualApp](https://github.com/asLody/VirtualApp) / [VirtualApp14](https://github.com/ServenScorpion/VirtualApp)（GPL-3.0）
- 本仓库为二次开发版本，同样遵循 GPL-3.0，详见 `LICENSE` 与 `THIRD_PARTY_NOTICES.md`
