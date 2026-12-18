/**
  ******************************************************************************
  * @file    l610.c
  * @brief   L610 4G 模块 AT 状态机：连接华为云 IoTDA，定时上报心率
  ******************************************************************************
  * 硬件连接：
  *     STM32 PA9  (USART1_TX) ---> L610 RX
  *     STM32 PA10 (USART1_RX) <--- L610 TX
  *     GND ----------------------- GND
  *     L610 仍由 USB 供电（4G 需要）
  *
  * 串口参数：115200, 8-N-1
  *
  * 状态机：
  *     BOOT --(等 2.5 s)--> AT --> ATI --(华为云版本)--> MIPCALL? 
  *          --(无 IP)--> MIPCALL=1 --> 等 2.5 s --> MIPCALL? ...
  *          --(有 IP)--> HMDIS --> HMCON --(+HMCON OK)--> READY
  *     READY：每 5 s 发一次 AT+HMPUB；连续 2 次失败回到 HMCON
  *     FAIL ：等 10 s 后从头再来
  ******************************************************************************
  */
#include "l610.h"
#include "main.h"
#include <string.h>

/* ---------------- 云端参数（与 03-配置\华为云设备配置.json 一致） ------------- */
#define L610_SERVER_IP    "YOUR_INSTANCE.st1.iotda-device.cn-north-4.myhuaweicloud.com"
#define L610_PORT_STR     "1883"
#define L610_DEVICE_ID    "YOUR_DEVICE_ID"
#define L610_DEVICE_PWD   "YOUR_DEVICE_SECRET"
#define L610_SVC          "HeartRateMonitor"
#define L610_PROP         "HeartRate"

#define L610_TOPIC        "$oc/devices/" L610_DEVICE_ID "/sys/properties/report"

#define L610_HMCON        "AT+HMCON=0,60,\"" L610_SERVER_IP "\",\"" L610_PORT_STR \
                          "\",\"" L610_DEVICE_ID "\",\"" L610_DEVICE_PWD "\",0\r\n"

#define L610_PUB_PERIOD   10000u   /* 上报周期 ms（含 2 s 波形；10 s = 8640 条/天，< 1 万配额） */
#define L610_ECG_EN       1
#define L610_ECG_N        200u     /* 波形点数：200 点 @100 Hz = 2 秒        */
#define L610_RX_MAX       1024u  /* 要装下 AT+HMPUB 的回显（~454 字符）+ 应答 */
#define L610_RETRY_MAX    3u

typedef enum
{
    ST_BOOT = 0,
    ST_AT,
    ST_ATI,
    ST_IPQ,
    ST_DIAL,
    ST_WAIT_IP,
    ST_HMDIS,
    ST_HMCON,
    ST_READY,
    ST_FAIL
} l610_state_t;

static UART_HandleTypeDef s_Uart;
static uint8_t  s_RxByte;
static char     s_Rx[L610_RX_MAX];
static volatile uint16_t s_RxLen;

static l610_state_t s_St = ST_BOOT;
static uint32_t s_Tick;        /* 当前状态/命令的起始时刻 */
static uint32_t s_NextPub;     /* 下一次上报时刻       */
static uint8_t  s_Retry;       /* 当前命令重试次数     */
static uint8_t  s_DialTry;     /* 拨号尝试次数         */
static uint8_t  s_Err;         /* 连续上报失败次数     */
static uint8_t  s_Pending;     /* 1 = 正在等 HMPUB 响应 */

/* ---------------------------------------------------------------- 工具 */
static void rx_clear(void)
{
    __disable_irq();
    s_RxLen = 0u;
    s_Rx[0] = '\0';
    __enable_irq();
}

static uint8_t rx_has(const char *token)
{
    return (strstr(s_Rx, token) != 0) ? 1u : 0u;
}

