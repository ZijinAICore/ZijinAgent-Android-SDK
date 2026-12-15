# 紫金语音 ZijinAgent Android SDK

ZijinAgent Android SDK 为 Android 应用提供**自定义唤醒词与命令词的端侧语音识别**。开发者可按产品、页面或设备状态配置词表。SDK 在设备上识别语音并返回事件，由应用决定如何响应。

首次激活需要联网。本机授权有效时，唤醒和命令识别可离线运行。

[申请 AccessKey](https://www.zzaicore.com/user-center) · [快速接入](docs/quickstart.md) · [Kotlin API](docs/api.md) · [激活与排查](docs/activation.md) · [版本记录](CHANGELOG.md) · [授权范围](LICENSE)

## 自定义唤醒词和命令词

| 配置项 | Android Demo | 接入自己的应用 |
|---|---|---|
| 唤醒词 | 在输入框直接修改。多个词用中文或英文逗号分隔，选择交互模式后生效 | 创建 `Agent` 时通过 `AgentConfig.standardWakeWord` 指定，多个词用 `/` 分隔 |
| 命令词 | 修改 [MainActivity.kt](demo/app/src/main/java/com/zijin/sdk/agent/MainActivity.kt) 中的 `commandWords`，同步调整 `executeCommand` 后重新构建 | 调用 `agent.setCommandWordList(...)` 设置当前场景的完整词表，运行中也可以替换 |

“小福小福”是 Demo 的默认唤醒词，“打开音乐”是示例命令之一。两者均可替换。更换词表无需修改模型文件或重新编译 SDK。

**词表配置建议**

- **唤醒词**建议每个使用 **4–6 个汉字**。优先选择发音清晰、日常对话中较少出现的短语，例如“你好紫金”或“你好小管家”。
- **命令词**数量没有固定上限。建议在目标设备上逐步增加同时启用的命令词，结合 CPU 和内存占用、响应时间及实际识别效果，确定各场景适用的数量阈值。尽量选择发音易区分的词语，避免同音或近音指令。

例如，阅读应用可以在进入阅读页面时设置以下命令。离开页面时，应用可换成其他场景的词表。

```kotlin
agent.setCommandWordList(listOf("向后翻页", "添加书签", "开始朗读", "返回目录", "切换夜间模式"))
```

SDK 识别到命令后通过监听器通知应用。翻页、添加书签等动作由应用实现。参见[自定义词表与事件处理](docs/api.md)。

## 运行 Android Demo

示例工程使用 JDK 11、Gradle 7.4 和 Android SDK Platform 32。支持 `arm64-v8a` 和 `armeabi-v7a`，建议使用 Android 7.0（API 24）及以上的 ARM 真机验证。

1. 在[紫金语音用户中心](https://www.zzaicore.com/user-center)注册或登录，申请试用或取得已有授权的 AccessKey。
2. 用 Android Studio 打开 [demo/](demo/)。在 `demo/local.properties` 中保留原有的 `sdk.dir`，另起一行填写 `zijin.activation.access.key=`，在等号后粘贴自己的 AccessKey，无需引号。
3. 构建并运行 app，授予录音权限。输入自定义唤醒词，选择交互模式。首次激活完成、界面进入监听状态后，说出刚才设置的唤醒词。

| 模式 | 交互流程 |
|---|---|
| 连续唤醒 | 每次唤醒后继续等待唤醒词，适合验证自定义唤醒效果 |
| 单轮对话 | 唤醒后识别一条命令，下一轮需再次唤醒 |
| 一唤醒多指令 | 一次唤醒后，在等待指令期间可依次说出多条命令 |

未配置凭据仍可编译。示例会将构建时的凭据写入 APK，请勿公开 `local.properties`、AccessKey 或包含真实凭据的 APK。

## 获取 SDK

| 获取方式 | AAR | 七个配套模型 |
|---|---|---|
| 克隆代码仓库 | `demo/app/libs/ZijinAgentSDK-release.aar` | `demo/app/src/main/assets/zijin_agent_*.bin` |
| 下载完整发行包 | `sdk/ZijinAgentSDK-release.aar` | `model/zijin_agent_*.bin` |

请使用同一版本的 AAR 和模型。下载 1.0.0 发行版时，选择 `ZijinAgent-Android-SDK-1.0.0.zip` 及配套 `.sha256` 文件。校验、配置和送入音频的方法见[接入教程](docs/quickstart.md)。

## 授权与支持

Demo 自有源码采用 Apache License 2.0。SDK AAR 和模型适用紫金语音商业 SDK 授权协议。具体范围见[授权说明](LICENSE)和[第三方声明](legal/THIRD_PARTY_NOTICES.txt)。

反馈问题时请提供 SDK 版本、Android 版本、ABI、交互模式、复现步骤和产品错误码。请勿在公开渠道提交凭据、设备标识或授权文件。
