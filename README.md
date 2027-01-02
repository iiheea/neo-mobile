<div align="center">
  <img src="android/icon/Rain-icon.png" alt="" width="88">
  <h1>Rain for Android</h1>
  <p>在手机上管理订阅、切换节点，按网站选择直连或代理。</p>
  <p><a href="https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/Rain-0.1.0-arm64-v8a.apk"><strong>下载 Android 0.1.0</strong></a>　·　<a href="https://github.com/iiheea/neo-mobile/releases/tag/v0.1.0">发布说明</a>　·　<a href="https://rain.xiaosaik.top/?platform=android">官网</a>　·　<a href="https://github.com/iiheea/neo">Windows 版</a></p>
  <p>Android 8.0 及以上　·　ARM64　·　构建 57　·　27.2 MiB</p>
</div>

<p align="center">
  <a href="android/docs/screens/home.jpg"><img src="android/docs/screens/home.jpg" alt="首页，实时网速、当前节点、分流模式和进程内存" width="24%"></a>
  <a href="android/docs/screens/nodes.jpg"><img src="android/docs/screens/nodes.jpg" alt="节点列表，搜索和收藏" width="24%"></a>
  <a href="android/docs/screens/catalog.jpg"><img src="android/docs/screens/catalog.jpg" alt="订阅管理，启用、编辑和替换" width="24%"></a>
  <a href="android/docs/screens/prefs.jpg"><img src="android/docs/screens/prefs.jpg" alt="设置，日志、本机网络状态、壁纸、连接通知和应用更新" width="24%"></a>
</p>

## 构建 57

- 规则模式补充 Google、AI 对话、编程工具、模型下载，以及登录、验证、支付和回跳用到的域名。区分更多服务的国内和国际入口，网站表随安装包提供，按需读取。[查看分流规则和适用范围](android/docs/routing.md)
- 首页、节点列表和订阅预览统一显示地区和编号，例如「日本 01」。仍可搜索订阅中的原名。

## 第一次使用

Rain 需要自备订阅或节点。截图使用演示配置。地区名称取自订阅提供的标记，实际出口以连接结果为准。

1. 打开「订阅」，点右上角的 **＋**，输入 HTTPS 订阅链接，或选择「粘贴内容」导入已有配置。
2. 在「节点」选择线路。点右上角的闪电可以测速。
3. 回到首页，选择「规则」「全局」或「直连」，点击圆形连接按钮。首次连接需允许 Android 建立 VPN。

**已安装 Rain 公开版**　从构建 49 起，Rain 每次冷启动会通过代理检查一次更新。有新版时，底部「设置」图标右上角会出现一个小红点。点「应用更新」可查看新版或手动检查。同一版本号下可以覆盖安装更新的构建，保留订阅和收藏。

**从旧版迁移**　Rain 公开版可以和旧 Neo、Rain 本地试用版并存。请先保留旧应用，在公开版重新导入订阅。两个版本的数据相互独立。

## 常用操作

| 想做什么 | 在哪里操作 |
| --- | --- |
| 换一条线路 | 在首页点当前节点。新节点通过预检后再切换，预检失败时保留原线路。 |
| 排查访问失败 | 在「设置 → 日志」筛选问题，按需打开站点记录，可导出 CSV 或 JSONL。 |
| 更新 Rain | 点「设置 → 应用更新」，有新版时点「下载更新」。安装包验证通过后，由 Android 确认安装。 |

站点记录默认关闭。日志只能反映 Rain 观察到的连接。视频首帧、跨网络切换和热点共享的表现会受设备与网络影响，热点共享尚未完成验证。详见[使用与隐私说明](android/docs/usage.md)。

## 下载与开发

- [安装包校验值](https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/SHA256SUMS.txt) · [应用签名证书](android/Rain.der)
- [构建 57 源码标签](https://github.com/iiheea/neo-mobile/tree/android-build-57/android) · [更新与校验](android/docs/updates.md)
- [Rain 安卓工程和构建步骤](android/) · [本版源码](https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/Rain-0.1.0-source.zip) · [依赖源码](https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/Rain-0.1.0-library-sources.zip)
- [历史 Neo 0.0.5](https://github.com/iiheea/neo-mobile/releases/tag/v0.0.5) · [旧版开发文档](https://github.com/iiheea/neo-mobile/tree/132b4bdc9c8a85e40f65a052258586832a69f6b0)

Rain 的工程在 **[android/](android/)**。仓库根目录原有的 Gradle 工程和 update.json 供旧 Neo 使用。请从 android 目录构建 Rain。
