# 隐私说明

AsarBox 是一个本地 asar 游戏启动器。所有游戏、存档和汉化词典都在设备本地处理，不上传、不联网同步。

## 文件访问边界

- 只有在用户主动选择 `app.asar` 或存档目录时，才读取对应路径。
- 文件浏览器（添加游戏/导入存档）只列出用户当前进入的目录，不做全盘扫描；搜索也只过滤当前层级。
- 共享目录只使用 `Download/AsarBox/` 下的 `Saves`、`Translations` 两个子目录。
- 不修改游戏 asar，不向游戏原目录写文件；导入内容会复制到应用私有目录。

## 网络行为

- 应用启动本地 HTTP 服务，仅绑定 `127.0.0.1`（回环地址），用于向 WebView 提供 asar 内的页面、存档和词典。
- 除该本地服务外，应用代码没有发起任何 HTTP/HTTPS、Socket 或上传请求。
- 游戏内点击外部链接时，只通过系统浏览器打开（`Intent.ACTION_VIEW`），由用户自行决定是否访问。
- `INTERNET` 权限仅用于访问本机回环地址；网络安全配置限制仅 `127.0.0.1` / `localhost` 可使用明文 HTTP。

## 存档与词典存储

- 存档：`filesDir/saves/<gameId>/state.json`。
- 词典：`filesDir/translations/<gameId>/dict.json`，每个游戏独立隔离；全局词典为 `filesDir/translations/_global/dict.json`，优先级的规则是“游戏私有覆盖全局”。
- WebView 的 localStorage / IndexedDB 位于应用私有数据目录。
- 不写入公共存储，除非用户主动使用“导出存档”。

## 权限

| 权限 | 用途 |
| --- | --- |
| `INTERNET` | 访问本机 127.0.0.1 的本地服务 |
| `MANAGE_EXTERNAL_STORAGE`（Android 11+） | 读取用户选择的任意目录下的 `app.asar` 及共享存档/词典 |
| `READ_EXTERNAL_STORAGE`（≤ Android 12） | 旧系统读取 asar/存档 |
| `WRITE_EXTERNAL_STORAGE`（≤ Android 9） | 旧系统导出存档/词典 |

不申请通讯录、定位、设备标识（IMEI/Android ID）、短信、相机、麦克风、安装未知来源应用等权限。

## 日志

- release 构建不输出调试日志（`BuildConfig.DEBUG` 控制）；不打印存档内容、词典条目、玩家可识别信息。
- 加载日志只记录入口路径，不记录带访问令牌的完整 URL。
- 错误日志仅包含异常类型和本地路径，不包含存档/词典正文。

## 第三方组件

见 [THIRD_PARTY.md](THIRD_PARTY.md)。应用未集成 GeckoView，页面渲染使用系统 WebView。
