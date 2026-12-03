package top.srcrs.workbuddy;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * WorkBuddy 接口用的极简 HTTP 客户端。
 *
 * <p>对应上游脚本里的 requests 会话，保留了三个关键行为：</p>
 * <ul>
 *   <li>不读环境代理（等价 {@code trust_env=False}），避免 Actions/青龙的代理干扰；</li>
 *   <li>不校验证书（上游全部请求都带 {@code verify=False}）；</li>
 *   <li>非 2xx 也返回响应体，由调用方按业务码判定，而不是抛异常。</li>
 * </ul>
 *
 * @author srcrs
 */
public final class WbHttp {

    /** 逐行回调，用于 SSE 流式对话 */
    public interface LineHandler {
        void onLine(String line);
    }

    private static final SSLSocketFactory TRUST_ALL;
    private static final HostnameVerifier TRUST_ANY = new HostnameVerifier() {
        @Override
        public boolean verify(String hostname, SSLSession session) {
            return true;
        }
    };

    static {
        SSLSocketFactory factory = null;
        try {
            TrustManager[] trustAll = new TrustManager[]{new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }};
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trustAll, new SecureRandom());
            factory = context.getSocketFactory();
        } catch (Exception ignored) {
            // 拿不到就用默认工厂，请求仍会走系统证书链
        }
        TRUST_ALL = factory;
    }

    private WbHttp() {
    }

    /**
     * 一次响应：状态码 + 原始文本
     */
    public static final class Resp {

        private final int status;
        private final String text;

        private Resp(int status, String text) {
            this.status = status;
            this.text = text == null ? "" : text;
        }

        public int status() {
            return status;
        }

        public String text() {
            return text;
        }

        public boolean ok() {
            return status >= 200 && status < 300;
        }

        /**
         * 解析 JSON；非 JSON（401 空体、HTML 错误页）返回 null，不抛异常
         */
        public JSONObject json() {
            return parse(text);
        }

        /**
         * 解析 JSON，失败给空对象，方便链式取值
         */
        public JSONObject jsonOrEmpty() {
            JSONObject value = parse(text);
            return value == null ? new JSONObject() : value;
        }
    }

    public static JSONObject parse(String text) {
        if (text == null || text.trim().isEmpty()) {
            return null;
        }
        try {
            Object value = JSON.parse(text);
            return value instanceof JSONObject ? (JSONObject) value : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static Map<String, String> headers(String... pairs) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (pairs[i] != null && pairs[i + 1] != null) {
                map.put(pairs[i], pairs[i + 1]);
            }
        }
        return map;
    }

    public static Resp get(String url, Map<String, String> headers, int timeoutSeconds) {
        return request("GET", url, headers, null, timeoutSeconds);
    }

    public static Resp post(String url, Map<String, String> headers, String body, int timeoutSeconds) {
        return request("POST", url, headers, body, timeoutSeconds);
    }

    /**
     * 带指数退避的重试 POST：网络错误与 5xx 重试，4xx 不重试
     */
    public static Resp postRetry(String url, Map<String, String> headers, String body,
                                 int retries, int gapSeconds, int timeoutSeconds) {
        Resp last = new Resp(0, "");
        for (int i = 1; i <= Math.max(1, retries); i++) {
            Resp resp = post(url, headers, body, timeoutSeconds);
            last = resp;
            boolean retryable = resp.status() == 0 || resp.status() >= 500;
            if (!retryable || i >= Math.max(1, retries)) {
                return resp;
            }
            sleep(gapSeconds * i);
        }
        return last;
    }

    /**
     * 流式 POST（SSE）：逐行回调，读超时/网络异常直接结束
     */
    public static int postStream(String url, Map<String, String> headers, String body,
                                 int timeoutSeconds, LineHandler handler) {
        HttpURLConnection conn = null;
        try {
            conn = open("POST", url, headers, body, timeoutSeconds);
            int status = conn.getResponseCode();
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (stream == null) {
                return status;
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    handler.onLine(line);
                }
            } finally {
                closeQuietly(reader);
            }
            return status;
        } catch (Exception e) {
            return 0;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static Resp request(String method, String url, Map<String, String> headers,
                                String body, int timeoutSeconds) {
        HttpURLConnection conn = null;
        try {
            conn = open(method, url, headers, body, timeoutSeconds);
            int status = conn.getResponseCode();
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            return new Resp(status, readAll(stream));
        } catch (Exception e) {
            return new Resp(0, "");
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static HttpURLConnection open(String method, String url, Map<String, String> headers,
                                          String body, int timeoutSeconds) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        if (conn instanceof HttpsURLConnection) {
            HttpsURLConnection https = (HttpsURLConnection) conn;
            if (TRUST_ALL != null) {
                https.setSSLSocketFactory(TRUST_ALL);
            }
            https.setHostnameVerifier(TRUST_ANY);
        }
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(Math.max(5, timeoutSeconds) * 1000);
        conn.setInstanceFollowRedirects(true);
        conn.setUseCaches(false);
        // 部分网关对 gzip 响应处理不一致，统一要原始文本
        conn.setRequestProperty("Accept-Encoding", "identity");
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                conn.setRequestProperty(entry.getKey(), entry.getValue());
            }
        }
        if (body != null) {
            conn.setDoOutput(true);
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(payload.length);
            OutputStream out = conn.getOutputStream();
            try {
                out.write(payload);
                out.flush();
            } finally {
                closeQuietly(out);
            }
        }
        return conn;
    }

    private static String readAll(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        int read;
        try {
            while ((read = stream.read(chunk)) != -1) {
                buffer.write(chunk, 0, read);
            }
        } finally {
            closeQuietly(stream);
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
            // 忽略关闭异常
        }
    }

    public static void sleep(double seconds) {
        if (seconds <= 0) {
            return;
        }
        try {
            Thread.sleep((long) (seconds * 1000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
