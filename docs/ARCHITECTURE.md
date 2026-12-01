# AsarBox 架构说明

本文描述 AsarBox 的整体结构、关键数据流、存储布局和生命周期管理，便于后续加功能、修 Bug 和排查问题。

## 1. 总体架构

AsarBox 是一个单进程 Android 应用：原生 Java 负责游戏库、asar 挂载、本地 HTTP 服务和存档/词典管理；系统 WebView 负责运行游戏页面；注入脚本负责存档桥接和运行时汉化。

```mermaid
flowchart LR
    subgraph Android 原生
        MA[MainActivity<br/>游戏库/搜索] --> GS[GameStore<br/>games.json]
        MA --> AP[AsarPickerActivity<br/>文件浏览/搜索]
        GA[GameActivity<br/>游戏容器] --> AA[AsarArchive<br/>只读 asar]
        GA --> SRV[AsarServer<br/>127.0.0.1]
        GA --> SS[SaveStore<br/>存档快照]
        GA --> TS[TranslationStore<br/>汉化词典]
        SRV --> AA
        SRV --> SS
        SRV --> TS
    end

    subgraph WebView
        WV[游戏页面]
        BS[bootstrap.js<br/>存档桥接]
        TR[translate.js<br/>注入式汉化]
        WV --- BS
        WV --- TR
    end

    WV -->|HTTP / Range| SRV
    BS -->|state.json / snapshot| SRV
    TR -->|config.js 词典| SRV
```

分层职责：

- UI 层：`ui/MainActivity`、`ui/AsarPickerActivity`、`ui/GameActivity`
- asar 层：`asar/AsarArchive`、`asar/AsarEntry`、`asar/EntryFinder`
- HTTP 层：`http/AsarServer`、`http/Mime`
- 数据层：`data/GameStore`、`model/Game`
- 存档层：`save/SaveStore`、`save/SaveBundle`、`save/SaveParser`
- 汉化层：`i18n/TranslationStore`、`i18n/DictParser`

## 2. 启动与游戏挂载

1. `MainActivity` 从 `GameStore` 读取游戏库，支持按名称、路径、引擎过滤。
2. 点击游戏进入 `GameActivity`，在后台线程执行：
   - `SaveStore.importSharedIfChanged()` 扫描共享存档目录；
   - `TranslationStore.scanSharedGlobalIfChanged()` / `scanSharedIfChanged()` 扫描共享词典；
   - `AsarArchive.open()` 只解析 asar 头部 JSON 文件树；
   - `AsarServer.start()` 绑定 `127.0.0.1` 的固定端口。
3. 端口优先使用 `Game.port`，冲突时向后递增（最多尝试 30 个）。端口持久化，保证同一游戏的 `localStorage` origin 不变。
4. WebView 加载 `http://127.0.0.1:<port>/<entry>?__wgb=<token>`，服务端校验后写入 HttpOnly Cookie，后续请求凭 Cookie 鉴权。

asar 只读取文件头，文件内容按 `offset` 通过 `FileChannel` 随机读取，不解压、不整包加载；`unpacked` 条目从相邻的 `<asar>.unpacked/` 读取。

## 3. 本地 HTTP 服务

`AsarServer` 只监听回环地址，主要端点：

| 路径 | 说明 |
| --- | --- |
| `/` 及 asar 内路径 | 静态资源，支持 `Range`/`206` |
| `/__asarbox/save/state.json` | 返回私有存档原始字节，用于页面灌档 |
| `/__asarbox/save/snapshot` | 接收页面快照，最大 32 MB |
| `/__asarbox/save/asset/bootstrap.js` | 存档桥接脚本 |
| `/__asarbox/save/asset/lz-string.min.js` | RPG Maker MV 压缩依赖 |
| `/__asarbox/i18n/config.js` | 当前游戏的开关和词典 |
| `/__asarbox/i18n/translate.js` | 汉化注入脚本 |

HTML 响应会在 `<head>` 后注入脚本标签，只修改内存中的响应字节，不写回 asar。超过 8 MB 的 HTML 或带 `Range` 的请求不注入。

