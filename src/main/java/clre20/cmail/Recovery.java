package clre20.cmail;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 寫不進資料庫、玩家又不在線上（或插件正在停用）時的附件暫存：
 * 存成 plugins/Cmail/recovery/&lt;玩家 UUID&gt;/&lt;時間&gt;.yml，啟動時與 1 分鐘後自動放回成寄給本人的郵件，成功後刪除檔案。
 * 只在資料庫出錯時才會用到，平常不讀寫硬碟。
 */
final class Recovery {

    private static final AtomicBoolean SCHEDULED = new AtomicBoolean();
    private static final long RETRY_TICKS = 20L * 60;

    private Recovery() {
    }

    private static File root(Cmail plugin) {
        return new File(plugin.getDataFolder(), "recovery");
    }

    /** 存下附件（任何執行緒都可呼叫）。連檔案都寫不了時才記錄遺失內容。 */
    static void save(Cmail plugin, UUID owner, List<ItemStack> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        File dir = new File(root(plugin), owner.toString());
        File file = new File(dir, System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8) + ".yml");
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new java.io.IOException(dir.getPath());
            }
            YamlConfiguration y = new YamlConfiguration();
            y.set("items", new ArrayList<>(items));
            y.save(file);
            plugin.getLogger().warning(Msg.t("text.status.recovery-saved", "uuid", owner, "file", "recovery/" + owner + "/" + file.getName()));
        } catch (Exception e) {
            plugin.getLogger().severe(Msg.t("text.status.claim-lost", "uuid", owner, "items", items.toString()));
            return;
        }
        scheduleImport(plugin);
    }

    /** 1 分鐘後在背景放回（同時只排一次）；插件停用中則等下次啟動。 */
    static void scheduleImport(Cmail plugin) {
        if (plugin.isEnabled() && SCHEDULED.compareAndSet(false, true)) {
            try {
                Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, () -> {
                    SCHEDULED.set(false);
                    importAll(plugin);
                }, RETRY_TICKS);
            } catch (IllegalStateException | org.bukkit.plugin.IllegalPluginAccessException e) {
                SCHEDULED.set(false);
            }
        }
    }

    /** 把暫存的附件寫成寄給本人的郵件（背景執行緒）；資料庫仍失敗時保留檔案，稍後再試。 */
    static void importAll(Cmail plugin) {
        File[] owners = root(plugin).listFiles(File::isDirectory);
        if (owners == null) {
            return;
        }
        int restored = 0;
        for (File dir : owners) {
            UUID owner;
            try {
                owner = UUID.fromString(dir.getName());
            } catch (IllegalArgumentException e) {
                continue;
            }
            File[] files = dir.listFiles((d, n) -> n.endsWith(".yml"));
            if (files == null) {
                continue;
            }
            for (File f : files) {
                List<ItemStack> items = new ArrayList<>();
                try {
                    YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
                    for (Object o : y.getList("items", List.of())) {
                        if (o instanceof ItemStack i && !i.getType().isAir()) {
                            items.add(i);
                        }
                    }
                } catch (Exception e) {
                    continue;
                }
                if (!items.isEmpty()) {
                    try {
                        plugin.getDb().saveMailNow(owner, owner, Msg.t("text.mail.recovered"), items);
                    } catch (Exception e) {
                        plugin.getLogger().warning(Msg.t("text.status.recovery-retry", "reason", e.getMessage()));
                        scheduleImport(plugin);
                        return;
                    }
                }
                if (f.delete()) {
                    restored++;
                }
            }
            String[] left = dir.list();
            if (left != null && left.length == 0) {
                dir.delete();
            }
        }
        if (restored > 0) {
            plugin.getLogger().info(Msg.t("text.status.recovery-restored", "count", restored));
        }
    }
}
