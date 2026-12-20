# WhatsApp / 微信外贸双工实时语音翻译系统

一套面向外贸业务的实时双向语音通话翻译方案，支持 **「双手机外出便携独立版（Android APK，零电脑）」** 与 **「Windows PC 双声卡原型版（Python + FastAPI）」** 两种形态，并内置**外贸知识库闭环**（日常录音/导入语音 → 给出明确标准答案 → 自动增强口音热词、行业术语与 TTS 缩写发音）。

---

## 目录结构

```text
.
├── android-app/              # 手机 B 独立运行的 Android 翻译端（Kotlin + Sherpa-ONNX 离线 ASR）
│   └── app/src/main/java/com/trade/whatsapptranslator/
│       ├── audio/            # 双路音频引擎、VAD、USB/蓝牙热切换、HID 防误触拦截、前台保活服务与流式编解码
│       ├── core/             # 双工通话调度（DuplexCallController）、配置持久化（AppSettings）
│       ├── engines/          # 本地 SenseVoiceSmall ASR、云端 ASR、DeepSeek 流式翻译、Edge-TTS 长连接池
│       ├── knowledge/        # SQLite 外贸知识库（档案/术语/热词/翻译记忆/发音表/标错复盘）与检索引擎
│       └── ui/               # 通话台 / 语音训练 / 知识库 / 设置 四个页面
├── app/                      # Windows PC 端双声卡 FastAPI 原型
│   ├── audio/                # WASAPI 双声卡采集播放、VAD、防自激降敏
│   ├── core/                 # 双通道调度与回声去重
│   ├── engines/              # 硅基流动 / 阿里百炼 / DeepSeek / Edge-TTS 引擎
│   ├── knowledge/            # 本地 SQLite 知识库与语料训练接口
│   └── web/                  # 单页 Web 控制台与 WebSocket 实时字幕
├── tests/                    # Python 自动化测试（pytest）
├── config.yaml               # PC 版默认配置（不含密钥）
├── .env.example              # PC 版密钥环境变量模板
├── requirements.txt          # PC 版 Python 依赖
└── run.py                    # PC 版入口脚本
```

---

## 方案一：双手机零电脑便携版（`android-app/`，主力推荐）

外出只需 **手机 A + 手机 B + 2 张 USB-C 外置声卡 + 2 根 3.5mm 公对公音频线**，全程脱离电脑运行。

### 1. 硬件拓扑与接线

```text
[手机 A：运行 WhatsApp / 微信语音通话]
        │  USB-C
   [USB 声卡 1]  ── 3.5mm 线① (声卡1耳机口 → 声卡2麦口) ──▶ [USB 声卡 2]
                 ◀─ 3.5mm 线② (声卡2耳机口 → 声卡1麦口) ──       │  USB-C
                                                          [手机 B：运行本 Android App]
                                                                  │  蓝牙(自动优先) / 手机外放+麦
                                                            [业务员佩戴蓝牙耳机或免提]
```

- **音频自动路由与热切换**：
  - 手机 B 连上蓝牙耳机时，默认自动将「外商译文（中文）」路由到蓝牙耳机播放，并从蓝牙麦采集我方中文。
  - 蓝牙耳机未连接或通话中断开时，自动回落到手机 B 外放 + 内置麦；通话中途重新连接蓝牙也会自动切回（750ms 防抖）。
- **MediaTek 单输入 HAL 自适应保护**：
  - 部分联发科机型（如天玑 9000 `mt6983`）底层 `AudioALSAStreamManager` 同时仅允许一个全局录音设备。App 会自动检测并在启动时启用「免提听外商 + 按住说中文」分时独占模式，确保 USB 声卡 2 采集外商声音不被手机内置麦抢占。
- **USB 声卡线控误触发防护（`MediaButtonGuard`）**：
  - 针对部分双 3.5mm USB 声卡（如 AB17X）交叉对插后产生的直流偏置误触发 `HEADSETHOOK` / `MEDIA_PLAY_PAUSE` 键值，App 在通话期间自动抢占并吞掉异常媒体按键广播，防止误拉起语音助手或音乐播放器。

### 2. 端到端低延迟管线

| 阶段 | 默认引擎 | 说明与实测表现 |
| --- | --- | --- |
| **ASR（语音识别）** | **本地离线 SenseVoiceSmall INT8**（Sherpa-ONNX 2.0.4） | 免费、零网络延迟、不限额度，手机端 ARM64 实测 ~60–190ms；亦支持切换硅基流动 / 阿里百炼云端 ASR |
| **LLM（外贸翻译）** | **DeepSeek `deepseek-flash`** | 关闭思考链 + SSE 流式分句输出，自动注入命中的外贸术语表、口音纠偏与历史翻译记忆（TM） |
| **TTS（语音合成）** | **Edge-TTS WebSocket 持久化连接池 + 内存流式 MP3 解码** | 免费神经语音（`en-US-AriaNeural` / `zh-CN-XiaoxiaoNeural`），首音延迟 ~190–220ms，网络异常自动降级 Android 系统离线 TTS |