static uint8_t u32_str(uint32_t v, char *buf)
{
    char tmp[12];
    uint8_t n = 0u;
    uint8_t i;

    if (v == 0u)
    {
        buf[0] = '0';
        buf[1] = '\0';
        return 1u;
    }
    while ((v > 0u) && (n < 10u))
    {
        tmp[n++] = (char)('0' + (uint8_t)(v % 10u));
        v /= 10u;
    }
    for (i = 0u; i < n; i++)
    {
        buf[i] = tmp[n - 1u - i];
    }
    buf[n] = '\0';
    return n;
}

/* Base64 编码（ECG 波形用） */
static const char s_B64Tbl[] =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

static uint16_t b64_encode(const uint8_t *src, uint16_t n, char *dst)
{
    uint16_t i = 0u, o = 0u;

    while ((uint16_t)(i + 3u) <= n)
    {
        uint32_t v = ((uint32_t)src[i] << 16) | ((uint32_t)src[i + 1u] << 8) | src[i + 2u];
        dst[o++] = s_B64Tbl[(v >> 18) & 63u];
        dst[o++] = s_B64Tbl[(v >> 12) & 63u];
        dst[o++] = s_B64Tbl[(v >> 6) & 63u];
        dst[o++] = s_B64Tbl[v & 63u];
        i += 3u;
    }
    if ((uint16_t)(n - i) == 1u)
    {
        uint32_t v = (uint32_t)src[i] << 16;
        dst[o++] = s_B64Tbl[(v >> 18) & 63u];
        dst[o++] = s_B64Tbl[(v >> 12) & 63u];
        dst[o++] = '=';
        dst[o++] = '=';
    }
    else if ((uint16_t)(n - i) == 2u)
    {
        uint32_t v = ((uint32_t)src[i] << 16) | ((uint32_t)src[i + 1u] << 8);
        dst[o++] = s_B64Tbl[(v >> 18) & 63u];
        dst[o++] = s_B64Tbl[(v >> 12) & 63u];
        dst[o++] = s_B64Tbl[(v >> 6) & 63u];
        dst[o++] = '=';
    }
    dst[o] = '\0';
    return o;
}

static uint16_t build_json(char *out, uint16_t cap, uint16_t hr, const char *b64)
{
    char num[12];
    (void)cap;
    strcpy(out, "{\"services\":[{\"service_id\":\"");
    strcat(out, L610_SVC);
    strcat(out, "\",\"properties\":{\"");
    strcat(out, L610_PROP);
    strcat(out, "\":");
    (void)u32_str((uint32_t)hr, num);
    strcat(out, num);
    if (b64 != 0)
    {
        strcat(out, ",\"ECG\":\"");
        strcat(out, b64);
        strcat(out, "\"");
    }
    strcat(out, "}}]}");
    return (uint16_t)strlen(out);
}

static void escape_json(const char *src, char *dst)
{
    while (*src != '\0')
    {
        if (*src == '"')
        {
            *dst++ = '\\';
            *dst++ = '"';
        }
        else
        {
            *dst++ = *src;
        }
        src++;
    }
    *dst = '\0';
}

static void l610_send(const char *cmd)
{
    rx_clear();
    (void)HAL_UART_Transmit(&s_Uart, (uint8_t *)cmd, (uint16_t)strlen(cmd), 500u);
    s_Tick = HAL_GetTick();
}

static void l610_resend(void)
{
    switch (s_St)
    {
    case ST_AT:   l610_send("AT\r\n");            break;
    case ST_ATI:  l610_send("ATI\r\n");           break;
    case ST_IPQ:  l610_send("AT+MIPCALL?\r\n");   break;
    case ST_DIAL: l610_send("AT+MIPCALL=1\r\n");  break;
    case ST_HMCON:l610_send(L610_HMCON);          break;
    default: break;
    }
}

static void retry_or_fail(void)
{
    s_Retry++;
    if (s_Retry >= L610_RETRY_MAX)
    {
        s_Retry = 0u;
        s_Err   = 1u;
        s_St    = ST_FAIL;
        s_Tick  = HAL_GetTick();
    }
    else
    {
        l610_resend();
    }
}

