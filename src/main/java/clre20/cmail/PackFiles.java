package clre20.cmail;

import java.io.File;
import java.io.IOException;
import java.util.regex.Pattern;

/**
 * 禮包範本檔案的位置：plugins/Cmail/packs/&lt;名稱&gt;.yml，名稱可以用 / 分子資料夾（例如 vip/新手禮包）。
 * 每一段只能用文字、數字、_、-，最多 3 層；並確認實際路徑仍在 packs 資料夾裡。
 */
public final class PackFiles {

    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}_-]{1,32}(/[\\p{L}\\p{N}_-]{1,32}){0,2}");

    private PackFiles() {
    }

    private static final long CACHE_MS = 10_000L;
    private static volatile java.util.List<String> cachedNames = java.util.List.of();
    private static volatile long cachedAt;

    /** 所有禮包名稱（含子資料夾，最多 3 層）；Tab 補全用，結果快取 10 秒，不會每按一次就讀硬碟。 */
    public static java.util.List<String> names(File dataFolder) {
        long now = System.currentTimeMillis();
        if (now - cachedAt < CACHE_MS) {
            return cachedNames;
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        collect(new File(dataFolder, "packs"), "", 0, out);
        java.util.Collections.sort(out);
        cachedNames = java.util.List.copyOf(out);
        cachedAt = now;
        return cachedNames;
    }

    /** 存檔後呼叫，讓補全馬上看到新的禮包。 */
    public static void invalidate() {
        cachedAt = 0;
    }

    private static void collect(File dir, String prefix, int depth, java.util.List<String> out) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (out.size() >= 500) {
                return;
            }
            String n = f.getName();
            if (f.isDirectory() && depth < 2) {
                collect(f, prefix + n + "/", depth + 1, out);
            } else if (f.isFile() && n.endsWith(".yml")) {
                out.add(prefix + n.substring(0, n.length() - 4));
            }
        }
    }

    /** 名稱不合法時回傳 null。 */
    public static File resolve(File dataFolder, String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            return null;
        }
        File packs = new File(dataFolder, "packs");
        File file = new File(packs, name + ".yml");
        try {
            String root = packs.getCanonicalPath() + File.separator;
            return file.getCanonicalPath().startsWith(root) ? file : null;
        } catch (IOException e) {
            return null;
        }
    }
}
