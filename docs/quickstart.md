# 从运行 Demo 到接入 Android 应用

## 1. 验证下载与环境

如果从发行页下载，将完整 ZIP 和同名的 `.sha256` 放在同一目录，再运行下列命令。校验成功会显示 `OK`。克隆仓库的开发者可以直接进入下一步。

```bash
shasum -a 256 -c ZijinAgent-Android-SDK-1.0.0.zip.sha256
unzip ZijinAgent-Android-SDK-1.0.0.zip
cd ZijinAgent-Android-SDK-1.0.0
```

Demo 使用 JDK 11、Gradle 7.4 和 Android SDK Platform 32。首次构建需要下载 Gradle 和依赖。Demo 声明的 minSdk 为 21，原生业务库以 API 24 为目标构建。建议选用 Android 7.0 及以上的 ARM 真机验证，不以安装成功推断较低版本的兼容性。

## 2. 先跑通示例

先在[紫金语音用户中心](https://www.zzaicore.com/user-center)注册或登录，取得 AccessKey。参见[激活与授权](activation.md)。

用 Android Studio 打开 `demo/`，等待同步完成。在 `demo/local.properties` 里保留已有的 SDK 目录配置，加入以下一行，在等号后填入你自己的有效凭据，无需引号。

```properties
zijin.activation.access.key=
```

改动后重新构建。在 Android Studio 中运行 app，或在项目根目录执行下列命令。Windows 使用 `gradlew.bat`。

```bash
cd demo
./gradlew :app:assembleDebug
```

APK 位于 `demo/app/build/outputs/apk/debug/`。首次启动请联网并授予录音权限。在输入框中将默认的“小福小福”改为你希望使用的唤醒词，每个建议 4–6 个汉字。多个词用中文或英文逗号分隔。选择「连续唤醒」，等到界面提示监听后说出新词。看到“已唤醒”后，再选择「单轮对话」验证当前列表中的命令词。

要修改 Demo 命令词，请在 [MainActivity.kt](../demo/app/src/main/java/com/zijin/sdk/agent/MainActivity.kt) 中搜索 `private val commandWords`，替换示例列表；在 `executeCommand` 中为新命令添加对应动作，然后重新构建。只替换列表可以改变识别词汇，但不会自动实现应用操作。SDK 未设置固定的命令词数量上限。请参考[词表配置与真机测试](api.md)，根据设备资源和识别效果确定同时启用的命令词数量。

请勿分发示例 APK。示例通过 BuildConfig 读取构建时的凭据，release 也使用调试签名。授权和配置问题见[激活与排查](activation.md)。

## 3. 把 SDK 放入已有应用

以下以应用模块名 `app` 为例。两种来源任选一列，AAR 和模型要取自同一版本。

| 文件 | 克隆仓库中的位置 | 完整 ZIP 中的位置 | 宿主工程目标目录 |
|---|---|---|---|
| ZijinAgentSDK-release.aar | `demo/app/libs/` | `sdk/` | `app/libs/` |
| 七个 zijin_agent_*.bin | `demo/app/src/main/assets/` | `model/` | `app/src/main/assets/` |

保留七个文件的原名，直接放在 assets 根目录，不要再套一层 model 目录。`du.mp3` 供 Demo 播放提示音。宿主自行提供提示音时不需要复制它。

在应用模块的 Gradle 文件中选择与你的工程匹配的写法。

**Kotlin DSL** · `app/build.gradle.kts`

```kotlin
dependencies {
    implementation(files("libs/ZijinAgentSDK-release.aar"))
}
```

**Groovy** · `app/build.gradle`

```groovy
dependencies {
    implementation files('libs/ZijinAgentSDK-release.aar')
}
```

在 `AndroidManifest.xml` 的 `<manifest>` 下、`<application>` 外声明权限。

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<uses-permission android:name="android.permission.RECORD_AUDIO" />
```

采集前还要申请运行时录音权限。拒绝授权时停止采集并说明用途，允许用户稍后重试。

## 4. 创建实例并监听

以下函数在工作线程调用。由宿主传入凭据及唤醒通知函数。回调中只投递业务事件，UI 更新请切换至主线程。

```kotlin
import android.content.Context
import com.zijin.agent.Agent
import com.zijin.agent.AgentConfig
import com.zijin.agent.AgentListener

fun startWakeListener(context: Context, key: String, wakeWord: String, onWake: () -> Unit): Agent {
    require(key.isNotBlank())
    require(wakeWord.isNotBlank())
    val config = AgentConfig(apiKey = key, standardWakeWord = wakeWord.trim())
    val agent = Agent(context.applicationContext, config)
    try {
        agent.setListener(object : AgentListener {
            override fun onEvent(eventType: Int, eventJson: String) {
                if (eventType == Agent.EVENT_WAKE_WORD_DETECTED) onWake()
            }
        })
        check(agent.setWakeWordRecognitionMode() == 100)
        check(agent.startListening() == 100)
        return agent
    } catch (e: Exception) {
        agent.destroy()
        throw e
    }
}
```

调用方应捕获初始化失败并提示用户，避免输出完整异常或凭据。成功返回后保存实例，避免每帧重新初始化。

## 5. 送入麦克风数据并释放

`startListening()` 使引擎进入监听状态，麦克风由应用管理。以下函数接收 AudioRecord 实际读到的 16 kHz 单声道 PCM16 数据。只传入有效采样点。

```kotlin
fun feedPcm16(agent: Agent, buffer: ShortArray, count: Int) {
    require(count in 1..buffer.size)
    agent.processAudio(FloatArray(count) { buffer[it] / 32768f })
}
```

读取返回零或负数时不要调用上面的函数。48 kHz 音频走 `processAudio48k`，不要把同一帧送入两条路径。启动、送流、切换模式和销毁应有明确的调用顺序。退出时先停止录音、等待送流线程结束、释放 AudioRecord，再调用 `agent.destroy()`。

要继续接收命令，请阅读[事件和模式切换](api.md)。完整示例见 [MainActivity.kt](../demo/app/src/main/java/com/zijin/sdk/agent/MainActivity.kt)，可搜索 `processAudio48k`、`onEvent` 和 `onDestroy` 对照接入。
