# sherpa module

本地唤醒相关能力统一放在这个 module 内，App 只负责选择使用哪个唤醒引擎。

## 目录结构

```
sherpa/
├── libs/
│   └── sherpa-onnx.aar                 # KeywordSpotter API + libsherpa-onnx-jni.so
├── src/main/java/com/k2fsa/sherpa/
│   ├── kws/SherpaKwsEngine.kt          # 默认唤醒词“你好小伴”的 KWS 引擎
│   └── ncnn/SherpaNcnn.kt              # 自定义唤醒词用的 sherpa-ncnn 流式 ASR
├── src/main/assets/
│   ├── kws/                            # sherpa-onnx KWS 模型（int8，约 5.3MB）
│   │   ├── encoder-...int8.onnx
│   │   ├── decoder-....onnx
│   │   ├── joiner-...int8.onnx
│   │   ├── tokens.txt
│   │   └── keywords.txt                # 默认关键词 token
│   └── sherpa-ncnn-streaming-zipformer-zh-14M-2023-02-23/
└── src/main/jniLibs/                   # sherpa-ncnn + onnxruntime 原生库
```

## 两个唤醒引擎

| 场景 | 引擎 | 说明 |
|---|---|---|
| 默认唤醒词 `你好小伴` | `SherpaKwsEngine` | sherpa-onnx 3.3M 参数 KWS，CPU 低、唤醒率高 |
| 自定义唤醒词 | `SherpaWakeWordEngine` | sherpa-ncnn 流式 ASR + 文本匹配，支持任意中文 |

App 侧的 `LocalWakeWordEngine` 根据设置自动选择。

## KWS 关键词格式

`assets/kws/keywords.txt` 使用 KWS 模型的拼音 token，格式：

```text
n ǐ h ǎo x iǎo b àn @你好小伴
```

`@` 后面是返回给调用方的关键词文本。更换默认唤醒词时需要同时生成对应的
拼音 token，并确保 token 存在于 `tokens.txt`。

## 灵敏度

`SherpaKwsEngine` 将 1~5 档映射为 `keywordsThreshold`：

```text
1 -> 0.40
2 -> 0.32
3 -> 0.25（默认）
4 -> 0.18
5 -> 0.12
```

阈值越低越灵敏，误触发概率也越高。

## 模型升级

替换 `assets/kws` 下的 ONNX 模型和 `tokens.txt` 时，同步更新 `SherpaKwsEngine`
中的 `ENCODER_ASSET` / `DECODER_ASSET` / `JOINER_ASSET` 路径。
