# CyIME Lite 开发交接文档（Handoff）

本文档记录了对开源输入法 [Cyletix/CyIME](https://github.com/Cyletix/CyIME) 进行深度裁剪、低内存/低功耗优化、设置页精简及仿微信输入法 26 键 UI 改造后的当前状态，方便后续对话或接手的 Agent 快速对齐上下文。

---

## 1. 项目概览与当前状态

- **本地仓库路径**：`D:\Project\Kotlin\CyIME`
- **应用包名（applicationId）**：`com.cyletix.cyime.lite`（内部源码 `namespace` 仍保留 `com.kingzcheung.xime`）
- **版本**：`1.0.0-lite`
- **当前分支与关键提交（`main`）**：
  - `f029e0e`：`feat: strip AI/multimodal bloat into CyIME Lite, mimic WeType 26-key UI, simplify settings, optimize memory/power`（475 files changed, 净删 ~54 万行冗余代码与资产）
  - `eae2965`：`chore: remove non-official signature integrity warning`
  - `f9985f0`：`fix(ui): swap period/comma, green enter only on Go, refine key font, remove switch overlay flash, fix inline autofill light/dark UI`
- **最新 Release APK 产物**：
  - 路径：`D:\Project\Kotlin\CyIME\app\build\outputs\apk\release\CyIME-Lite-1.0.0-lite-arm64.apk`
  - 大小：**33.58 MB**（开启 R8 压缩与资源缩减、仅构建 `arm64-v8a`，内置完整离线雾凇拼音 `rime-ice` 词库；未配置 `keystore.properties` 时自动回落使用 debug 密钥签名，可直接安装）

---

## 2. 功能边界（保留 vs 剔除）

### 已保留的核心闭环
- **26 键全拼中文输入**：基于 C++ `librime` + 离线 `rime-ice`（雾凇拼音）词库。
- **英文与符号输入**：26 键英文、数字键盘、常用符号面板、纯离线系统 Emoji 面板。
- **词组联想**：纯本地离线 `TrieAssociationEngine`（`dict-words-v1.gz`）+ `AssociationManager`（`lccc-base-v1.bin`）。
- **本地剪贴板历史**：基于 Room 3.0 的纯离线本地剪贴板（不含云同步、不含短信验证码读取）。
- **系统内嵌自动填充（Inline Autofill）**：支持密码管理器在候选栏内嵌填充账号密码。
- **智能纠错与容错**：默认开启 `cyime_final_g_correction`（如 `nin → ning`）、邻键纠错（`cyime_neighbor_correction`）、顺序/多键/漏键纠错、超级简拼与 `u/v(ü)` 互通。底层 `SpellingPatches.kt` 完整保留全套双向模糊音规则（默认关闭，暂未放回精简设置页 UI）。

### 已彻底剔除的模块与依赖
- **AI 与多模态**：语音识别与实时/通话字幕（`speech/`、`ui/caption/`、`sherpa-onnx`）、手写与数学公式识别（`handwriting/`、`assets/handwriting/`、`assets/katex/`）、拍照 OCR（`ocr/`、`camera/`、`OpenCV`、`CameraX`、`assets/ocr/`）、本地 AI 模型管理与推理框架（`model/`、`InferenceService`、`ONNX Runtime`、`CyLM`）、离线翻译（`translate/`）。
- **外围与扩展**：插件系统与商店（`:plugin-core`、`plugin/`、`plugins/`）、日语/笔画/仓颉/欧语系方案、滑行输入（`glide/`、`assets/glide_*.txt`）、剪贴板云同步与短信监听（`clipboard/sync/`、`VerificationCodeSmsReceiver`）、通讯录联想（`contacts/`）、计算器（`calculator/`、`exp4j`）、打字统计（`stats/`）、应用内更新（`update/`）、二维码（`zxing`）、手机端 YAML 代码编辑器（`rosemoe:editor`）、签名校验弹窗与 Toast（`security/`）。
- **权限与独立进程精简**（`app/src/main/AndroidManifest.xml`）：
  - 移除了 `INTERNET`、`RECORD_AUDIO`、`CAMERA`、`READ_CONTACTS`、`RECEIVE_SMS`、`REQUEST_INSTALL_PACKAGES` 等权限，以及 `:asr`、`:ocr`、`:inference` 三个独立后台进程。
  - 仅保留 `VIBRATE` 和首次词库初始化短时前台服务权限（`FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_DATA_SYNC`），完全离线。

---

## 3. 内存与功耗优化

- **原生层零 ONNX / OpenCV**：
  - `app/src/main/jni/CMakeLists.txt` 移除了 `onnxruntime`、`onnx_env`、`onnx_jni`、`handwriting_jni`、`cylm`；
  - `app/src/main/jni/librime-t9/src/t9_sentence_scorer.cc` 改为零依赖 no-op stub；
  - `app/src/main/jni/cmake/CyimeRimeSources.cmake` 移除了 `CYLM_ORT` 宏；
  - `app/src/main/jni/cmake/Rime.cmake` 与 `librime_jni/rime_jni.cc` 移除了 `cyime_azookey` 日语插件。
- **关闭高耗电视觉特效与动画**：
  - `ui/theme/KeyboardBackgroundMotion.kt`、`ui/keyboard/KeyboardBackgroundMotionLayer.kt` 短路，消除 20fps 背景动画协程；
  - `ui/theme/FrostedGlassBackground.kt` 短路为轻量纯色绘制，不分配毛玻璃大 `Bitmap`；
  - `ui/theme/CyMotion.kt` 所有切页与面板过渡时长改为 `0ms`，`cySwapFadeIn` / `cyPopupEnter` 短路返回 `this`（消除切页卡顿与离屏 `graphicsLayer` 开销）；
  - 默认关闭按键音、按键动画/炫光、按键气泡（`SettingsPreferences.kt`、`DeviceKeyEffectDefaults.kt`）。
- **内存回收**：
  - `XimeApplication.kt` 将 Coil 内存缓存由 16 MB 缩减至 2 MB，并在 `onTrimMemory` 触发回收；
  - `service/HeapReclaim.kt` 收起键盘 15 秒后异步回收闲置 Java 堆内存（最小间隔 3 分钟）。
  - MuMu 模拟器实测堆占用：Java Heap ~31 MB，Native Heap ~22 MB。

---

## 4. 仿微信输入法 26 键 UI 与 UX 改造

- **主题与配色**（`ui/theme/WeTypeTheme.kt`、`app/src/main/assets/xime.yaml`）：
  - 默认主题 `wetype`，`dark_mode: 2`（跟随系统）。
  - 浅色：背景 `#E5E6EB`、字母/空格键 `#FFFFFF`（1dp 底阴影）、功能键 `#C5C9D0`、前往键 `#23C891` + `#FFFFFF`、选中候选 `#07C160`。
  - 深色：背景 `#191919`、字母/空格键 `#383838`、功能键 `#2B2B2B`、前往键 `#07C160` + `#FFFFFF`、选中候选 `#23C891`。
- **尺寸、圆角、字号与布局**：
  - 默认竖屏键盘高度：`DEFAULT_KEYBOARD_HEIGHT_PERCENT = 44`（`SettingsPreferences.kt`）；
  - 顶部边缘平直（`roundedKeyboardTop` 默认 `false`），键帽圆角 `6dp`，26 键间距 `spacing_x: 5.5, spacing_y: 10`（`xime.yaml`）；
  - 中文 26 键默认显示大写字母，隐藏左下角下滑符号提示与功能键角标；
  - 字母顶部数字/符号角标改为**正上方居中**（`KeyButton.kt`）；
  - 基准字号由 `18.sp` 调小至 `16.5.sp`（`KeyboardKeyMetrics.kt`），字母与角标均不加粗（`FontWeight.Normal`）。
- **底栏与交互细节**：
  - 去掉空格右侧多余句号键（`qwertyPeriodKey` 默认 `false`）；
  - **中/英切换键与 `123` 数字键位置互换**（`KeyboardLayout.kt`）：左侧为 `!@#` → `中/英` → 标点，右侧为 `空格` → `123` → `回车`；
  - **逗号与句号上下互换**（`QwertyRowOptions.kt`）：点击输入句号（`。`/`.`），上滑输入逗号（`，`/`,`）；
  - **回车键仅在 `"前往"` 时显示微信绿 + 白字**，正常换行使用默认功能键灰底黑字（`KeyboardLayout.kt`）；
  - **移除待输入栏（候选栏）左侧 `<` 箭头**（`CandidateBar.kt`：`val cancelAtLeft = false`）；
  - **消除切回输入法时的遮罩闪烁**（`KeyboardView.kt` 的 `DeployLoadingOverlay`：600ms 内热加载不显示遮罩）。
- **密码管理器内嵌自动填充 UI 修复**：
  - 移除了 `InlineSuggestionManager.kt` 对背景图 `setTint(textColor)` 的错误染色，重做 `res/drawable/bg_inline_suggestion_light.xml`（白底 `#FFFFFF` + `#D0D4DC` 边框 + `#191919` 字）和 `bg_inline_suggestion_dark.xml`（深灰底 `#36393F` + `#525760` 边框 + `#F2F2F2` 字），保留密码管理器原色图标。

---

## 5. 设置页面精简结构

原 40+ 个复杂设置页已精简为 **6 个简洁直观的日常语言入口**：
- 路由：`app/src/main/java/com/kingzcheung/xime/ui/settings/SettingsRoutes.kt`
- 导航宿主：`SettingsScreen.kt`（关闭页面转场动画）
- 首页：`SettingsMainScreen.kt`（顶部两步启用状态卡片 + 6 入口）
- 子页面实现：`SimpleSettingsPages.kt`
  1. **外观与大小**（跟随系统/浅色/深色、配色主题、键盘高度滑块）
  2. **按键手感**（按键震动、按键音效、按键气泡）
  3. **打字与联想**（词组联想、空格选联想词）
  4. **本地剪贴板**（保留条数上限、一键清空未置顶记录）
  5. **省电与内存**（查看 Java 堆占用、手动释放闲置内存）
  6. **关于**（版本号与纯离线说明）
- 首次引导：`SetupWizardScreen.kt`（两步启用，无模型下载向导）。

---

## 6. 本机编译环境与常用命令

- **本机环境**：JDK 21、Android SDK `D:\Android\Sdk`（已写入 `local.properties`）、CMake `3.22.1`、NDK `27.0.12077973`（`app/build.gradle.kts` 已改为 `ndkVersion = "27.0.12077973"`）。
- **编译 Release 包**：
  ```powershell
  cd D:\Project\Kotlin\CyIME
  .\gradlew.bat :app:assembleRelease --no-daemon
  ```
- **多设备指定安装到真机或模拟器**：
  ```powershell
  D:\Android\Sdk\platform-tools\adb.exe devices
  D:\Android\Sdk\platform-tools\adb.exe -s <设备序列号> install -r "D:\Project\Kotlin\CyIME\app\build\outputs\apk\release\CyIME-Lite-1.0.0-lite-arm64.apk"
  ```

---

## 7. 后续开发注意事项

1. **Boost 源码已缓存**：位于 `app/src/main/jni/boost`（Boost 1.89.0），不要随意删除，否则 CMake 重新从 GitHub 下载可能因网络中断触发 hash 校验失败。
2. **`assets/rime` 子模块必须保留**：`RimeConfigHelper` 初始化强依赖 `assets/rime/default.yaml` 和 `symbols.yaml`；多余的五笔/简拼旧词库已在 `app/build.gradle.kts` 的 `ignoreAssetsPatterns` 中排除，不会打入 APK。
3. **Windows 换行符**：`app/build-logic/tasks-chinese.gradle.kts` 中已针对 Windows CRLF 做了 `.replace("\r\n", "\n")` 兼容处理。
4. **若需给用户开放双向模糊音开关**：直接复用现成的 `com.kingzcheung.xime.settings.SpellingPatches.Fuzzy`，在 `SimpleSettingsPages.kt` 的 `SimpleTypingSettingsScreen` 中增加勾选组即可。
