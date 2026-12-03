# CyIME Lite（自用精简版输入法）

> **声明**：本项目为个人自用 Android 输入法，基于开源项目 [Cyletix/CyIME](https://github.com/Cyletix/CyIME) 进行深度裁剪与定制，保留其核心离线拼音输入引擎（`librime` + 雾凇拼音 `rime-ice`），并对原版做了大量功能精简、内存/功耗优化与仿微信输入法 26 键交互改造。遵循原项目 **GPL-3.0** 开源协议。

---

## 核心特性

### 1. 纯离线、零冗余、低功耗
- **彻底剔除重型与外围模块**（净删约 54 万行代码与资源）：
  - 移除语音识别/实时字幕（`sherpa-onnx` / ASR）、手写与公式识别（`KaTeX`）、拍照 OCR（`OpenCV` / `CameraX`）、本地大模型与推理服务（`ONNX Runtime` / `CyLM`）、离线翻译。
  - 移除插件市场、日语/笔画/仓颉/欧语系方案、滑行输入、剪贴板云同步、短信验证码监听、通讯录联想、计算器、打字统计、应用内更新、二维码扫描与代码编辑器。
  - 剔除 `INTERNET`、`RECORD_AUDIO`、`CAMERA`、`READ_CONTACTS`、`RECEIVE_SMS` 等权限，移除 `:asr`、`:ocr`、`:inference` 三个独立后台进程。
- **静置零 CPU 占用**：
  - 消除按键 60fps 无限重组循环、替换 Jetpack Compose 原生 `Popup` 的 120fps 轮询、仅在拼音编辑光标存在时闪烁、Release 版关闭无用后台轮询与文件日志。
  - 键盘收起、展开静置及候选静置状态下均为 **0.0% CPU 占用**；收起 15 秒后自动回收闲置内存与联想引擎缓存。

### 2. 仿微信输入法 26 键交互与 UI
- **底排 5 键布局**：`[123] [中/英] [空格] [。] [回车]`（点击句号、上滑逗号；仅在「前往」时显示微信绿白字）。
- **上滑与长按符号**：上滑字母键输入键帽正上方符号；长按字母格弹出该格全部可输入符号，支持滑动选择。
- **中文模式分词键**：中文输入时 Shift 键自动变为 `'词` 分词键。
- **`u'` 部件拆字反查**：输入 `u` 后按 `'词` 分词符（`u'`，如 `u'huohuo` → `炎 yan`、`炏`）进入拆字模式，与 `U盘`、`usb` 等 `u` 开头中英词零冲突，自动过滤系统字体无法渲染的扩展区生僻字并在候选旁显示拼音读音。
- **横屏悬浮键盘**：横屏默认启用悬浮键盘（可在设置中关闭）。
- **系统内嵌自动填充（Inline Autofill）**：优化浅色/深色模式下密码管理器内嵌填充条的对比度与视觉表现。

### 3. 精简设置与动态词库管理
将原版 40+ 个复杂设置页精简为 **7 个直观入口**：
1. **外观与大小**（深色模式、配色主题、键盘高度、横屏悬浮键盘）
2. **按键手感**（震动、音效、气泡提示）
3. **打字与联想**（离线词组联想、空格选联想词）
4. **词库管理**（支持动态开关雾凇扩展词库 `ext`、腾讯词向量大词库 `tencent` 及 19 个内置专业/兴趣细胞词库，一键重新编译生效）
5. **本地剪贴板**（纯离线 Room 本地保存）
6. **省电与内存**（查看堆占用、一键释放缓存）
7. **关于**

---

## 构建说明

- **环境要求**：JDK 21、Android SDK、CMake `3.22.1`、NDK `27.0.12077973`
- **拉取子模块**：
  ```bash
  git submodule update --init --recursive
  ```
- **编译 Release APK**（仅构建 `arm64-v8a`，已启用 R8 压缩）：
  ```bash
  ./gradlew :app:assembleRelease --no-daemon
  ```
  产物位于 `app/build/outputs/apk/release/CyIME-Lite-1.0.0-lite-arm64.apk`。

更多开发细节与改造记录请参见 [handoff.md](./handoff.md)。

---

## 致谢与许可

- 本项目基于 [Cyletix/CyIME](https://github.com/Cyletix/CyIME) 裁剪修改，核心引擎基于 [librime](https://github.com/rime/librime) 与 [rime-ice（雾凇拼音）](https://github.com/iDvel/rime-ice)。
- 遵循 **GNU General Public License v3.0 (GPL-3.0)** 开源协议。
