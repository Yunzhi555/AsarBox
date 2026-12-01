# 第三方组件

AsarBox 尽量只依赖 Android 平台能力。当前实际使用的第三方组件如下：

| 组件 | 版本 | 许可证 | 用途 |
| --- | --- | --- | --- |
| AndroidX AppCompat | 1.7.0 | Apache-2.0 | Activity/兼容主题与控件 |
| AndroidX Core | 1.13.1 | Apache-2.0 | 系统栏、兼容工具 |
| lz-string | assets 内置 | MIT | RPG Maker MV/MZ 存档的 LZString 压缩/解压（`app/src/main/assets/save/lz-string.min.js`） |
| org.json | Android 平台内置 | JSON License | asar 元数据、state.json、词典解析 |
| JUnit | 4.13.2 | EPL-1.0 | 仅单元测试，不进入 APK |
| org.json（测试实现） | 20231013 | JSON License | 仅 JVM 单元测试 |

说明：

- **未集成 GeckoView**。游戏页面使用 Android 系统 WebView 渲染。
- **localforage 未打包进 APK**。它是 RPG Maker MZ 游戏自身携带的库；AsarBox 只按照其 IndexedDB 约定写入 `localforage` 数据库的 `keyvaluepairs` 存储（键 `rmmzsave.fileN` / `rmmzsave.global`），不修改游戏文件。
- asar 读取、HTTP 本地服务、存档/词典仓库均为本项目自研代码，没有引入额外网络或数据库依赖。
- 未使用任何统计、广告、推送、崩溃上报 SDK。
