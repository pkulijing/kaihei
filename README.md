# meeting-room

> 读者：使用者和开发者 · 如何开房、跨设备收发及构建 APK

在同一局域网内，用安卓 App 和浏览器互发文字、图片与文件。

## 使用方式

1. 在安卓手机安装 APK，连接 Wi-Fi，点「创建房间」。App 每次随机生成一个四位房间号。
2. 另一部安卓手机打开相同 App，输入房主显示的四位房间号。房主也可以点「显示二维码」，安卓访客点「扫码加入」，其他手机可以用系统相机扫码。
3. 电脑在浏览器地址栏输入房主显示的完整网址，例如 `http://room5831.local:8888`，打开就会加入房间。
4. 进入房间后可以发送文字和附件。常见图片会直接预览。点「下载」将文件保存到设备。

如果局域网屏蔽了组播或电脑无法解析 `.local`，用房主显示的 IP 备用网址。访客 Wi-Fi 如果开启了设备隔离，需要换到允许设备互访的网络。

保持房主 App 在前台。关闭房间会断开所有设备并清除房间临时文件。房间不限制单个或累计文件大小，仅受房主手机剩余存储空间限制。房间通过局域网 HTTP 传输，请在信任的局域网使用。

## 构建与测试

需要 JDK 17 或更新版本、Node.js 20.19 或更新版本、Android SDK Platform 36 和 Build Tools 36.0.0。将 `JAVA_HOME` 指向 JDK，将 `ANDROID_SDK_ROOT` 指向 SDK。安卓系统最低版本为 Android 8.0。构建机需要联网获取 Maven 和 npm 依赖，已安装的 App 在局域网使用。

```sh
npm --prefix frontend ci
bash scripts/build.sh
```

生成的 APK 位于 `build/meeting-room-debug.apk`。首次构建会在 `build/` 生成本地测试签名密钥，后续安装更新时需要保留该密钥。

```sh
npm --prefix frontend run lint
npm --prefix frontend run typecheck
bash scripts/build.sh test
```

房主开房后，可在装有 Chrome 的构建机上用 `npm --prefix frontend test -- <房间网址>` 验证直接加入、渲染、收发、下载和请求取消。

`android/` 包含安卓客户端和房主的 HTTP 服务。 `frontend/` 包含桌面浏览器与安卓 WebView 共用的界面。开发流程见 [全局 Constitution](https://github.com/pkulijing/coding-agent-config/blob/master/GLOBAL_AGENTS.md) 和[第一轮计划](docs/0-局域网分享/PLAN.md)。

## 许可证

pkulijing 的原创代码、配置和文档采用 [MIT + NO CLAUDE (MITNC-1.0)](LICENSE)。第三方内容沿用各自的许可。Android 依赖的 Apache 2.0 许可见 [android/licenses](android/licenses/apache-2.0.txt)。
