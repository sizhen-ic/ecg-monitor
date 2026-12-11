package com.example.ecgmonitor;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 华为云 IoTDA 标准版/企业版 应用侧接口：读设备影子（最近一次上报的属性）。
 *
 * GET https://{应用接入地址}/v5/iot/{project_id}/devices/{device_id}/shadow
 *
 * 注意：
 *  1) 标准版接入地址用「衍生 AK/SK 签名」（V11-HMAC-SHA256 + HKDF），
 *     与基础版的 SDK-HMAC-SHA256 不同，通用签名会 401；
 *  2) 用「设备影子」而不是「查询设备属性」——后者会向设备下发实时查询、
 *     设备不回就超时；影子直接返回最近一次上报值，毫秒级。
 */
public final class HwCloud {

    private HwCloud() {}

    public static String queryShadow(String ak, String sk, String host, String projectId,
                                     String deviceId, String region) throws Exception {
        String uri = "/v5/iot/" + projectId + "/devices/" + deviceId + "/shadow";

        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        String sdkDate = fmt.format(new Date());
        String dateStr = sdkDate.substring(0, 8);
        String info = dateStr + "/" + region + "/iotda";

        String canonicalUri = uri.endsWith("/") ? uri : uri + "/";
        String canonicalHeaders = "host:" + host + "\n" + "x-sdk-date:" + sdkDate + "\n";
        String signedHeaders = "host;x-sdk-date";
        String canonicalRequest = "GET\n" + canonicalUri + "\n\n"
                + canonicalHeaders + "\n" + signedHeaders + "\n" + sha256Hex("");
        String stringToSign = "V11-HMAC-SHA256\n" + sdkDate + "\n" + info + "\n"
                + sha256Hex(canonicalRequest);

        String derivedKey = hkdfHex(sk, ak, info);
        String signature = hmacHex(derivedKey, stringToSign);
        String authorization = "V11-HMAC-SHA256 Credential=" + ak + "/" + info
                + ", SignedHeaders=" + signedHeaders
                + ", Signature=" + signature;

        HttpURLConnection conn = (HttpURLConnection)
                new URL("https://" + host + uri).openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("X-Sdk-Date", sdkDate);
        conn.setRequestProperty("Authorization", authorization);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);

        int code = conn.getResponseCode();
        InputStream in = (code >= 400) ? conn.getErrorStream() : conn.getInputStream();
        String body = readAll(in);
        conn.disconnect();

        if (code != 200) {
            throw new Exception("HTTP " + code + " " + body);
        }
        return body;
    }

    /** HKDF-SHA256：extract(salt=ak, ikm=sk) → expand(info) 取 32 字节，返回 hex */
    private static String hkdfHex(String sk, String ak, String info) throws Exception {
        byte[] prk = hmacBytes(ak.getBytes(StandardCharsets.UTF_8),
                sk.getBytes(StandardCharsets.UTF_8));
        byte[] infoBytes = info.getBytes(StandardCharsets.UTF_8);
        byte[] msg = new byte[infoBytes.length + 1];
        System.arraycopy(infoBytes, 0, msg, 0, infoBytes.length);
        msg[infoBytes.length] = 0x01;
        return hex(hmacBytes(prk, msg));
    }

    private static String sha256Hex(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return hex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static String hmacHex(String key, String msg) throws Exception {
        return hex(hmacBytes(key.getBytes(StandardCharsets.UTF_8),
                msg.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] hmacBytes(byte[] key, byte[] msg) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(msg);
    }

    private static String hex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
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
}
