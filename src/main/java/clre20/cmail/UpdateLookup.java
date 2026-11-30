package clre20.cmail;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/**
 * 查 GitHub 最新發布版本：讀 https://github.com/&lt;repo&gt;/releases/latest 的轉址（Location 標頭），
 * 不走 api.github.com，所以不受每小時 60 次的 API 上限影響。
 * 每次查詢用一條虛擬執行緒（不佔平台執行緒、用完即結束），沒有常駐執行緒。
 */
public final class UpdateLookup {

    private static final Pattern REPO = Pattern.compile("[A-Za-z0-9_.\\-]{1,100}/[A-Za-z0-9_.\\-]{1,100}");
    private static final String TAG_PATH = "/releases/tag/";

    private UpdateLookup() {
    }

    /**
     * 最新發布的標籤（已去掉 v 前綴）；沒有任何發布時結果為 null；連線失敗時以例外結束。
     */
    public static CompletableFuture<String> latest(String repo, String userAgent) {
        CompletableFuture<String> f = new CompletableFuture<>();
        Thread.ofVirtual().name("update-check").start(() -> {
            try {
                f.complete(fetch(repo, userAgent));
            } catch (Exception e) {
                f.completeExceptionally(e);
            }
        });
        return f;
    }

    private static String fetch(String repo, String userAgent) throws IOException {
        if (repo == null || !REPO.matcher(repo).matches()) {
            throw new IOException("invalid repository: " + repo);
        }
        HttpURLConnection c = (HttpURLConnection) URI.create("https://github.com/" + repo + "/releases/latest")
                .toURL().openConnection();
        try {
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod("HEAD");
            c.setConnectTimeout(10_000);
            c.setReadTimeout(10_000);
            c.setRequestProperty("User-Agent", userAgent == null ? "Minecraft-Plugin-UpdateCheck" : userAgent);
            int code = c.getResponseCode();
            if (code == 404) {
                return null;
            }
            if (code / 100 != 3) {
                throw new IOException("HTTP " + code);
            }
            String location = c.getHeaderField("Location");
            int i = location == null ? -1 : location.indexOf(TAG_PATH);
            if (i < 0) {
                // 沒有任何發布時會轉到 /releases
                return null;
            }
            String tag = location.substring(i + TAG_PATH.length());
            int q = tag.indexOf('?');
            if (q >= 0) {
                tag = tag.substring(0, q);
            }
            return strip(URLDecoder.decode(tag, StandardCharsets.UTF_8));
        } finally {
            c.disconnect();
        }
    }

    /** 去掉 v 前綴與空白。 */
    public static String strip(String v) {
        String s = v == null ? "" : v.trim();
        return s.startsWith("v") || s.startsWith("V") ? s.substring(1) : s;
    }

    /**
     * 比較版本號（會先去掉 v）。1.2.10 &gt; 1.2.9；有預發布標記的比正式版舊（1.0.0-beta &lt; 1.0.0）；
     * 每段只取開頭的數字（1beta2 視為 1，不會變成 12）。
     */
    public static int compare(String a, String b) {
        String x = strip(a);
        String y = strip(b);
        String[] xs = x.split("[-+]", 2);
        String[] ys = y.split("[-+]", 2);
        String[] xp = xs[0].split("\\.");
        String[] yp = ys[0].split("\\.");
        for (int i = 0; i < Math.max(xp.length, yp.length); i++) {
            long xi = i < xp.length ? leadingNumber(xp[i]) : 0;
            long yi = i < yp.length ? leadingNumber(yp[i]) : 0;
            if (xi != yi) {
                return Long.compare(xi, yi);
            }
        }
        boolean xPre = xs.length > 1 && !xs[1].isEmpty();
        boolean yPre = ys.length > 1 && !ys[1].isEmpty();
        if (xPre != yPre) {
            return xPre ? -1 : 1;
        }
        return xPre ? xs[1].compareTo(ys[1]) : 0;
    }

    private static long leadingNumber(String s) {
        int end = 0;
        while (end < s.length() && end < 18 && Character.isDigit(s.charAt(end))) {
            end++;
        }
        return end == 0 ? 0 : Long.parseLong(s.substring(0, end));
    }
}
