# 隐私说明

本输入法按「本地优先、零联网、最小权限」设计。

## 权限

| 权限 | 用途 |
|---|---|
| `RECORD_AUDIO` | 仅用于端侧离线语音：音频由 `AudioRecord` 采集，交给打包在应用内的 sherpa-onnx 量化模型在进程内识别。不上传、不调用系统 `SpeechRecognizer`、不查询 `RecognitionService`、不下载模型。 |
| `READ_EXTERNAL_STORAGE`（`maxSdkVersion=32`） | 仅在用户显式选择外部反查词典路径时读取；常规词典导入走系统文件选择器 SAF。 |

**不申请** `INTERNET`、`SYSTEM_ALERT_WINDOW`、`READ_CONTACTS`、`READ_SMS`、`ACCESS_FINE_LOCATION` 等权限。

## 数据去向

- 输入内容、候选、学习词、语句提示、AI 补全与剪贴板保险箱**全部保存在设备本地**，不上传任何服务器。
- `android:allowBackup="false"`：用户词库与屏蔽候选不会被 adb backup / 云备份导出。
- 密码框及标记为 `NO_PERSONALIZED_LEARNING` 的字段：禁用学习、语句提示、剪贴板关联与 AI 上下文。
- 语句提示库仅在内存中保存（上限 128 条），不落盘、不联网；进入隐私输入框时清空。

## 词库与合规

- 默认内置词库由 [yanhuacuo/98wubi-tables](https://github.com/yanhuacuo/98wubi-tables)
  （The Unlicense，公有领域）生成，**不含任何第三方私有词库或个人词频数据**。
- 公开版**不分发任何有版权、Copyleft 或需署名的第三方词典**（含内置反查词典、拼音反查词库、英文词表、OpenCC 繁简转换表与第三方字根字体）；完整清单见 [词典清单与版权边界](docs/DICTIONARIES.md)。
- 本仓库不含用户词库、构建日志、签名密钥、个人路径或账号凭据。
