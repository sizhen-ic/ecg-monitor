package com.example.ecgmonitor;

import android.app.Activity;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.speech.tts.TextToSpeech;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 心电监测 APP：
 *  - 每 2 秒读华为云 IoTDA 设备影子，拿到最近的心率
 *  - 记录最近 10 分钟的心率序列
 *  - 心率超范围（>120 或 <50）自动调用 DeepSeek 生成诊断；也可手动点「AI 诊断」
 */
public class MainActivity extends Activity {

    private static final String DEF_HOST = "";
    private static final String DEF_PROJECT = "";
    private static final String DEF_DEVICE = "";
    private static final String DEF_REGION = "cn-north-4";

    private static final int HI = 120;
    private static final int LO = 50;
    private static final long AUTO_COOLDOWN_MS = 90_000L;

    private WebView web;
    private SharedPreferences sp;

    private volatile String stateJson =
            "{\"ok\":false,\"hr\":null,\"err\":\"启动中…\",\"cfg\":false}";

    /** 心率历史：{时间戳ms, 心率} */
    private final ArrayList<long[]> hist = new ArrayList<>();
    private volatile String lastEvt = "";
    private volatile String lastEcg = "";

    private volatile String reportJson = "{\"seq\":0,\"status\":\"idle\",\"text\":\"\",\"auto\":false}";
    private volatile int reportSeq = 0;
    private volatile boolean diagnosing = false;
    private long lastAutoMs = 0L;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private volatile int ttsLang = 0;   // 0=不可用 1=中文 2=英文
    private ToneGenerator toneGen;
    private long lastVoiceMs = 0L;
    private static final long VOICE_COOLDOWN_MS = 60_000L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = getSharedPreferences("ecg", MODE_PRIVATE);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.addJavascriptInterface(new Bridge(), "Ecg");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");

        startPoller();

