/**
  ******************************************************************************
  * @file    l610.h
  * @brief   L610 4G 模块：连接华为云 IoTDA 并上报心率
  ******************************************************************************
  */
#ifndef __L610_H
#define __L610_H

#ifdef __cplusplus
extern "C" {
#endif

#include <stdint.h>

/* 初始化 USART1（PA9=TX, PA10=RX, 115200-8-N-1）并启动接收中断 */
void L610_Init(void);

/* 主循环里反复调用：内部是非阻塞状态机 */
void L610_Task(uint16_t heartRate);

/* 给 LCD 显示用："OK" 已连上 / ".." 连接中 / "ER" 出错重试 */
/* main.c 提供：导出最近 100 Hz 的 8 位波形，返回点数 */
uint16_t    Ecg_ExportWave(uint8_t *out, uint16_t maxOut);

const char *L610_StatusText(void);
uint8_t     L610_HasError(void);

#ifdef __cplusplus
}
#endif

#endif /* __L610_H */
