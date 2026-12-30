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

发布新版本时递增构建号，使用新的三段式版本号、标签 vX.Y.Z 和文件名 Rain-X.Y.Z-arm64-v8a.apk。将 APK 和 Rain-Android.rainapp 与源码、依赖源码及 SHA256SUMS.txt 先上传同一草稿，核验完毕再发布。避免替换已公开的同版本文件。