        tts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
            @Override
            public void onInit(int status) {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    try {
                        tts.setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build());
                    } catch (Exception ignored) {
                    }
                    int r = tts.setLanguage(Locale.CHINA);
                    if (r != TextToSpeech.LANG_MISSING_DATA
                            && r != TextToSpeech.LANG_NOT_SUPPORTED) {
                        ttsLang = 1;   // 中文语音可用
                    } else {
                        int r2 = tts.setLanguage(Locale.US);
                        if (r2 != TextToSpeech.LANG_MISSING_DATA
                                && r2 != TextToSpeech.LANG_NOT_SUPPORTED) {
                            ttsLang = 2;   // 只有英文语音
                        }
                    }
                    ttsReady = (ttsLang != 0);
                }
            }
        });
    }

    @Override
    protected void onDestroy() {
        try {
            if (tts != null) {
                tts.stop();
                tts.shutdown();
            }
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    private String get(String key, String def) {
        String v = sp.getString(key, "");
        return (v == null || v.isEmpty()) ? def : v;
    }

    private boolean configured() {
        return !sp.getString("ak", "").isEmpty()
                && !sp.getString("sk", "").isEmpty()
                && !get("host", "").isEmpty()
                && !get("project", "").isEmpty()
                && !get("device", "").isEmpty();
    }

    private void publish(boolean ok, Integer hr, String evt, String err, String ecg, long age) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", ok);
            o.put("hr", (hr == null) ? JSONObject.NULL : hr);
            o.put("evt", evt == null ? "" : evt);
            o.put("err", err == null ? "" : err);
            o.put("ecg", ecg == null ? "" : ecg);
            o.put("age", age);
            o.put("cfg", configured());
            stateJson = o.toString();
        } catch (Exception ignored) {
        }
    }

    private long ageSeconds(String evt) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date d = f.parse(evt);
            return (System.currentTimeMillis() - d.getTime()) / 1000L;
        } catch (Exception e) {
            return -1;
        }
    }

    private void addSample(int hr) {
        synchronized (hist) {
            hist.add(new long[]{System.currentTimeMillis(), hr});
            while (hist.size() > 400) {
                hist.remove(0);
            }
        }
    }

    private void startPoller() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    if (!configured()) {
                        publish(false, null, "", "未配置：点右上角齿轮填 AK/SK", "", -1);
                    } else {
                        try {
                            String body = HwCloud.queryShadow(
                                    sp.getString("ak", ""),
                                    sp.getString("sk", ""),
                                    get("host", DEF_HOST),
                                    get("project", DEF_PROJECT),
                                    get("device", DEF_DEVICE),
                                    get("region", DEF_REGION));
                            Integer hr = null;
                            String evt = "";
                            String ecg = "";
                            JSONObject o = new JSONObject(body);
                            JSONArray arr = o.getJSONArray("shadow");
                            for (int i = 0; i < arr.length(); i++) {
                                JSONObject svc = arr.getJSONObject(i);
                                JSONObject rep = svc.optJSONObject("reported");
                                if (rep == null) {
                                    continue;
                                }
                                JSONObject props = rep.optJSONObject("properties");
                                if (props != null && props.has("HeartRate")) {
                                    hr = props.optInt("HeartRate", 0);
                                    evt = rep.optString("event_time", "");
                                    ecg = props.optString("ECG", "");
                                    break;
                                }
                            }
                            if (hr == null) {
                                publish(false, null, "", "设备还没有上报过 HeartRate", "", -1);
                            } else {
                                long age = ageSeconds(evt);
                                publish(true, hr, evt, "", ecg, age);
                                lastEcg = ecg;
                                if (age >= 0 && age <= 30 && !evt.equals(lastEvt)) {
                                    lastEvt = evt;
                                    addSample(hr);
                                    maybeAutoDiagnose(hr);
                                    maybeVoiceAlarm(hr);
                                }
                            }
                        } catch (Exception e) {
                            String msg = e.getMessage();
                            if (msg == null) {
                                msg = e.toString();
                            }
                            if (msg.contains("401") || msg.contains("Authentication")) {
                                msg = "AK/SK 不对，或签名被拒";
                            }
                            publish(false, null, "", msg, "", -1);
                        }
                    }
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- 语音报警
    private void maybeVoiceAlarm(int hr) {
        if (hr <= 0) {
            return;
        }
        if (!(hr > HI || hr < LO)) {
            return;
        }
        if (!sp.getBoolean("voice", true)) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastVoiceMs < VOICE_COOLDOWN_MS) {
            return;
        }
        lastVoiceMs = now;
        speakAlarm(hr);
    }

    private void speakAlarm(int hr) {
        try {
            if (tts != null && ttsLang == 1) {
                String text = (hr > HI)
                        ? "心率异常报警。当前心率 " + hr + " 次每分钟，高于正常范围，请及时关注。"
                        : "心率异常报警。当前心率 " + hr + " 次每分钟，低于正常范围，请及时关注。";
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ecg_alarm");
            } else if (tts != null && ttsLang == 2) {
                String text = (hr > HI)
                        ? "Heart rate alarm. Current heart rate " + hr + " beats per minute, above the normal range."
                        : "Heart rate alarm. Current heart rate " + hr + " beats per minute, below the normal range.";
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ecg_alarm");
            } else {
                beepAlarm();   // 没有可用 TTS 时，用提示音兜底
            }
        } catch (Exception e) {
            beepAlarm();
        }
    }

    private void beepAlarm() {
        try {
            if (toneGen == null) {
                toneGen = new ToneGenerator(AudioManager.STREAM_ALARM, 100);
            }
            toneGen.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1200);
        } catch (Exception ignored) {
        }
    }

    private void maybeAutoDiagnose(int hr) {
        long now = System.currentTimeMillis();
        // hr == 0 表示设备还没算出有效心率（没接信号源），不触发告警
        if (hr <= 0) {
            return;
        }
        if ((hr > HI || hr < LO) && (now - lastAutoMs > AUTO_COOLDOWN_MS) && !diagnosing) {
            lastAutoMs = now;
            diagnoseAsync(true, hr);
        }
    }

    // ---------------------------------------------------------------- AI 诊断
    private void diagnoseAsync(final boolean auto, final int hrNow) {
        if (diagnosing) {
            return;
        }
        final String key = sp.getString("dskey", "").trim();
        if (key.isEmpty()) {
            reportJson = "{\"seq\":" + (++reportSeq) + ",\"status\":\"error\",\"auto\":" + auto
                    + ",\"text\":\"还没有配置 DeepSeek API Key，请在设置里填写\"}";
            return;
        }
        diagnosing = true;
        reportJson = "{\"seq\":" + (++reportSeq) + ",\"status\":\"running\",\"auto\":" + auto
                + ",\"text\":\"\"}";

        new Thread(new Runnable() {
            @Override
            public void run() {
                int seq = reportSeq;
                try {
                    String prompt = buildPrompt(auto, hrNow);
                    String text = callDeepSeek(key, prompt);
                    reportJson = "{\"seq\":" + seq + ",\"status\":\"done\",\"auto\":" + auto
                            + ",\"text\":" + JSONObject.quote(text) + "}";
                } catch (Exception e) {
                    String msg = e.getMessage();
                    if (msg == null) {
                        msg = e.toString();
                    }
                    reportJson = "{\"seq\":" + seq + ",\"status\":\"error\",\"auto\":" + auto
                            + ",\"text\":" + JSONObject.quote("诊断失败：" + msg) + "}";
                } finally {
                    diagnosing = false;
                }
            }
        }).start();
    }

    private String buildPrompt(boolean auto, int hrNow) {
        StringBuilder sb = new StringBuilder();
        long now = System.currentTimeMillis();
        int n;
        long[] copy;
        synchronized (hist) {
            n = hist.size();
            copy = new long[n * 2];
            for (int i = 0; i < n; i++) {
                copy[i * 2] = hist.get(i)[0];
                copy[i * 2 + 1] = hist.get(i)[1];
            }
        }
        sb.append("患者心率序列（单位 bpm，来自单导联心电采集设备，每 2 秒一个点，从旧到新）：\n");
        int start = Math.max(0, n - 90);
        for (int i = start; i < n; i++) {
            sb.append((now - copy[i * 2]) / 1000).append("秒前=").append(copy[i * 2 + 1]).append("  ");
        }
        sb.append("\n\n");
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE, sum = 0, cnt = 0;
        for (int i = start; i < n; i++) {
            int v = (int) copy[i * 2 + 1];
            min = Math.min(min, v);
            max = Math.max(max, v);
            sum += v;
            cnt++;
        }
        if (cnt > 0) {
            sb.append("统计：平均 ").append(sum / cnt).append("，最低 ").append(min)
                    .append("，最高 ").append(max).append("，样本 ").append(cnt).append(" 个。\n");
        }
        sb.append("当前心率：").append(hrNow).append(" bpm。\n");
        if (auto) {
            sb.append("【系统告警】当前心率超出安全范围（>120 或 <50），请重点说明风险与处理建议。\n");
        }
        sb.append("\n");
        sb.append(buildWaveSection());
        sb.append("\n请结合【心率序列】和【心电波形】输出一份简短的中文监护提示，包含："
                + "1) 心率是否在成人静息正常范围（60-100 bpm）；"
                + "2) 心率趋势（升高/下降/平稳）；"
                + "3) 波形形态与节律：R 波是否规律出现、R-R 间期是否均匀、QRS 是否异常增宽、"
                + "有无明显基线漂移或噪声（区分伪差与真实波形）；"
                + "4) 可能的影响因素；5) 建议（复测/休息/就医）。"
                + "若波形数据缺失或质量差要明确说明，不要臆造波形细节。"
                + "结尾必须注明：本提示由 AI 生成，不能替代医生诊断，如出现胸痛、晕厥、呼吸困难请立即就医。"
                + "控制在 220 字以内。");
        return sb.toString();
    }

    /** 把最近一次上报的 ECG 波形（200 点 8 位、100 Hz）整理成给模型看的文字：统计特征 + 50 点轮廓 */
    private String buildWaveSection() {
        String e = lastEcg == null ? "" : lastEcg.trim();
        if (e.isEmpty()) {
            return "【心电波形】本次上报没有波形数据（设备只上传了心率，没有 ECG 字段）。\n";
        }
        byte[] w;
        try {
            w = android.util.Base64.decode(e, android.util.Base64.DEFAULT);
        } catch (Exception ex) {
            return "【心电波形】波形数据解码失败。\n";
        }
        int n = w.length;
        if (n < 20) {
            return "【心电波形】数据太短（" + n + " 点），无法分析。\n";
        }

        int mn = 255, mx = 0, sum = 0;
        for (int i = 0; i < n; i++) {
            int v = w[i] & 0xff;
            if (v < mn) mn = v;
            if (v > mx) mx = v;
            sum += v;
        }
        double mean = (double) sum / n;

        double dsum = 0;
        for (int i = 1; i < n; i++) dsum += Math.abs((w[i] & 0xff) - (w[i - 1] & 0xff));
        double noise = dsum / (n - 1);

        double bmin = 1e9, bmax = -1e9;
        for (int i = 0; i + 20 <= n; i += 5) {
            double s = 0;
            for (int j = 0; j < 20; j++) s += (w[i + j] & 0xff);
            double a = s / 20.0;
            if (a < bmin) bmin = a;
            if (a > bmax) bmax = a;
        }

        double thr = mean + 0.55 * (mx - mean);
        int lastPeak = -100, peaks = 0, rrSum = 0, rrCnt = 0, qrsSum = 0;
        double rrSum2 = 0;
        StringBuilder rrTxt = new StringBuilder();
        for (int i = 1; i < n - 1; i++) {
            int v = w[i] & 0xff;
            if (v >= (w[i - 1] & 0xff) && v >= (w[i + 1] & 0xff) && v > thr && i - lastPeak >= 15) {
                peaks++;
                if (lastPeak > 0) {
                    int rr = (i - lastPeak) * 10;
                    rrSum += rr; rrCnt++; rrSum2 += (double) rr * rr;
                    rrTxt.append(rr).append(' ');
                }
                lastPeak = i;
                double half = mean + 0.3 * (v - mean);
                int l = i, r = i;
                while (l > 0 && (w[l - 1] & 0xff) > half) l--;
                while (r < n - 1 && (w[r + 1] & 0xff) > half) r++;
                qrsSum += (r - l + 1) * 10;
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("【心电波形】最近一次上报的波形：单导联，100 Hz，").append(n)
          .append(" 个采样点（").append(n / 100.0).append(" 秒），8 位量化 0–255 线性对应 0–3300 mV。\n");
        sb.append("程序自动提取的波形特征：\n");
        int amp = mx - mn;
        sb.append("- 幅度：最小 ").append(mn).append("，最大 ").append(mx)
          .append("，峰峰值 ").append(amp).append("（约 ").append(Math.round(amp * 3300.0 / 255.0))
          .append(" mV），均值 ").append(Math.round(mean)).append("\n");
        if (amp < 20) {
            sb.append("- 波形几乎是一条直线（幅度过小，可能没有接信号源或幅度很低）\n");
        }
        if (peaks > 0) {
            sb.append("- 检出 R 波 ").append(peaks).append(" 个");
            if (rrCnt > 0) {
                double rrMean = (double) rrSum / rrCnt;
                double var = rrSum2 / rrCnt - rrMean * rrMean;
                double sdnn = Math.sqrt(Math.max(0, var));
                sb.append("；R-R 间期（ms）：").append(rrTxt.toString().trim())
                  .append("；平均 ").append(Math.round(rrMean)).append(" ms → 约 ")
                  .append(Math.round(60000.0 / rrMean)).append(" bpm；SDNN ")
                  .append(Math.round(sdnn)).append(" ms")
                  .append(sdnn < 20 ? "（节律规整）" : (sdnn < 50 ? "（轻度不齐）" : "（明显不齐）"));
            } else {
                sb.append("（2 秒内不足 2 个，无法计算 R-R 间期）");
            }
            if (qrsSum > 0) sb.append("；QRS 宽度约 ").append(Math.round((double) qrsSum / peaks)).append(" ms");
            sb.append("\n");
        } else {
            sb.append("- 未检出清晰的 R 波（可能幅度低、噪声大或不是典型心电波形）\n");
        }
        sb.append("- 高频噪声（相邻点差均值）：").append(Math.round(noise * 10) / 10.0);
        sb.append(noise < 6 ? "（较低）" : (noise < 15 ? "（中等）" : "（较高，可能有干扰/伪差）")).append("\n");
        sb.append("- 基线漂移（20 点滑动平均的峰峰值）：").append(Math.round(bmax - bmin)).append("\n");

        sb.append("- 波形轮廓（从旧到新，每 4 点取 1，0–255 的数）：");
        for (int i = 0; i < n; i += 4) {
            sb.append(w[i] & 0xff);
            if (i + 4 < n) sb.append(',');
        }
        sb.append("\n");
        return sb.toString();
    }

    private String callDeepSeek(String key, String prompt) throws Exception {
        HttpURLConnection c = (HttpURLConnection)
                new URL("https://api.deepseek.com/chat/completions").openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Authorization", "Bearer " + key);
        c.setConnectTimeout(15000);
        c.setReadTimeout(120000);

        JSONObject body = new JSONObject();
        body.put("model", "deepseek-chat");
        JSONArray msgs = new JSONArray();
        msgs.put(new JSONObject().put("role", "system")
                .put("content", "你是一名严谨的心电监护助手，只根据给定心率数据和单导联心电波形特征做常识性提示，不做确诊；波形数据缺失或质量差时要说明。"));
        msgs.put(new JSONObject().put("role", "user").put("content", prompt));
        body.put("messages", msgs);
        body.put("temperature", 0.3);
        body.put("max_tokens", 800);
        body.put("stream", false);

        byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
        OutputStream os = c.getOutputStream();
        os.write(data);
        os.close();

        int code = c.getResponseCode();
        InputStream in = (code >= 400) ? c.getErrorStream() : c.getInputStream();
        String resp = readAll(in);
        c.disconnect();
        if (code != 200) {
            throw new Exception("HTTP " + code + " " + resp);
        }
        JSONObject o = new JSONObject(resp);
        return o.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content");
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        in.close();
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- JS 桥
    public class Bridge {
        @JavascriptInterface
        public String state() {
            return stateJson;
        }

        @JavascriptInterface
        public String config() {
            try {
                JSONObject o = new JSONObject();
                o.put("ak", sp.getString("ak", ""));
                o.put("sk", sp.getString("sk", ""));
                o.put("host", get("host", DEF_HOST));
                o.put("project", get("project", DEF_PROJECT));
                o.put("device", get("device", DEF_DEVICE));
                o.put("region", get("region", DEF_REGION));
                o.put("dskey", sp.getString("dskey", ""));
                o.put("voice", sp.getBoolean("voice", true));
                o.put("tts", ttsReady);
                return o.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void save(String json) {
            try {
                JSONObject o = new JSONObject(json);
                SharedPreferences.Editor ed = sp.edit();
                ed.putString("ak", o.optString("ak", "").trim());
                ed.putString("sk", o.optString("sk", "").trim());
                ed.putString("host", o.optString("host", DEF_HOST).trim());
                ed.putString("project", o.optString("project", DEF_PROJECT).trim());
                ed.putString("device", o.optString("device", DEF_DEVICE).trim());
                ed.putString("region", o.optString("region", DEF_REGION).trim());
                ed.putString("dskey", o.optString("dskey", "").trim());
                ed.putBoolean("voice", o.optBoolean("voice", true));
                ed.apply();
                publish(false, null, "", "已保存，正在连接…", "", -1);
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public String report() {
            return reportJson;
        }

        @JavascriptInterface
        public void testVoice() {
            if (tts != null && ttsReady) {
                speakAlarm(130);
            } else {
                beepAlarm();
            }
        }

        @JavascriptInterface
        public void diagnose() {
            int hr = 0;
            synchronized (hist) {
                if (!hist.isEmpty()) {
                    hr = (int) hist.get(hist.size() - 1)[1];
                }
            }
            diagnoseAsync(false, hr);
        }
    }
}
