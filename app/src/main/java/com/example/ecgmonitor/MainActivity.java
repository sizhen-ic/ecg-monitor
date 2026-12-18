package com.example.ecgmonitor;

import android.app.Activity;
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

    private volatile String reportJson = "{\"seq\":0,\"status\":\"idle\",\"text\":\"\",\"auto\":false}";
    private volatile int reportSeq = 0;
    private volatile boolean diagnosing = false;
    private long lastAutoMs = 0L;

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
                                if (age >= 0 && age <= 30 && !evt.equals(lastEvt)) {
                                    lastEvt = evt;
                                    addSample(hr);
                                    maybeAutoDiagnose(hr);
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
        sb.append("\n请输出一份简短的中文监护提示，包含：1) 是否在成人静息正常范围（60-100 bpm）；"
                + "2) 趋势（升高/下降/平稳）；3) 可能的影响因素；4) 建议（复测/休息/就医）。"
                + "结尾必须注明：本提示由 AI 生成，不能替代医生诊断，如出现胸痛、晕厥、呼吸困难请立即就医。"
                + "控制在 220 字以内。");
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
                .put("content", "你是一名严谨的心电监护助手，只根据给定心率数据做常识性提示，不做确诊。"));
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
