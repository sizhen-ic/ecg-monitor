/* ================================================================= */
/* 波形上报导出：取最近 maxOut 个 100 Hz 采样点（每 5 点平均），转 8 位   */
/* 返回值 = 实际点数                                                  */
/* ================================================================= */
uint16_t Ecg_ExportWave(uint8_t *out, uint16_t maxOut)
{
  uint16_t n = (uint16_t)(ECG_ADC_N / 5u);   /* 最多 480 点 = 4.8 s @100 Hz */
  uint16_t head, i, j;

  if (n > maxOut) { n = maxOut; }

  __disable_irq();
  head = s_AdcHead;
  __enable_irq();

  for (i = 0u; i < n; i++)
  {
    uint16_t p = (uint16_t)((head + (uint16_t)ECG_ADC_N
                - (uint16_t)((n - i) * 5u)) % (uint16_t)ECG_ADC_N);
    float acc = 0.0f;
    int32_t v;

    for (j = 0u; j < 5u; j++)
    {
      uint16_t q = (uint16_t)(p + j);
      if (q >= (uint16_t)ECG_ADC_N) { q = (uint16_t)(q - (uint16_t)ECG_ADC_N); }
      acc += s_Filt[q];
    }
    acc /= 5.0f;

    v = (int32_t)(acc * (255.0f / ECG_VREF_MV) + 0.5f);
    if (v < 0) { v = 0; }
    if (v > 255) { v = 255; }
    out[i] = (uint8_t)v;
  }
  return n;
}

