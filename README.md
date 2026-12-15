# ZijinAgent Android SDK

本仓库提供 Android 示例工程源码、预编译 SDK 和配套模型。示例自有源码、商业 SDK 与模型、第三方组件分别授权。第三方声明见 [legal/THIRD_PARTY_NOTICES.txt](legal/THIRD_PARTY_NOTICES.txt)。

## 运行 Demo

1. 克隆仓库后，在 Android Studio 中打开 `demo/`。使用 JDK 11 和 Android SDK Platform 32，选择 arm64-v8a 或 armeabi-v7a 设备。
2. 在 `demo/local.properties` 中保留本机的 `sdk.dir`，另起一行填写 `zijin.activation.access.key=`，在等号后填入你申请的凭据。留空可以编译，初始化时会提示未配置。
3. 在 `demo/` 下执行 `./gradlew :app:assembleDebug` 或通过 Android Studio 运行 app。首次激活需要联网，使用语音功能前请授予录音权限。

示例会将凭据写入 APK。请勿提交本机配置或分享带凭据的 APK。

## 接入已有应用

AAR 位于 `demo/app/libs/ZijinAgentSDK-release.aar`，七个模型文件位于 `demo/app/src/main/assets/`。请使用同一版本的 AAR 与模型。也可从发行版下载完整 SDK ZIP，解压后查看接入指南。