static void l610_publish(uint16_t hr)
{
    static char json[520];
    static char esc[700];
    static char cmd[860];
    static char b64buf[280];
    static uint8_t wave[L610_ECG_N];
    char num[12];
    uint16_t len;
    uint16_t wn;

    wn = Ecg_ExportWave(wave, (uint16_t)L610_ECG_N);
    (void)b64_encode(wave, wn, b64buf);

    len = build_json(json, (uint16_t)sizeof(json), hr, b64buf);
    escape_json(json, esc);
    (void)u32_str((uint32_t)len, num);

    strcpy(cmd, "AT+HMPUB=1,\"");
    strcat(cmd, L610_TOPIC);
    strcat(cmd, "\",");
    strcat(cmd, num);
    strcat(cmd, ",\"");
    strcat(cmd, esc);
    strcat(cmd, "\"\r\n");

    l610_send(cmd);
}

/* ---------------------------------------------------------------- 接口 */
void L610_Init(void)
{
    GPIO_InitTypeDef gp = {0};

    __HAL_RCC_GPIOA_CLK_ENABLE();
    __HAL_RCC_USART1_CLK_ENABLE();

    gp.Pin       = GPIO_PIN_9 | GPIO_PIN_10;
    gp.Mode      = GPIO_MODE_AF_PP;
    gp.Pull      = GPIO_PULLUP;
    gp.Speed     = GPIO_SPEED_FREQ_VERY_HIGH;
    gp.Alternate = GPIO_AF7_USART1;
    HAL_GPIO_Init(GPIOA, &gp);

    s_Uart.Instance          = USART1;
    s_Uart.Init.BaudRate     = 115200u;
    s_Uart.Init.WordLength   = UART_WORDLENGTH_8B;
    s_Uart.Init.StopBits     = UART_STOPBITS_1;
    s_Uart.Init.Parity       = UART_PARITY_NONE;
    s_Uart.Init.Mode         = UART_MODE_TX_RX;
    s_Uart.Init.HwFlowCtl    = UART_HWCONTROL_NONE;
    s_Uart.Init.OverSampling = UART_OVERSAMPLING_16;
    (void)HAL_UART_Init(&s_Uart);

    HAL_NVIC_SetPriority(USART1_IRQn, 3u, 0u);
    HAL_NVIC_EnableIRQ(USART1_IRQn);
    (void)HAL_UART_Receive_IT(&s_Uart, &s_RxByte, 1u);

    rx_clear();
    s_St     = ST_BOOT;
    s_Tick   = HAL_GetTick();
    s_Retry  = 0u;
    s_DialTry= 0u;
    s_Err    = 0u;
    s_Pending= 0u;
}

