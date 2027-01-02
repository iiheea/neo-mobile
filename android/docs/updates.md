# Android 更新

从构建 49 起，Rain 每次冷启动会在后台读取一次[最新签名清单](https://github.com/iiheea/neo-mobile/releases/latest/download/Rain-Android.rainapp)。切换页面、返回前台和旋转屏幕不会重复已经完成的检查。发现已验证的新构建后，底部「设置」图标右上角会显示小红点。自动检查不会打开弹窗、下载 APK 或启动安装。

点「设置 → 应用更新」会直接检查，检查期间重复点击共用同一次请求。若本次启动已经查到新版本，点击即可查看更新内容和安装包大小。点「下载更新」后，首次安装可能需要在系统设置中允许 Rain 安装应用。允许后返回 Rain 会继续下载，验证通过后由 Android 确认安装。

检查和下载都使用当前连接的代理节点，未连接时使用启用的已选节点，无需开启系统 VPN。没有可用配置时可使用已连接的系统 VPN 或已设置的 HTTP 代理。没有代理或网络尚未就绪时，自动检查会等待代理和网络可用。节点连接失败不会切换到直连。只有正式发布将更新 Latest。历史 Neo 继续使用根目录的 update.json。

清单采用 UTF-8 和 LF 换行，包括末尾的换行。首行是 RSA 3072、SHA256withRSA 签名的 Base64 编码。签名覆盖其后的全部字节。正文依次为以下各行。

```text
RAIN-APP-1
应用 ID
versionCode
versionName
最低 SDK
ABI
应用签名证书 SHA-256
APK SHA-256
APK 字节数
APK 文件名
单行更新说明
```

[清单公钥和规则公钥](../app/src/main/java/local/rain/nativeapp/SignedData.kt)分开维护。GitHub 清单只允许跳转到本仓库的数字版本标签和相应仓库 ID 的 HTTPS 附件地址。APK 从已签名版本的固定标签下载。应用核对包名、版本、证书、架构、系统要求、大小与摘要，再交由系统确认。拒绝降级和同一构建号下内容不同的文件。安装不使用公共存储目录。

是否可升级以 Android 内部构建号（versionCode）为准。构建 47、48、49 和 57 都显示 0.1.0。已安装较早公开版的用户可以直接覆盖安装，保留订阅和收藏。构建 47 和 48 使用原有的更新流程，若检查较慢，可从发布页下载安装包。

同版本的正式安装包、应用清单和校验文件沿用固定下载地址。旧构建保留在发布附件中。每个构建的源码见 [构建 57](https://github.com/iiheea/neo-mobile/tree/android-build-57/android)、[构建 49](https://github.com/iiheea/neo-mobile/tree/android-build-49/android)、[构建 48](https://github.com/iiheea/neo-mobile/tree/android-build-48/android) 和 [构建 47](https://github.com/iiheea/neo-mobile/tree/v0.1.0/android)。发布页中的 Rain 源码 ZIP 对应当前下载的安装包。GitHub 自动生成的 Source code 对应原始版本标签。
