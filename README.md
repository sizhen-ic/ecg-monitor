# 心电监测系统（STM32 + 4G + 华为云 IoTDA + Android + AI 诊断）

一个可跑通的端到端小系统：STM32 采集心电、算出心率 → 广和通 L610（4G Cat.1）
→ MQTT 上报华为云 IoTDA → 安卓 APP 实时显示 → 可调用 DeepSeek 生成监护提示。

> ⚠️ 本项目是电子学基础课程的实验作品，**不是医疗器械**，任何输出都不能用于诊断或治疗。

---

## 一、系统结构

```
 心电前端 ──► STM32F429            ┌──────────────┐
            ADC1_IN12(PC2)        │ 华为云 IoTDA  │
            TIM6 500 Hz 采样       │  设备影子     │
            心率算法(迟滞+不应期)    └──────┬───────┘
                │ USART1 115200          │ HTTPS(衍生AK/SK)
                ▼                        ▼
            L610 (4G Cat.1) ──MQTT──► 安卓 APP
                                     心率大字 + 趋势 / 波形 / 频谱
                                     点「AI 诊断」→ DeepSeek
```

- **固件**：STM32F429IGTx，ADC + TIM6 定时采样，50 Hz 二阶 IIR 陷波 + 5 点滑动平均，
  迟滞门限检测 R 波 → 平均 RR 间隔算 BPM；串口 AT 状态机负责拨号、连华为云，
  每 10 秒上报一次 `HeartRate` + `ECG` 波形（base64，100 Hz，2 s）
- **云端**：IoTDA 产品/设备/物模型（服务 `HeartRateMonitor`，属性 `HeartRate` int、`ECG` string）
- **APP**：WebView 壳 + 原生后台线程，每 2 秒读一次设备影子；底部三个标签页
  「心率趋势 / 心电波形 / 频谱 FFT」；背景的心跳与心电波形速度随心率线性变化（60/HR 秒一拍）；
  心率异常（>120 或 <50）自动触发 AI 诊断，也可手动点击
- **AI**：DeepSeek `deepseek-chat`，把最近约 3 分钟的心率序列和统计交给模型生成提示

---

## 二、目录结构

```
.
├── app/                       Android 工程（WebView + 原生轮询）
│   └── src/main/
│       ├── java/.../MainActivity.java   轮询、AI 诊断、JS 桥
│       ├── java/.../HwCloud.java        IoTDA 衍生 AK/SK 签名
│       └── assets/index.html            界面（SVG 动画背景）
├── firmware/                  STM32 侧 L610 驱动
│   ├── l610.c / l610.h        AT 状态机 + 报文拼装 + Base64
│   ├── ecg_wave_export.c      main.c 里的波形导出函数（Ecg_ExportWave）
│   └── README.md              接线与移植说明
├── .github/workflows/build-apk.yml      push 即构建 APK 并发 Release
├── build.gradle / settings.gradle       Android 构建脚本
└── README.md
```

---

## 三、快速开始

### 1. 华为云

1. 开通 IoTDA（区域按需，示例用华北-北京四）
2. 创建产品：协议 MQTT、数据格式 JSON
3. 添加服务 `HeartRateMonitor`，属性 `HeartRate`（int，可读，单位 bpm）和
   `ECG`（string，可读，最大 1024）
4. 注册设备，记下**设备 ID** 和**自设密钥**
5. 在「总览 → 接入信息」抄下两种地址：
   - **设备接入地址**：`xxxx.st1.iotda-device.<region>.myhuaweicloud.com:1883`（给模组用）
   - **应用接入地址**：`xxxx.st1.iotda-app.<region>.myhuaweicloud.com`（给 APP 用）
6. 在「我的凭证」创建**访问密钥**，得到 AK/SK；同一页「项目列表」里抄下项目 ID

### 2. 固件

把 `firmware/l610.c` 里三个宏改成你自己的：

```c
#define L610_SERVER_IP    "YOUR_INSTANCE.st1.iotda-device.cn-north-4.myhuaweicloud.com"
#define L610_DEVICE_ID    "YOUR_DEVICE_ID"
#define L610_DEVICE_PWD   "YOUR_DEVICE_SECRET"
```

接线：

| STM32 | L610 |
| --- | --- |
| PA9（USART1_TX） | RX |
| PA10（USART1_RX） | TX |
| GND | GND |

模组用 USB 供电；插好 SIM 卡后如果 `AT+CPIN?` 不是 `READY`，发一次 `AT+CFUN=1,1` 复位。

### 3. APP

安装 APK 后点右上角 ⚙，填 4 项：