### 3. 编译与安装 Android APK

#### 前置依赖
1. **JDK 17** 与 **Android SDK**（`compileSdk 34`、`build-tools 34.0.0`）。
2. **Sherpa-ONNX 原生 AAR 包**（因体积 ~56 MB 未纳入 Git 仓库）：
   - 从 [k2-fsa/sherpa-onnx Releases](https://github.com/k2-fsa/sherpa-onnx/releases) 下载 `sherpa-onnx-2.0.4.aar`（或同系列兼容版本并同步 `android-app/app/build.gradle.kts` 中的文件名）。
   - 放置到 `android-app/app/libs/sherpa-onnx-2.0.4.aar`。
3. 配置 `android-app/local.properties`（已被 `.gitignore` 忽略），指明本地 Android SDK 路径：
   ```properties
   sdk.dir=D\:\\stage\\android
   ```

#### 编译 Debug APK
```powershell
cd android-app
gradle assembleDebug
```

编译产物位于 `android-app/app/build/outputs/apk/debug/app-debug.apk`，通过 `adb install -r` 安装到手机 B：

```powershell
adb install -r android-app/app/build/outputs/apk/debug/app-debug.apk
```

#### 手机 B 首次运行配置
1. 打开 App 进入 **「设置」** 页，填入你的 `DeepSeek API Key` 并点击保存（仅存于手机本地私有 `SharedPreferences`）。
2. 在设置页点击 **「下载离线 SenseVoice 模型」**（约 226 MB，自动通过 `hf-mirror.com` / `huggingface.co` 下载到 App 私有目录，一次下载永久离线可用）。
3. 插入 USB 声卡 2（与手机 A 的声卡 1 通过两根 3.5mm 音频线交叉对接），确认顶部状态栏显示 `USB声卡2：已接入`，点击 **「开始通话翻译」** 即可。

---

## 方案二：Windows PC 双声卡原型版（`app/`）

适合在桌面环境通过电脑连接 2 张 USB 声卡进行联调、录料训练与自动化测试。

### 1. 硬件接线（PC 版）
- **声卡 1 ↔ 手机 A（WhatsApp 外商端）**：手机 A 耳机口 → 声卡 1 麦口；声卡 1 耳机口 → 手机 A 麦口。
- **声卡 2 ↔ 手机 B（我方业务员端）**：手机 B 耳机口 → 声卡 2 麦口；声卡 2 耳机口 → 手机 B 麦口。
- 在 Windows 声音设置中关闭两张外置声卡的「侦听此设备」及所有音效增强；如同时充电产生电流声，在线路中串联 3.5mm 共地噪音隔离器。

### 2. 快速启动

```powershell
pip install -r requirements.txt
```

```powershell
Copy-Item .env.example .env
```

编辑 `.env` 填入对应的 API Key（Edge-TTS 免费无需 Key），然后启动服务：

```powershell
python run.py
```

启动后在浏览器打开 `http://127.0.0.1:8765`。

### 3. 运行单元测试

```powershell
python -m pytest -q
```

---

## 外贸知识库与持续提准闭环

Android 版与 PC 版均内置本地 SQLite 外贸知识库，支持按「产品线 / 客户分组（Profile）」隔离管理：

1. **日常录入语音并给标准答案（语音训练页）**：
   - 现场录音或导入客户 WhatsApp 语音，系统先识别并预翻译；
   - 校对真实原文（自动对比 ASR 误识词并加入口音纠偏热词），填写**明确标准翻译答案**并提炼行业术语，立即生效于后续通话。
2. **通话实时标错与挂断复盘**：
   - 通话字幕支持一键「标错」并自动留存语音切片；挂断后在待复盘列表回听并补录正确答案，持续沉淀成专属翻译记忆（TM）和 TTS 发音词典（如 `MOQ`、`FOB`、`CIF`、`T/T` 等缩写读法）。

---

## 安全与隐私说明

- 所有 API 密钥均通过本地 `.env`（PC 端）或 Android 私有 `SharedPreferences`（手机端）读取，源码、配置文件与 Git 提交记录中不包含任何真实密钥。
- 本地知识库数据库（`data/`）、通话录音切片（`*.wav`）与离线模型权重（`*.onnx`）默认均被 `.gitignore` 排除，不会意外上传。
