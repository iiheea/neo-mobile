<div align="center">
  <img src="android/icon/Rain-icon.png" alt="" width="88">
  <h1>Rain for Android</h1>
  <p>在手机上管理订阅、切换节点，按网站选择直连或代理。</p>
  <p><a href="https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/Rain-0.1.0-arm64-v8a.apk"><strong>下载 Android 0.1.0</strong></a>　·　<a href="https://github.com/iiheea/neo-mobile/releases/tag/v0.1.0">发布说明</a>　·　<a href="https://rain.xiaosaik.top/?platform=android">官网</a>　·　<a href="https://github.com/iiheea/neo">Windows 版</a></p>
  <p>Android 8.0 及以上　·　ARM64　·　10.5 MiB</p>
</div>

<p align="center">
  <a href="android/docs/screens/home.jpg"><img src="android/docs/screens/home.jpg" alt="首页，实时网速、当前节点、分流模式和进程内存" width="24%"></a>
  <a href="android/docs/screens/nodes.jpg"><img src="android/docs/screens/nodes.jpg" alt="节点列表，搜索和收藏" width="24%"></a>
  <a href="android/docs/screens/catalog.jpg"><img src="android/docs/screens/catalog.jpg" alt="订阅管理，启用、编辑和替换" width="24%"></a>
  <a href="android/docs/screens/prefs.jpg"><img src="android/docs/screens/prefs.jpg" alt="设置，网站规则、备用节点、日志和应用更新" width="24%"></a>
</p>

## 第一次使用

Rain 需要自备订阅或节点。截图使用演示配置。地区名称取自订阅提供的标记，实际出口以连接结果为准。

1. 打开「订阅」，点右上角的 **＋**，输入 HTTPS 订阅链接，或选择「粘贴内容」导入已有配置。
2. 在「节点」选择线路。点右上角的闪电可以测速。
3. 回到首页，选择「规则」「全局」或「直连」，点击圆形连接按钮。首次连接需允许 Android 建立 VPN。

**已安装 Rain 公开版**　在「设置 → 应用更新」检查更新。同一版本号下可以直接安装更新的构建，保留订阅和收藏。

**从旧版迁移**　Rain 公开版可以和旧 Neo、Rain 本地试用版并存。请先保留旧应用，在公开版重新导入订阅。两个版本的数据相互独立。

## 常用操作

| 想做什么 | 在哪里操作 |
| --- | --- |
| 换一条线路 | 在首页点当前节点。新节点通过预检后再切换，预检失败时保留原线路。 |
| 留一条备用线路 | 在「设置 → 备用节点」指定最多两条备用，需要时手动切换。 |
| 调整网站走向 | 在「设置 → 网站规则」查询域名，添加直连或代理例外。内置扩展支持预览和撤销。 |
| 排查访问失败 | 在「设置 → 日志」筛选问题，按需打开站点记录，可导出 CSV 或 JSONL。 |
| 更新 Rain | 在「设置 → 应用更新」检查 GitHub 正式版。下载安装包并验证后，由 Android 确认安装。 |

站点记录默认关闭。日志只能反映 Rain 观察到的连接。视频首帧、跨网络切换和热点共享的表现会受设备与网络影响，热点共享尚未完成验证。详见[使用与隐私说明](android/docs/usage.md)。

## 下载与开发

- [安装包校验值](https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/SHA256SUMS.txt) · [应用签名证书](android/Rain.der)
- [Rain 安卓工程和构建步骤](android/) · [本版源码](https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/Rain-0.1.0-source.zip) · [依赖源码](https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/Rain-0.1.0-library-sources.zip)
- [历史 Neo 0.0.5](https://github.com/iiheea/neo-mobile/releases/tag/v0.0.5) · [旧版开发文档](https://github.com/iiheea/neo-mobile/tree/132b4bdc9c8a85e40f65a052258586832a69f6b0)

Rain 的工程在 **[android/](android/)**。仓库根目录原有的 Gradle 工程和 update.json 供旧 Neo 使用。请从 android 目录构建 Rain。
