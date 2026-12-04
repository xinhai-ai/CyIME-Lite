# CyIME Lite 私有云端推理后端（含章·通变 + 知意）

一套专为个人自托管设计的**超轻量、低内存、零 Python 第三方依赖**双模型云端推理后端，直接支持：
- **含章·通变（Hanzhang Tongbian）**：纯 C++17 + 运行时 AVX2/FMA Q8_0 量化 GPT-2 + KV Cache + Beam Search（冷加载 ~86 ms，单次整句推理 ~30–50 ms，内存占用 < 100 MB）。
- **知意（Zhiyi zhen-feather ONNX int8）**：纯 C++17 流式 BPE 分词 + `dlopen` ONNX Runtime C API（单次前文消歧重排 **~2 ms**，双模型全加载峰值内存 **~198 MB**）。
- **按需懒加载**：根据客户端请求的 `mode`（`tongbian` / `zhiyi` / `both`）按需加载对应模型，不请求不占内存。

---

## 一、一键构建与打包

```bash
cd cloud-backend
chmod +x build_and_pack.sh

# 打包双模型（含章·通变 + 知意，约 86 MB，通过 OBS 上传到华为云 FunctionGraph，推荐 512 MB 内存）
./build_and_pack.sh both

# 或只打包单个模型（更小更快，256 MB 内存即可运行）：
./build_and_pack.sh tongbian
./build_and_pack.sh zhiyi
```

构建产物位于 `dist/`：
- `dist/fg-both.zip`（或 `fg-tongbian.zip` / `fg-zhiyi.zip`）：可直接上传华为云 FunctionGraph 的部署包
- `dist/libcyime_cloud.so`（~200 KB）：原生 C++17 推理动态库
- `dist/cyime_cloud_server`：零依赖独立 HTTP 服务器（可部署在自建 VPS / 家用主机 / 阿里云 FC）

---

## 二、部署到华为云 FunctionGraph（真 ¥0/月，免备案）

1. **创建事件函数**：
   - 运行时选择 **`Python 3.10`** 或 **`Python 3.12`**（无需安装任何 pip 依赖，推理全在 `libcyime_cloud.so` 原生 C++ 中执行）。
   - 执行入口填写：**`index.handler`**。
   - 内存规格：单模型选 **256 MB**，双模型选 **512 MB**；**最小实例数保持 0（纯按量）**；**关闭 LTS 日志投递**。
   - 上传代码：由于包含模型权重 > 40 MB，将 `dist/fg-both.zip` 上传至同区域华为云 OBS 桶，在函数代码页选「OBS 链接上传」（部署完即可从 OBS 删除 zip，OBS 存储费为 0）。
   - **不要创建任何 APIG 触发器**（避开收费的 APIG 专享版）。
2. **创建最小权限 IAM 子账号**：
   - 在华为云 IAM 新建子用户，仅授予自定义策略：允许执行 `functiongraph:function:invoke`。
   - 为该子用户创建 **AK / SK**，记录你的 **Region**（如 `cn-north-4`）、**Project ID** 与 **Function URN**。
3. **在 CyIME Lite 手机端配置**：
   - 打开 **设置 › 云端增强（含章·通变 / 知意）**，选择 `华为云 FunctionGraph`，填入 Region / Project ID / Function URN / AK / SK。
   - 按需切换模式：**关闭 / 含章·通变 / 知意 / 双模型联合**，点「测试连接」验证。

> 如需使用华为云 `Go 1.x` 运行时，已附带 `go/main.go`（cgo 复用同一份 `libcyime_cloud.so`），将华为云官方 `functiongraph-go-runtime-sdk` 解压至 `go/go-runtime` 后 `go build -o handler main.go` 即可。

---

## 三、自建服务器 / 阿里云 FC 独立运行

```bash
TONGBIAN_MODEL=./models/hanzhang-tongbian-small.qjm \
ZHIYI_DIR=./models/zhiyi-feather-onnx \
ORT_LIB=./libonnxruntime.so \
AUTH_TOKEN="your-secret-token" \
PORT=8080 \
./dist/cyime_cloud_server
```
