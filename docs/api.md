# Kotlin API 速查

包名为 `com.zijin.agent`。以下接口对应 1.0.0。初次接入请先看[可运行示例与初始化代码](quickstart.md)。

## AgentConfig

| 参数 | 类型 | 用法 |
|---|---|---|
| `apiKey` | `String` | 必填。使用分配给本应用的激活凭据 |
| `standardWakeWord` | `String` | 必填。单个示例为 `小福小福`，多个词用 `/` 分隔。Demo 会先把界面的逗号转换为斜杠 |
| `numCalibrationSamples` | `Int` | 默认 5，校准流程使用 |
| `onLog` | `((String) -> Unit)?` | 默认 null，可接收产品提示。不要依赖提示文本控制业务状态 |
| `sampleRate` | `Float` | 默认 16000f。使用下方 48 kHz 专用入口时仍保留默认值 |

用 `Agent(context, config)` 创建实例。首次激活可能需要等待网络，请在工作线程初始化。初始化失败时可能抛出 `IllegalStateException`，错误码见[授权排查](activation.md)。

## 常用方法

| 方法 | 返回 | 行为 |
|---|---|---|
| `setListener(listener: AgentListener)` | Unit | 设置事件接收者，在监听前调用 |
| `setCommandWordList(commands: List<String>)` | Unit | 更新允许识别的命令词，例如 `listOf("打开音乐", "暂停音乐")` |
| `startListening()` | Int | 从空闲状态开始监听，避免重复启动 |
| `setWakeWordRecognitionMode()` | Int | 等待唤醒词 |
| `setCommandRecognitionMode()` | Int | 等待命令词 |
| `processAudio(samples: FloatArray)` | Unit | 输入 16 kHz 单声道归一化 PCM |
| `processAudio48k(samples: FloatArray)` | Int | 输入 48 kHz 单声道归一化 PCM |
| `reset()` | Int | 重置识别状态，复用实例时按需重新配置并启动 |
| `destroy()` | Unit | 释放实例，后续重新创建 |

以上返回 Int 的操作以 `100` 表示成功。遇到其他返回值时先停止当前操作，核对授权和调用顺序。Unit 方法没有状态码，不能用它们判断启动是否成功。

## 自定义词表

**唤醒词**由创建实例时的 `standardWakeWord` 指定。建议每个 4–6 个汉字。例如 `你好紫金/你好小管家` 表示两个可选唤醒词。运行中更换唤醒词时，参考 Demo 的处理，先停止送流、释放旧实例，再用新配置重新初始化。

**命令词**使用 `setCommandWordList` 更新。每次传入该场景的完整列表，旧列表会被替换。应用可以从配置或用户输入中生成列表，无需修改 SDK。切换场景时，在音频处理线程按顺序更新词表和应用侧的命令映射，避免在用户说话途中切换。

SDK 未设置固定的命令词数量上限。实际能同时启用多少条命令词，取决于设备资源、词语的发音差异及应用对识别效果和响应时间的要求。建议按以下步骤在目标设备上确定各场景的数量阈值。

1. 从当前场景的核心命令开始，分批增加命令词。使用相同的测试音频和设备配置，记录每批的词表大小、CPU 占用、峰值内存和响应时间。
2. 统计每条命令的正确识别、漏识别及误识别为其他命令的次数。另用日常对话、静音及背景音乐检查误触发。
3. 选取资源占用、响应时间和识别效果均满足业务要求的最大实测词表规模，预留资源余量后确定阈值。若部分词容易混淆，可调整措辞或按业务场景分组。

## 从唤醒切到命令

实现 `AgentListener.onEvent(eventType: Int, eventJson: String)`。按事件类型分支处理，不要将事件原文写入公共日志。

1. 监听前设置命令列表，进入唤醒模式，调用一次 `startListening()` 并持续送入音频。
2. 收到 `Agent.EVENT_WAKE_WORD_DETECTED`（1）后，连续唤醒场景可保持当前模式。需要命令时，将模式切换请求投递给处理音频的线程，调用 `setCommandRecognitionMode()`。
3. 收到 `Agent.EVENT_COMMAND_DETECTED`（2）后，读取 JSON 的 `command` 字段，和应用允许的命令列表比对。缺失、解析失败或未知命令均忽略。
4. 单轮交互在完成指令后调用 `setWakeWordRecognitionMode()`。多指令交互可继续等待下一条命令，超时后返回唤醒模式。超时、提示音和界面状态由应用管理。

例如，下面的函数只返回已配置的命令。

```kotlin
fun acceptedCommand(eventJson: String, allowed: Set<String>): String? =
    runCatching { org.json.JSONObject(eventJson).optString("command") }
        .getOrNull()?.takeIf { it.isNotBlank() && it in allowed }
```

示例还保留 `setOneShotMode(Boolean)`、`setRecognitionMode(Int)`、`setCommandWordsJson(String)`、`startCalibration()`、`stopCurrentRecording()` 等入口。常规唤醒与命令场景优先使用表内方法。停止麦克风时由宿主停止并释放 AudioRecord。
