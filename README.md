# 【五笔候选工具】Wubi Candidate IME for Android

基于标准 98 五笔词库、Rust 核心与端侧离线 AI 的 Android 输入法

授权条款：GPLv3（详见 [LICENSE](LICENSE)）  
词库来源：[yanhuacuo/98wubi-tables](https://github.com/yanhuacuo/98wubi-tables)（The Unlicense，公有领域）

> 本项目**不含 INTERNET 权限**，不上传任何输入内容，词库与 AI 均在设备端运行。
> 详见 [隐私说明](PRIVACY.md)。

---

## 功能特性

### 一、标准 98 五笔输入

- **标准 98 词库**：采用公有领域标准 98 五笔基础码表（`yanhuacuo/98wubi-tables`），词组优先排序，
  含 97,863 条词条与 99,049 个单字全码，可安全公开分发。
- **编码提示与字根注解**：候选条同步显示编码与拆分提示，辅助记忆字根。
- **智能学习词**：按输入习惯学习自造词，按词长加权排序（3 字及以上优先于 2 字、1 字）。
- **顶功与长码优化**：连续输入、四码唯一、简码与全码平滑衔接。
- **反查词典**：支持导入外部 `.db` 反查词典（经系统文件选择器 SAF 授权），同时启用上限 12 本，
  超限拒绝导入并给出明确提示，不静默删除用户文件。

### 二、候选呈现与悬浮卡

- **光标跟随悬浮候选卡**：绘制在输入法自身窗口的透明头部，不申请 `SYSTEM_ALERT_WINDOW` 权限，
  不抢焦点、不遮挡输入；数字页自动隐藏。
- **键盘内 AI 候选条**：AI 补全候选只出现在键盘内，悬浮卡只显示常规候选，两者零重复，
  绝不挤占正常候选位。
- **分组与滑动手势**：候选分组大小可调，支持分组左右滑动、长按删除与编辑。
- **透明键盘背景**：候选条与候选 chip 背景全透明，冷白文字光晕保证任意应用下清晰可读。

### 三、端侧 AI 补全与语句提示

- **富上下文补全**：结合上文、当前候选、编辑器场景（搜索 / 邮箱 / 网址 / 数字 / 日期时间 / 普通）、
  日期与星期等生成补全，并过滤模型虚构的时间、日期与候选回声。
- **智能陈桥式语句提示**：在编码栏右侧给出下一句/后半句提示，点按一键上屏，长按隐藏当前提示；
  快路为内存语句库，慢路为端侧 AI，仅内存学习、不落盘、不联网。
- **隐私输入框保护**：密码框与标记为 `NO_PERSONALIZED_LEARNING` 的字段自动禁用学习、
  语句提示与剪贴板关联；超时与冷却 fail-closed，异常卡死按代际隔离。

### 四、端侧离线语音

- 使用打包的 sherpa-onnx 量化 ONNX 模型在进程内完成识别，`AudioRecord` 采集音频，
  不调用系统 `SpeechRecognizer`，不查询 `RecognitionService`，不下载模型，不联网。

### 五、拟物冷金属键盘

- **默认启用拟物键帽**：冷金属配色（冰银 → 蓝钢 → 枪灰蓝），顶面高光带与暗边，
  按下下沉、松手回弹，按键全场一致金属化。
- **色彩层次**：按现有色带主题与键位混合金属底色，支持柔和 / 明亮 / 鲜艳多档。
- **冷金属与透明底**：可切换冷钢蓝高亮，键盘背景透明，候选文字冷白 halo 增强对比。

### 六、效率工具

- **科学计算器**：普通四则与科学函数双引擎，支持在输入中直接求值。
- **符号快输**：`/xx` 快捷符号输入与空格续写。
- **极简时钟**：键盘内轻量时间显示。
- **剪贴板保险箱**：纯本地加密保存常用剪贴片段，接收闸门过滤 URL 凭据与随机令牌。

### 七、性能与工程纪律

- **Rust 核心 + JNI 单门面**：查询、缓存、状态与富上下文策略集中于 `rust_core`，
  JNI 仅做类型转换；只读 mmap 加载 12 MB 索引与前缀表。
- **UI 热路径优化**：`Choreographer` 单槽帧合并 + flush-before-read 契约、单槽最新快照、
  `inputRevision` 代际校验、布局签名缓存，避免陈旧候选与重复测量。
- **分位数验收**：按键回放 p50 / p90 / p99、compose p99、commit p50 与 RSS 均有预算门禁。

---

## 安装输入法

1. 下载 [Releases 中的公开版 APK](https://github.com/abcRiverDoc/WubiCandidateIME/releases/latest)，在 Android 8.0（API 28）及以上设备安装。
2. 打开系统「设置 → 系统 → 语言和输入法」，启用「五笔候选工具输入法」。
3. 在任意输入框切换至该输入法即可使用。
4. 从应用抽屉打开「五笔候选工具 · 设置」可调整皮肤、候选分组、AI、语音与词库。

> 本仓库提供源码与标准 98 词库构建脚本。完整 APK 构建还需要本地 Android SDK / NDK
> 以及离线语音模型资产（见下方「从源码构建」）。

## 使用输入法

- 直接按 98 五笔编码输入；候选条显示编码与拆分提示。
- 数字键选字，空格上屏第一候选，回车直接上屏当前编码。
- `Shift` 切换中英；`/` 触发符号快输；在编码栏长按可进行候选编辑。
- 编码栏右侧的语句提示可直接点按上屏，长按隐藏当前提示。
- 设置页提供「从标准 98 词库源文件重建索引」：当手动修改 `wubi98.db` 后，
  可一键恢复索引一致性。

## 定制输入法

- 设置页按功能分组，点标题展开/收起，每组一行摘要。
- 可调整：键帽皮肤与色彩层次、候选分组与字号、悬浮卡高度与位置、键盘高度、
  语句提示开关、AI 补全开关、离线语音开关、外部反查词典导入与启用上限。
- 词库源文件位于 `dict/wubi98_standard.txt`（UTF-8，`编码<TAB>词条<TAB>权重<TAB>全码`），
  由 `tools/make_standard98_dict.py` 从 `dict/98wubi-tables/` 的公有领域码表生成。

### 从源码构建

```bash
# 1. 从标准 98 码表生成 UTF-8 词库表与 SQLite 索引库
python tools/make_standard98_dict.py

# 2. 生成 Rust 核心读取的二进制索引与前缀表
python tools/make_native_index.py
python tools/make_prefix_table.py

# 3. 校验发布包词库与隐私约束
python tools/verify_release.py

# 4. Rust 核心自检（需 Rust 1.101.0+）
cd rust_core && cargo test --lib
```

构建 APK 时还需准备 Android SDK（API 37）、Android NDK r30、离线 ASR 模型资产
（`assets/asr/`）以及本地签名密钥；仓库不含这些大体积第三方资产。

## 致谢

### 输入方案与词库

- **标准 98 五笔码表**：[yanhuacuo/98wubi-tables](https://github.com/yanhuacuo/98wubi-tables)，
  采用 The Unlicense 发布至公有领域；本项目的默认词库完全由其生成，不含任何私有词库数据。
- 候选窗工作区钳制、性能缓存与语句提示机制分别借鉴了开源输入法社区的设计思路，
  仅移植思路，未复制第三方代码。

### 引用的开源软件

- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（Apache-2.0）：端侧离线语音识别
- [Rime / librime](https://github.com/rime/librime)（BSD-3-Clause）：输入法词库与方案格式参考
- [Weasel 小狼毫](https://github.com/rime/weasel)（GPLv3）：README 结构与输入法工程实践参考
- [TypewriterIME](https://github.com/Im-Midi/TypewriterIME)（MIT）：拟物键帽下沉回弹思路参考
- [rime.toy](https://github.com/fxliang/rime.toy)（GPL-3.0）：host/UI 解耦与单槽快照架构思路参考
- Rust 标准库与 `jni`、`libc` crates

## 问题与反馈

发现 bug 或有功能建议，欢迎在本仓库提交 [Issue](../../issues)，
也欢迎提交 [Pull Request](../../pulls)。

## 赞赏

如果这个项目对你有帮助，欢迎扫码赞赏支持开发：

<img src="docs/sponsor.jpg" alt="赞赏码" width="240" />

谢谢！
