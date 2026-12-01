# AsarBox

AsarBox 是一个 Android 端的本地 asar 游戏启动器：把 Electron 游戏的 `app.asar` 挂载到系统 WebView 中运行，并配套存档导入、注入式汉化和游戏库管理。

## 功能

- 添加游戏：浏览目录、按名称即时搜索、识别 RPG Maker MV/MZ、TyranoScript、WebGAL 等引擎。
- 游戏库：按名称、路径、引擎即时筛选。
- 存档：共享目录自动导入、手动导入、PC 存档目录（`.rpgsave` / `.rmmzsave`）导入、导出、清空；支持 RPG Maker MV/MZ 的 localforage 存档。
- 汉化：注入 Canvas/DOM/RPG Maker 文本；每个游戏独立词典，支持全局词典（私有覆盖全局）、MTool JSON / TXT；英日双语归一化匹配，保留 `\C[]`、`\N[]` 等转义码。
- 长期运行：空闲时不重复写存档；游戏菜单提供「释放内存」，可清理 WebView 内存缓存并回收可释放的 Java 堆。
- 隐私：页面只通过 `127.0.0.1` 本地服务加载，不上传存档或词典；详见 [docs/PRIVACY.md](docs/PRIVACY.md)。

## 构建

环境要求：

- JDK 17
- Android SDK Platform 34 / Build Tools 34
- Gradle 8.7（仓库自带 wrapper）

```powershell
$env:JAVA_HOME='<jdk-17>'
$env:ANDROID_HOME='<android-sdk>'
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`（仅 arm64-v8a）。

## 下载 APK

APK 统一发布在 GitHub Releases：

- 最新版本：https://github.com/Yunzhi555/AsarBox/releases/latest
- v0.1.1：`AsarBox-0.1.1-arm64-v8a-debug.apk`（同时提供 `SHA256SUMS.txt`）

该 APK 为 debug 签名，仅用于安装测试与备份，不适合直接上架应用商店。

## 目录

```
app/                 Android 应用源码（Java + WebView + 注入脚本）
app/src/main/assets/save/     存档引导脚本
app/src/main/assets/i18n/     汉化注入脚本
demo/                演示用 asar 与词典
design/              图标源文件
docs/                架构、隐私与第三方组件说明
```

## 文档

- [架构说明](docs/ARCHITECTURE.md)
- [隐私说明](docs/PRIVACY.md)
- [第三方组件](docs/THIRD_PARTY.md)