服务端使用固定 32 线程池和 `keep-alive`；连接集合会被跟踪，`stop()` 时主动关闭，避免线程和文件句柄等待 15 秒超时。

## 4. 存储布局

```text
filesDir/
  games.json                         游戏库
  saves/<gameId>/
    state.json                       最近一次页面快照/导入结果
    seed.txt                         灌档 seedId（小文件，避免快照时解析大 JSON）
    imported.txt                     共享存档导入指纹
  translations/<gameId>/dict.json    当前游戏私有词典
  translations/_global/dict.json     全局词典

Download/AsarBox/Saves/<游戏名>/      共享存档投放目录
Download/AsarBox/Translations/<游戏名>/  共享词典投放目录
Download/AsarBox/Translations/_global/   全局词典投放目录
```

词典合并顺序为「全局 → 私有」，私有词条覆盖全局。`state.json` 写入使用临时文件 + rename，避免写入中断损坏存档。

## 5. 存档数据流

- 定时快照：页面每 15 秒在前台上报 localStorage；内容未变化时跳过序列化和写盘。
- 页面隐藏 / `pagehide`：上报包含 IndexedDB 的完整快照，5 秒内最多一次。
- 导出：原生先触发 `asarbox-snapshot` 强制完整快照，再读取 `state.json` 写出。
- 导入：支持共享目录自动导入、文件选择、PC 存档目录、`.rpgsave`、`.rmmzsave`、`state.json`、`localstorage.json` 和 zip。
- 灌档：`bootstrap.js` 用 `seedId` 标记同一份存档只灌一次，避免覆盖玩家后续进度。

## 6. 汉化数据流

1. `TranslationStore` 合并全局与私有词典，生成 `config.js`（按字节缓存）。
2. `translate.js` 建立归一化索引（NFKC、大小写、空白、弯引号、断词），保留 `\C[]`、`\N[]` 等转义码。
3. 三个注入点：
   - Canvas 2D：`fillText`、`strokeText`、`measureText`
   - DOM：`MutationObserver`，跳过 `SCRIPT/STYLE/TEXTAREA/CODE/PRE/SVG/RT/RP`
   - RPG Maker：`Window_Base.convertEscapeCharacters`、`Window_Command.addCommand`、`Bitmap.drawText`、`measureTextWidth`
4. 开关关闭时脚本直接返回，不修改页面；重新载入即可还原原文。

## 7. 生命周期与内存管理

- `GameActivity.onDestroy()` 依次停止服务、关闭连接、销毁 WebView、关闭 asar、释放全屏 View 和存档/词典引用。
- `onRenderProcessGone()` 销毁异常 WebView 并提示重试，避免渲染进程崩溃拖垮整个应用。
- 游戏菜单「释放内存」清理 WebView 内存缓存、回收 Java 堆并显示前后进程内存；不会清理存档。
- 快照按内容校验值去重，完整 IndexedDB 快照限流；翻译脚本按字节缓存，翻译结果使用 1024 条有界缓存；DOM 队列使用索引推进，避免大队列 O(n²)。
- 服务端连接显式关闭，端口不漂移，连续进出游戏不会累积线程或文件句柄。

## 8. 安全边界

- 仅监听 `127.0.0.1`，校验 `Host`、一次性 token 和 HttpOnly Cookie。
- 路径解析拒绝 `..` 和 NUL；WebView 关闭文件/内容访问。
- 仅申请 `INTERNET`、存储读取和「所有文件访问」权限；不申请通讯录、定位、设备 ID 等权限。
- release 构建关闭调试日志；日志不打印存档内容和玩家可识别信息。
- 除本地回环服务外没有外联请求。

## 9. 扩展点

- 新引擎识别：扩展 `EntryFinder` 与 `Game.engine` 识别逻辑。
- 新存档格式：在 `SaveParser`/`SaveBundle` 增加解析分支。
- 新注入能力：在 `AsarServer.injectionScripts()` 增加脚本，并在对应端点提供资源。
- 新翻译接口：在 `translate.js` 增加 hook，保持现有归一化和缓存机制。

## 10. 相关文档

- [README](../README.md)
- [隐私说明](PRIVACY.md)
- [第三方组件](THIRD_PARTY.md)