void L610_Task(uint16_t heartRate)
{
    uint32_t now = HAL_GetTick();

    switch (s_St)
    {
    case ST_BOOT:
        if ((now - s_Tick) >= 2500u)
        {
            s_Retry = 0u;
            l610_send("AT\r\n");
            s_St = ST_AT;
        }
        break;

    case ST_AT:
        if (rx_has("OK") != 0u)
        {
            s_Retry = 0u;
            l610_send("ATI\r\n");
            s_St = ST_ATI;
        }
        else if ((now - s_Tick) >= 1000u)
        {
            retry_or_fail();
        }
        break;

    case ST_ATI:
        if (rx_has("16000.1208") != 0u)
        {
            s_Retry  = 0u;
            s_DialTry = 0u;
            l610_send("AT+MIPCALL?\r\n");
            s_St = ST_IPQ;
        }
        else if ((rx_has("ERROR") != 0u) || ((now - s_Tick) >= 1500u))
        {
            retry_or_fail();
        }
        break;

    case ST_IPQ:
        if (rx_has("+MIPCALL: 1") != 0u)
        {
            s_Retry = 0u;
            l610_send("AT+HMDIS\r\n");
            s_St = ST_HMDIS;
        }
        else if ((rx_has("+MIPCALL: 0") != 0u) || (rx_has("OK") != 0u))
        {
            if (s_DialTry >= 8u)
            {
                s_St   = ST_FAIL;
                s_Err  = 1u;
                s_Tick = now;
            }
            else
            {
                s_DialTry++;
                l610_send("AT+MIPCALL=1\r\n");
                s_St = ST_DIAL;
            }
        }
        else if ((now - s_Tick) >= 2000u)
        {
            retry_or_fail();
        }
        break;

    case ST_DIAL:
        if ((rx_has("OK") != 0u) || (rx_has("+MIPCALL") != 0u))
        {
            s_St   = ST_WAIT_IP;
            s_Tick = now;
        }
        else if ((now - s_Tick) >= 5000u)
        {
            retry_or_fail();
        }
        break;

    case ST_WAIT_IP:
        if ((now - s_Tick) >= 2500u)
        {
            l610_send("AT+MIPCALL?\r\n");
            s_St = ST_IPQ;
        }
        break;

    case ST_HMDIS:
        if ((now - s_Tick) >= 600u)
        {
            s_Retry = 0u;
            l610_send(L610_HMCON);
            s_St = ST_HMCON;
        }
        break;

    case ST_HMCON:
        if ((rx_has("HMCON OK") != 0u) || (rx_has("HMCONOK") != 0u))
        {
            s_Retry   = 0u;
            s_Err     = 0u;
            s_Pending = 0u;
            s_NextPub = now + 1000u;
            s_St      = ST_READY;
        }
        else if (rx_has("ERROR") != 0u)
        {
            retry_or_fail();
        }
        else if ((now - s_Tick) >= 12000u)
        {
            retry_or_fail();
        }
        break;

    case ST_READY:
        if (s_Pending != 0u)
        {
            if ((rx_has("HMPUB OK") != 0u) || (rx_has("HMPUBOK") != 0u))
            {
                s_Pending = 0u;
                s_Err     = 0u;
                s_NextPub = now + L610_PUB_PERIOD;
            }
            else if ((rx_has("ERROR") != 0u) || ((now - s_Tick) >= 4000u))
            {
                s_Pending = 0u;
                s_Err++;
                if (s_Err >= 2u)
                {
                    s_Err = 0u;
                    l610_send(L610_HMCON);
                    s_St = ST_HMCON;
                }
                else
                {
                    s_NextPub = now + 1500u;
                }
            }
        }
        else if ((int32_t)(now - s_NextPub) >= 0)
        {
            l610_publish(heartRate);
            s_Pending = 1u;
        }
        break;

    case ST_FAIL:
        if ((now - s_Tick) >= 10000u)
        {
            s_St      = ST_BOOT;
            s_Tick    = now;
            s_Retry   = 0u;
            s_DialTry = 0u;
        }
        break;

    default:
        s_St = ST_BOOT;
        break;
    }
}

const char *L610_StatusText(void)
{
    if (s_St == ST_READY)
    {
        return "OK";
    }
    if (s_St == ST_FAIL)
    {
        return "ER";
    }
    return "..";
}

uint8_t L610_HasError(void)
{
    return (s_St == ST_FAIL) ? 1u : 0u;
}

/* ---------------------------------------------------------------- 中断 */
void HAL_UART_RxCpltCallback(UART_HandleTypeDef *huart)
{
    if (huart->Instance == USART1)
    {
        if (s_RxLen < (uint16_t)(L610_RX_MAX - 1u))
        {
            s_Rx[s_RxLen++] = (char)s_RxByte;
            s_Rx[s_RxLen]   = '\0';
        }
        (void)HAL_UART_Receive_IT(&s_Uart, &s_RxByte, 1u);
    }
}

void USART1_IRQHandler(void)
{
    HAL_UART_IRQHandler(&s_Uart);
}
