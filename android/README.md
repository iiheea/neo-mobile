# 构建 Rain Android

Kotlin 界面通过 Android VpnService 接入 Go 内核。发行版仅打包 arm64-v8a，最低 API 26，目标 API 35。Android 应用 ID 为 `com.xiaosaik.rain`，开发变体使用独立后缀。

## 本地构建

准备 JDK 21、Android SDK Platform 35、Build Tools 35.0.0、Go 1.26.11，设置 ANDROID_HOME 和 JAVA_HOME。Gradle Wrapper 使用 8.9。以下命令都在本目录运行，在 Windows 下可将 ./gradlew 换成 .\gradlew.bat。

```sh
./gradlew :app:testDebugUnitTest :app:assembleReview
```

首次构建需要下载依赖。review 使用开发签名，输出位于 app/build/outputs/apk/review/。默认不申请安装其他版本的权限。Android 构建会复制 Go 工具链的必要文件，针对缺少 vDSO 版本定义的兼容环境使用[本地 overlay](app/go-android.gradle)，不会修改宿主 Go。运行内核测试时使用 Linux，在 core 目录执行以下命令。

```sh
go test -tags with_gvisor,with_quic,with_utls ./...
```

## 分流规则

[规则来源、匹配顺序与离线复现](docs/routing.md)适用于当前源码。构建直接使用已生成的表，手机无需另行下载。GitHub 发布包以对应构建的说明为准。

## 发行与校验

设置环境变量 RAIN_UPDATE_URL 后，review 和 release 变体才包含在线安装权限。以下命令生成未签名的发行 APK。

```sh
export RAIN_UPDATE_URL=https://github.com/iiheea/neo-mobile/releases/latest/download/Rain-Android.rainapp
./gradlew :app:testReleaseUnitTest :app:lintVitalRelease :app:assembleRelease
```

自行分发时请使用自己的 Android 应用 ID、签名、更新源和数据验证公钥。第三方构建无法覆盖官方安装包。正式包使用 Android APK 签名 v2、v3，取自[此证书](Rain.der)的 SHA-256 为

```text
28bda9c5a96d0dc12add11e015e22360d3a6533d1b70b82df8844d166c3592d7
```

[GitHub 更新流程](docs/updates.md) · [使用与隐私说明](docs/usage.md) · [0.1.0 的文件校验值](https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/SHA256SUMS.txt)

## 许可及来源

本目录的 Rain 程序以 [GNU GPL v3 或后续版本](LICENSE) 发布。第三方组件、规则和资源保留各自的许可。Rain 独立开发，与上游项目无隶属关系。

- [sing-box v1.14.3](https://github.com/SagerNet/sing-box/tree/v1.14.3) 及 [原许可和名称限制](app/src/main/assets/sing-box-LICENSE.txt)
- [Go 依赖](app/src/main/assets/Go-notices.txt) · [Go](app/src/main/assets/Go-LICENSE.txt) · [Kotlin、Annotations、SnakeYAML](app/src/main/assets/JVM-notices.txt)
- [分流数据来源与版本](app/src/main/assets/Routing-LICENSE.txt) · [旗帜](app/src/main/assets/flags-LICENSE.txt) · [Phosphor](app/src/main/assets/Phosphor-LICENSE.txt) · [LeiBox](app/src/main/assets/LeiBox-LICENSE.txt)
- [与安装包对应的程序源码](https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/Rain-0.1.0-source.zip) · [60 个 Go 模块与 3 个 JVM 库的源码](https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/Rain-0.1.0-library-sources.zip)
