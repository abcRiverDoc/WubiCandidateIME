# 词典清单与版权边界

公开版 Release APK 的分发原则：**只分发公有领域（The Unlicense）的词典数据**；凡有版权、Copyleft 或要求署名的第三方词典一律不随包分发，无论其是否允许再分发。

## 随包分发（公有领域）

| 资产 | 内容 | 来源与许可 |
|---|---|---|
| `assets/wubi98.db` | 标准98五笔词库，97,863 词组 / 99,049 单字全码 | [yanhuacuo/98wubi-tables](https://github.com/yanhuacuo/98wubi-tables)，The Unlicense |
| `assets/wubi_index.bin` | 由上述码表生成的 mmap 索引 | 同上 |
| `assets/wubi_prefix.bin` | 由上述码表生成的前缀表 | 同上 |
| `assets/split.db` | 由上述码表重建：单字全码 + GB2312 常用字集合（6,763 字）；拆字报告按全码字母展示 | 同上 |
| `assets/wubi_sentence.bin` | 由上述码表重建的 WBS1 整句表：每字全码前两码 → 词条 | 同上 |

## 不随包分发（有版权 / 需署名）

| 原资产 | 原来源与许可 | 处理方式 |
|---|---|---|
| `assets/dicts/` 下 8 本 `.db`（牛津英汉/汉英、21世纪大英汉、21世纪英汉汉英双向、高级汉语、简单英汉、极点汉语、国标汉语） | 商业/第三方词典，有版权 | 全部剔除；保留 `.db` 导入功能，用户可自行导入合法取得的词典 |
| `assets/rime/pinyin_common.dict.txt` 与 `pinyin_common.idx.bin` | 含搜狗词频词库、朙月拼音官方码表（LGPL-3.0）、维基百科词条（by tumuyan） | 剔除；拼音反查引擎保留但不预装词库 |
| `assets/rime/eng.dict.txt` | 第三方英文词表（10,814 词） | 剔除；英文输入用 `Shift` 中英切换 |
| `assets/rime/t2s_map.txt` | OpenCC 繁简转换表（Apache-2.0，需署名） | 从 APK 资产与 `libcyime_core.so` 内嵌数据中一并移除；繁转简不再自动执行 |
| `assets/fonts/98WB-0.otf` | 98WB 私用区字根字形字体 | 剔除；拆字结果改为全码字母展示，不依赖该字体 |
| 原 `split.db` | 由私有方案 `wb_spelling.dict.yaml`（五笔小筑）离线构建 | 由公有领域标准98码表重新生成 |
| 原 `wubi_sentence.bin` | 由 `third_party/wubi98s`（含五笔大猫 `wubi98_ci`）构建 | 由公有领域标准98码表重新生成 |

## 保留的非词典运行资产

- `assets/rime/symbols.yaml` / `mysymbols.yaml`：Rime 符号与标点配置表，用于 `/xx` 符号快输，非词典数据。
- `assets/asr/*`：端侧离线语音识别模型（sherpa-onnx 量化模型），非词典数据。
- `assets/ai/model.properties`：本地 AI 推理运行参数，非词典数据。

## 用户自行导入

设置页支持导入 `.db` 反查词典、Rime `.dict.yaml` / `.schema.yaml` 方案与自定义字体。导入的文件仅供本机使用，本项目不收集、不上传、不代为分发任何第三方词库内容。请确认你持有的词库具备相应授权。