| 项 | 从哪来 |
| --- | --- |
| 华为云 AK / SK | 我的凭证 → 访问密钥 |
| 应用接入地址 | 接入信息 → HTTPS 那一行（去掉 `https://`） |
| 项目 ID | 我的凭证 → 项目列表 → 对应 region |
| 设备 ID | IoTDA 设备详情 |
| DeepSeek API Key（可选） | platform.deepseek.com → API keys |

### 4. 自己编译 APK

```bash
# 需要 JDK 17 + Android SDK (platform 34 / build-tools 34.0.0) + Gradle 8.7
gradle assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

> 工程路径必须全英文，AGP 8.x 对非 ASCII 路径会直接报错。

推送代码到 `main` 后，GitHub Actions 会自动构建并把 APK 发到 Releases。

---

## 四、波形上报与消息配额

`HeartRate` 和 `ECG` 在**同一条**属性上报里发出，每 **10 秒**一条：

```json
{"services":[{"service_id":"HeartRateMonitor","properties":{"HeartRate":75,"ECG":"<base64 268 字符>"}}]}
```

- `ECG`：最近 2 秒的波形，100 Hz（500 Hz 每 5 点平均）→ 200 个 8 位采样（0–255 ↔ 0–3.3 V）
  → base64（268 字符）。固件 `Ecg_ExportWave()`（`firmware/ecg_wave_export.c`）负责导出
- APP 解码后画「心电波形」页；「频谱 FFT」页把 200 点补零到 256 点做基 2 FFT，横轴 0–50 Hz

**为什么是 10 秒**：IoTDA 免费单元 S0 每天 10,000 条消息。

| 周期 | 条/天 | 是否超 |
| --- | --- | --- |
| 2 s | 43,200 | ❌ 超（约 5.5 小时用完） |
| 5 s | 17,280 | ❌ |
| **10 s** | **8,640** | ✅ |

另外，L610 的 `AT+HMPUB` 单条指令有长度上限（实测 482 字符 OK / 486 ERR），
对应 JSON 载荷约 383 字节 → 一条消息最多塞 222 个采样点。
想更连续可以改小 `L610_PUB_PERIOD`（短时演示可以，注意配额）。

---

## 五、几个踩过的坑

1. **IoTDA 标准版/企业版的签名是「衍生」的**
   基础版用通用的 `SDK-HMAC-SHA256`；标准版必须用 `V11-HMAC-SHA256`，
   密钥要先做 HKDF 派生：
   `derivedKey = HKDF-SHA256(ikm=SK, salt=AK, info="YYYYMMDD/region/iotda")`。
   用错一律 401。
2. **CanonicalURI 末尾要补 `/`**
   服务端会把 `/v3/projects` 规范成 `/v3/projects/` 再验签，不补就签名不匹配。
3. **用「设备影子」而不是「查询设备属性」**
   `/devices/{id}/properties` 是向设备下发实时查询，设备不回就挂起超时；
   `/devices/{id}/shadow` 直接返回最近一次上报值，毫秒级，离线也能看最后的值。
4. **`AT+HMPUB` 的长度字段是 JSON 载荷的字节数**
   心率两位数 78、三位数 79，手写极容易错，所以固件里用 `strlen()` 现算。
5. **模组插拔 SIM 后不会自动重新识别**
   需要 `AT+CFUN=1,1` 或断电重启，否则 `AT+CPIN?` 一直 ERROR。
6. **`+MIPCALL` 有两种返回格式**
   `+MIPCALL: 0`（未拨号）和 `+MIPCALL: 1,10.x.x.x`（已拨号），解析要都兼容。
7. **`AT+HMPUB` 有长度上限**
   实测一行最多约 482 字符（payload 383 B），超了回 `+HMPUB ERR:1`。
8. **串口接收缓冲要装得下「回显 + 应答」**
   模组会把整条 AT 指令回显：带波形后 `AT+HMPUB` 一行 ~454 字符，加 `+HMPUB OK`
   约 470 字符，RX 缓冲只有 384 就会把应答截掉 → 表现为发布超时、反复重连。改到 1024 即可。
9. **烧录完 -Os 优化后 RAM 地址会变**
   pyOCD 调试读变量用的地址要从新的 `.map` 里重新取。

---

## 六、免责声明

本项目仅用于教学演示：

- 心率算法未做严格的医学验证，传感器与前端也非医疗级
- AI 提示由大语言模型生成，可能出错，**不能替代医生**
- 如出现胸痛、晕厥、呼吸困难等症状，请立即就医
