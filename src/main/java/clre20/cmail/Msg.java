package clre20.cmail;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * messages.yml：所有顯示文字。
 * 舊版的文字放在 config.yml（prefix、system-sender-name、gui 的 title/name/lore、messages），
 * 第一次啟動新版時會搬到 messages.yml，並從 config.yml 移除。
 */
public final class Msg {

    private static final String[] MOVED_ROOTS = {"prefix", "system-sender-name", "gui", "messages"};

    private static volatile YamlConfiguration messages = new YamlConfiguration();

    private Msg() {
    }

    /** 啟動與重載時呼叫（主執行緒，只讀寫一次檔案）。回傳補上的項目數。 */
    static int load(JavaPlugin plugin) {
        File file = new File(plugin.getDataFolder(), "messages.yml");
        FileConfiguration config = plugin.getConfig();
        boolean migrate = !file.exists();
        if (migrate) plugin.saveResource("messages.yml", false);

        YamlConfiguration defaults = new YamlConfiguration();
        try (InputStream in = plugin.getResource("messages.yml")) {
            if (in != null) defaults.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        } catch (Exception e) {
            plugin.getLogger().warning("messages.yml (jar): " + e.getMessage());
        }
        YamlConfiguration user = YamlConfiguration.loadConfiguration(file);

        boolean changed = false;
        boolean configChanged = false;
        if (migrate) {
            // 舊版 config.yml 的文字（使用者可能改過）搬過來
            for (String key : defaults.getKeys(true)) {
                if (defaults.isConfigurationSection(key) || !isMoved(key)) continue;
                if (config.contains(key, true) && !config.isConfigurationSection(key)) {
                    user.set(key, config.get(key));
                    changed = true;
                }
            }
            for (String root : MOVED_ROOTS) {
                if (root.equals("gui")) continue;
                if (config.contains(root, true)) {
                    config.set(root, null);
                    configChanged = true;
                }
            }
            for (String key : new ArrayList<>(config.getKeys(true))) {
                if (key.startsWith("gui.") && (key.endsWith(".title") || key.endsWith(".name") || key.endsWith(".lore"))) {
                    config.set(key, null);
                    configChanged = true;
                }
            }
        }

        int filled = 0;
        for (String key : defaults.getKeys(true)) {
            if (user.contains(key, true)) continue;
            if (defaults.isConfigurationSection(key)) {
                user.createSection(key);
            } else {
                user.set(key, defaults.get(key));
                filled++;
            }
            user.setComments(key, defaults.getComments(key));
        }
        if (Cmail.migrateHelpMenu(user, defaults)) changed = true;

        if (changed || filled > 0) {
            try {
                user.save(file);
            } catch (IOException e) {
                plugin.getLogger().warning("messages.yml: " + e.getMessage());
            }
        }
        if (configChanged) plugin.saveConfig();
        messages = user;
        if (migrate && changed) plugin.getLogger().info(strip(t("text.migrated")));
        return filled;
    }

    private static boolean isMoved(String key) {
        for (String root : MOVED_ROOTS) {
            if (key.equals(root) || key.startsWith(root + ".")) return true;
        }
        return false;
    }

    /** 已轉色碼的文字；pairs 為 名稱, 值, 名稱, 值…，替換 {名稱}。%prefix% 會換成前綴。 */
    public static String t(String path, Object... pairs) {
        String s = messages.getString(path);
        if (s == null) s = path;
        return apply(s, pairs);
    }

    public static List<String> lines(String path, Object... pairs) {
        List<String> raw = messages.getStringList(path);
        List<String> out = new ArrayList<>(raw.size());
        for (String s : raw) out.add(apply(s, pairs));
        return out;
    }

    private static String apply(String s, Object... pairs) {
        // 先轉模板的色碼再代入變數，避免玩家輸入的 & 被當成色碼
        s = colorize(s);
        if (s.contains("%prefix%")) s = s.replace("%prefix%", colorize(messages.getString("prefix", "&e[Cmail] &r")));
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            s = s.replace("{" + pairs[i] + "}", String.valueOf(pairs[i + 1]));
        }
        return s;
    }

    static String colorize(String s) {
        if (s.indexOf('&') < 0) return s;
        char[] c = s.toCharArray();
        for (int i = 0; i < c.length - 1; i++) {
            if (c[i] == '&' && "0123456789abcdefklmnorxABCDEFKLMNORX".indexOf(c[i + 1]) >= 0) {
                c[i] = '§';
                c[i + 1] = Character.toLowerCase(c[i + 1]);
            }
        }
        return new String(c);
    }

    private static String strip(String s) {
        return s.replaceAll("§[0-9a-fk-orx]", "");
    }
}
