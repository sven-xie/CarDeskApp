# sherpa module

本地唤醒相关能力统一放在这个 module 内，App 只负责选择使用哪个唤醒引擎。

## 目录结构

```
sherpa/
├── libs/
│   └── sherpa-onnx-classes.jar         # KeywordSpotter API（从 sherpa-onnx AAR 提取）
├── src/main/java/com/k2fsa/sherpa/
│   ├── kws/SherpaKwsEngine.kt          # 固定使用 KWS 做唤醒
│   ├── kws/KwsKeywordBuilder.kt        # 中文唤醒词 -> 拼音 token
│   ├── asr/SherpaAsrEngine.kt          # 华为网络失败时的本地流式 ASR 兜底
│   ├── asr/VoiceAsr.kt                 # 识别引擎接口/错误码
│   └── ncnn/SherpaNcnn.kt              # sherpa-ncnn 流式 ASR
├── src/main/assets/
│   ├── kws/                            # sherpa-onnx KWS 模型（int8，约 5.3MB）
│   │   ├── encoder-...int8.onnx
│   │   ├── decoder-....onnx
│   │   ├── joiner-...int8.onnx
│   │   ├── tokens.txt
│   │   ├── keywords.txt                # 默认唤醒词 token（仅作参考/备用）
│   │   └── keywords_internal.txt       # 不可发音的 <unk> 占位词
│   └── sherpa-ncnn-streaming-zipformer-zh-14M-2023-02-23/
└── src/main/jniLibs/                   # sherpa-ncnn / sherpa-onnx / onnxruntime 原生库
```

## 两个唤醒引擎

| 场景 | 引擎 | 说明 |
|---|---|---|
| 任意唤醒词 | `SherpaKwsEngine` | sherpa-onnx 3.3M 参数 KWS，CPU 低、唤醒率高；自定义词运行时生成拼音 token |
| 指令识别兜底 | `SherpaAsrEngine` | 华为在线 ASR 网络失败时，用 sherpa-ncnn 流式 ASR 本地识别 |

唤醒固定走 KWS；App 侧不再保留 ASR 唤醒引擎。

## KWS 关键词格式

当前唤醒词统一在运行时通过 `KeywordSpotter.createStream(keywords)` 传入，格式：

```text
x iǎo b àn x iǎo b àn @小伴小伴
```

`@` 后面是返回给调用方的关键词文本。默认唤醒词的 token 字符串定义在
`KwsKeywordBuilder.DEFAULT_KEYWORDS`，自定义唤醒词由 `KwsKeywordBuilder.build()`
生成，并确保 token 存在于 `tokens.txt`。

> 注意：sherpa-onnx 的 `createStream(keywords)` 会把传入关键词**追加**到
> `keywordsFile` 中的预置关键词之后。因此 `SherpaKwsEngine` 使用
> `keywords_internal.txt`（内容为不可发音且阈值为 1.0 的 `<unk> #1.0 @__none__`）作为
> `keywordsFile`，避免旧的默认唤醒词与当前自定义唤醒词同时生效。
> 不能使用 0 字节的 keywords 文件，sherpa-onnx 读取空资产会触发 native 崩溃。

## 灵敏度

`SherpaKwsEngine` 将 1~5 档映射为 `keywordsThreshold`。媒体播放时额外下调一档，
用于补偿视频 / 音乐对唤醒词的掩蔽：

```text
档位   常规音源   媒体播放
1      0.40       0.32
2      0.32       0.25
3      0.25       0.18（默认）
4      0.18       0.12
5      0.12       0.10
```

阈值越低越灵敏，误触发概率也越高。

## 模型升级

替换 `assets/kws` 下的 ONNX 模型和 `tokens.txt` 时，同步更新 `SherpaKwsEngine`
中的 `ENCODER_ASSET` / `DECODER_ASSET` / `JOINER_ASSET` 路径。
