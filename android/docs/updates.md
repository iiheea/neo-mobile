# Android 更新

在设置中点击「应用更新」，确认访问 GitHub 后读取[最新签名清单](https://github.com/iiheea/neo-mobile/releases/latest/download/Rain-Android.rainapp)。只有正式发布将更新 Latest。历史 Neo 继续使用根目录的 update.json。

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

是否可升级以 Android 内部构建号（versionCode）为准。同一版本号（versionName）下的修复可直接覆盖安装。构建 47 和 48 的版本号均为 0.1.0。

同版本的正式安装包、应用清单和校验文件沿用固定下载地址。旧构建保留在发布附件中。每个构建的准确源码可通过构建标签查阅，构建 47 对应 [v0.1.0](https://github.com/iiheea/neo-mobile/tree/v0.1.0/android)，构建 48 对应 [android-build-48](https://github.com/iiheea/neo-mobile/tree/android-build-48/android)。发布页中手动打包的 Rain 源码 ZIP 对应下载入口的当前构建。GitHub 自动生成的 Source code 对应原始版本标签。
