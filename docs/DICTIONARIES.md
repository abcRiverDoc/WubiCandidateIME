# 词典清单与版权边界

本地完整包 APK 已随包内置下列全部运行资产（标准 98 词库、8 本反查词典、拼音反查索引、繁简转换表与字根字体）。

> 若你计划再次分发本包，请自行核对以下第三方词典与数据的授权：标准 98 词库为公有领域（The Unlicense）；`assets/dicts/` 下 8 本词典、`pinyin_common.*`、`eng.dict.txt`、`t2s_map.txt` 与 `98WB-0.otf` 均为有版权或需署名的第三方数据，再分发前请自行确认合规。

## 随包分发（公有领域）

| 资产 | 内容 | 来源与许可 |
|---|---|---|
| `assets/wubi98.db` | 标准98五笔词库，97,863 词组 / 99,049 单字全码 | [yanhuacuo/98wubi-tables](https://github.com/yanhuacuo/98wubi-tables)，The Unlicense |
| `assets/wubi_index.bin` | 由上述码表生成的 mmap 索引 | 同上 |
| `assets/wubi_prefix.bin` | 由上述码表生成的前缀表 | 同上 |
| `assets/split.db` | 由上述码表重建：单字全码 + GB2312 常用字集合（6,763 字）；拆字报告按全码字母展示 | 同上 |
| `assets/wubi_sentence.bin` | 由上述码表重建的 WBS1 整句表：每字全码前两码 → 词条 | 同上 |

## 随包内置（有版权 / 需署名，再分发前请自行确认）

| 资产 | 原来源与许可 | 说明 |
|---|---|---|
| `assets/dicts/` 下 8 本 `.db`（牛津英汉/汉英、21世纪大英汉、21世纪英汉汉英双向、高级汉语、简单英汉、极点汉语、国标汉语） | 商业/第三方词典，有版权 | 本地完整包内置；保留 `.db` 导入功能 |
| `assets/rime/pinyin_common.idx.bin`（由 `pinyin_common.dict.txt` 构建） | 含搜狗词频词库、朙月拼音官方码表（LGPL-3.0）、维基百科词条（by tumuyan） | 本地完整包内置拼音反查索引；构建源 `pinyin_common.dict.txt` 仅作构建输入，不随包 |
| `assets/rime/eng.dict.txt` | 第三方英文词表（10,814 词） | 本地完整包内置英文词表 |
| `assets/rime/t2s_map.txt` | OpenCC 繁简转换表（Apache-2.0，需署名） | 编译进 `libcyime_core.so`（include_str!），APK 内不再重复打包该文本 |
| `assets/fonts/98WB-0.otf` | 98WB 私用区字根字形字体 | 本地完整包内置，用于显示字根图元 |
| `assets/split.db` | 由标准98码表重建 | 单字全码 + GB2312 常用字集合（6,763 字） |
| `assets/wubi_sentence.bin` | 由标准98码表重建 | WBS1 整句表 |

## 保留的非词典运行资产

- `assets/rime/symbols.yaml` / `mysymbols.yaml`：Rime 符号与标点配置表，用于 `/xx` 符号快输，非词典数据。
- `assets/asr/*`：端侧离线语音识别模型（sherpa-onnx 量化模型），非词典数据。
- `assets/ai/model.properties`：本地 AI 推理运行参数，非词典数据。

## 用户自行导入

设置页支持导入 `.db` 反查词典、Rime `.dict.yaml` / `.schema.yaml` 方案与自定义字体。导入的文件仅供本机使用，本项目不收集、不上传、不代为分发任何第三方词库内容。请确认你持有的词库具备相应授权。
