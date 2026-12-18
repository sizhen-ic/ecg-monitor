# STM32 侧：L610 连接华为云

`l610.c` / `l610.h` 是一个非阻塞的 AT 状态机，主循环里反复调用 `L610_Task(心率)`
即可，不阻塞采样和刷屏。

## 1. 配置

改 `l610.c` 顶部三个宏：

```c
#define L610_SERVER_IP    "YOUR_INSTANCE.st1.iotda-device.cn-north-4.myhuaweicloud.com"
#define L610_PORT_STR     "1883"
#define L610_DEVICE_ID    "YOUR_DEVICE_ID"
#define L610_DEVICE_PWD   "YOUR_DEVICE_SECRET"
```

- 接入地址是「设备接入地址」，不是「应用接入地址」
- 密钥是**注册设备时自己设置的**那个，不是平台自动生成的
- 服务名/属性名默认 `HeartRateMonitor` / `HeartRate`，与云端物模型一致

## 2. 接线

| STM32 | L610 | 说明 |
| --- | --- | --- |
| PA9（USART1_TX） | RX | 3.3 V 电平，可直接连 |
| PA10（USART1_RX） | TX | |
| GND | GND | 必须共地 |

L610 用 USB 供电（4G 需要），AT 走 UART1。

## 2.5 波形上报

`l610_publish()` 每次先调 `Ecg_ExportWave(wave, 200)`（在 `main.c`，见 `ecg_wave_export.c`）
从环形缓冲里取最近 2 s 的滤波后波形 → 100 Hz（5 点平均）→ 8 位 → Base64（268 字符），
再拼进 JSON 的 `ECG` 字段，和 `HeartRate` 一起用一条 `AT+HMPUB` 发出。

- 周期 `L610_PUB_PERIOD` = 10000 ms（8,640 条/天，< IoTDA 免费单元 1 万条/天上限）
- 一条 `AT+HMPUB` 实测最长约 482 字符（payload ≤ 383 B），200 个采样点时 payload 355 B / 行 454 字符，安全
- RX 缓冲 `L610_RX_MAX` 必须 ≥ 1024：模组会回显整条指令（454 字符）+ 应答

## 3. 状态机

```
BOOT(2.5s) → AT → ATI(验 16000.1208) → MIPCALL?
      ├─ 无 IP → MIPCALL=1 → 等 2.5s → 再查（最多 8 次）
      └─ 有 IP → HMDIS → HMCON → READY
READY：每 5 s 发一次 AT+HMPUB
      连续 2 次失败 → 回 HMCON 重连
      任一阶段重试 3 次仍失败 → FAIL，10 s 后重新开始
```

## 4. 接入到自己的工程

1. 把 `l610.c` 放进 `Core/Src`，`l610.h` 放进 `Core/Inc`
2. `stm32f4xx_hal_conf.h` 打开 `HAL_UART_MODULE_ENABLED`
3. 工程里加入 `l610.c` 和 `stm32f4xx_hal_uart.c`
4. `main()` 初始化后调用 `L610_Init()`；主循环调用 `L610_Task(当前心率)`

`l610.c` 自己实现了 `USART1_IRQHandler` 和 `HAL_UART_RxCpltCallback`，
如果工程里已占用这两个符号，需要合并而不是重复定义。

## 5. 上报报文

```
AT+HMPUB=1,"$oc/devices/<设备ID>/sys/properties/report",<长度>,"<JSON>"
```

JSON 形如：

```json
{"services":[{"service_id":"HeartRateMonitor","properties":{"HeartRate":75}}]}
```

`<长度>` 是这段 JSON 的**字节数**：心率两位数 78、三位数 79。代码里用 `strlen()`
计算，不要手写。
