package clre20.cmail;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.command.TabCompleter;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.HashMap;
import java.util.Map;
import java.util.Locale;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

@NullMarked
public class Cmail extends JavaPlugin implements CommandExecutor, TabCompleter, Listener {
    private DatabaseManager db;
    private MailGUI gui;
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private UpdateChecker updateChecker;
    private ExtraGUI extra;
    /** 定期工作（重載時重開，套用新設定）。 */
    private final List<org.bukkit.scheduler.BukkitTask> tasks = new ArrayList<>();
    /** 上次檢查排程郵件送達的時間（只在非同步計時器裡用）。 */
    private volatile long lastDueCheck;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Msg.load(this);
        updateConfig();
        this.updateChecker = new UpdateChecker(this);
        this.db = new DatabaseManager(this);
        this.gui = new MailGUI(this);
        // 上次寫不進資料庫而暫存的附件，放回成寄給本人的郵件
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> Recovery.importAll(this));

        org.bukkit.command.PluginCommand cmd = getCommand("cmail");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getPluginManager().registerEvents(gui, this);
        BatchGUI batchGui = new BatchGUI(this, gui);
        gui.setBatchGUI(batchGui);
        Bukkit.getPluginManager().registerEvents(batchGui, this);
        extra = new ExtraGUI(this, gui);
        gui.setExtraGUI(extra);
        Bukkit.getPluginManager().registerEvents(extra, this);

        // 有 HttpHub 時由它統一檢查與提醒（先確認插件存在，避免載入不到類別）
        if (httpHubEnabled()) {
            if (getConfig().getBoolean("update-checker.check-on-startup", true)) {
                clre20.httpHub.api.HttpHubAPI.registerUpdateCheck(this, UpdateChecker.REPO, getPluginMeta().getVersion(), "cmail.version", null);
            }
        } else if (getConfig().getBoolean("update-checker.check-on-startup", true)) {
            updateChecker.check(r -> {
                if (!r.success() || r.newer()) updateChecker.report(Bukkit.getConsoleSender(), r);
            });
        }

        // Vault Setup
        if (getServer().getPluginManager().getPlugin("Vault") != null) {
            if (VaultHook.setup()) {
                Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.on-enable.m1"));
            } else {
                Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.on-enable.m2"));
            }
        } else {
            Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.on-enable.m3"));
        }

        lastDueCheck = System.currentTimeMillis();
        startTasks();

        // Colored console logs
        Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.on-enable.m4"));
        Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.on-enable.m5", "version", getPluginMeta().getVersion()));
        Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.on-enable.m6"));
        Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.on-enable.m7"));
    }

    /** 每天清理過期郵件與舊日誌；每分鐘通知剛送達的排程郵件。 */
    private void startTasks() {
        for (org.bukkit.scheduler.BukkitTask t : tasks) t.cancel();
        tasks.clear();
        boolean expire = getConfig().getBoolean("expiration.enabled", true);
        int days = Math.max(1, getConfig().getInt("expiration.days", 30));
        boolean deleteUnread = getConfig().getBoolean("expiration.delete-unread", false);
        int logDays = Math.max(1, getConfig().getInt("admin-log.retention-days", 30));
        tasks.add(Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
            if (expire) db.cleanupExpiredMails(days, deleteUnread);
            db.cleanupLogs(logDays);
        }, 100L, 1728000L));
        tasks.add(Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
            long now = System.currentTimeMillis();
            long from = lastDueCheck;
            lastDueCheck = now;
            db.dueReceivers(from, now).thenAccept(due -> {
                if (due.isEmpty() || !isEnabled()) return;
                Bukkit.getScheduler().runTask(this, () -> notifyOnlineReceivers(due));
            });
        }, 1200L, 1200L));
    }

    @Override
    public void onDisable() {
        for (org.bukkit.scheduler.BukkitTask t : tasks) t.cancel();
        tasks.clear();
        if (db != null) {
            db.close();
        }
        Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.on-disable.m1"));
        Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.on-disable.m2"));
        Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.on-disable.m3"));
    }

    public DatabaseManager getDb() { return db; }

    /**
     * 將插件內建 config.yml 中有、但伺服器設定檔缺少的欄位自動補上 (連同註解)。
     * 已存在的欄位一律保留原值，不會被覆蓋。
     */
    private void updateConfig() {
        org.bukkit.configuration.file.FileConfiguration config = getConfig();
        org.bukkit.configuration.Configuration defaults = config.getDefaults();
        if (defaults == null) return;

        List<String> added = new ArrayList<>();
        for (String key : defaults.getKeys(true)) {
            if (config.contains(key, true)) continue;
            boolean isSection = defaults.isConfigurationSection(key);
            if (isSection) {
                config.createSection(key);
            } else {
                config.set(key, defaults.get(key));
                added.add(key);
            }
            config.setComments(key, defaults.getComments(key));
            config.setInlineComments(key, defaults.getInlineComments(key));
        }

        if (!added.isEmpty()) {
            saveConfig();
            Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.update-config.m2", "added", added.size(), "keys", String.join(", ", added)));
        }
    }

    /**
     * 修正舊版 help-menu: 將不存在的「/cmail sendall」改為正確的「/cmail send all」，
     * 並補上 link_dc_player / online_link_dc_player 說明。其他自訂內容保持不變。
     */
    static boolean migrateHelpMenu(org.bukkit.configuration.file.FileConfiguration config, org.bukkit.configuration.Configuration defaults) {
        String path = "messages.help-menu";
        List<String> help = new ArrayList<>(config.getStringList(path));
        if (help.isEmpty()) return false;

        // 結尾加空白，避免 "link_dc_player" 誤判到 "online_link_dc_player"
        String sendAllCmd = "/cmail send all ";
        String linkDcCmd = "/cmail send " + DiscordLinkHook.TARGET_KEYWORD + " ";
        String onlineLinkDcCmd = "/cmail send " + DiscordLinkHook.ONLINE_TARGET_KEYWORD + " ";

        String sendAllLine = null;
        String linkDcLine = null;
        String onlineLinkDcLine = null;
        for (String line : defaults.getStringList(path)) {
            if (line.contains(sendAllCmd)) sendAllLine = line;
            if (line.contains(linkDcCmd)) linkDcLine = line;
            if (line.contains(onlineLinkDcCmd)) onlineLinkDcLine = line;
        }

        boolean changed = false;
        for (int i = 0; i < help.size(); i++) {
            if (help.get(i).contains("/cmail sendall") && sendAllLine != null) {
                help.set(i, sendAllLine);
                changed = true;
            }
        }

        changed |= insertHelpLineAfter(help, linkDcCmd, linkDcLine, sendAllCmd);
        changed |= insertHelpLineAfter(help, onlineLinkDcCmd, onlineLinkDcLine, linkDcCmd);
        // 6.9.0 新指令
        for (String cmd : List.of("/cmail schedule ", "/cmail drafts ", "/cmail block ", "/cmail unblock ", "/cmail blocklist ", "/cmail logs ")) {
            String line = null;
            for (String l : defaults.getStringList(path)) {
                if (l.contains(cmd)) line = l;
            }
            changed |= insertHelpLineAfter(help, cmd, line, "/cmail send ");
        }

        if (changed) config.set(path, help);
        return changed;
    }

    /** 若 help 中沒有 cmd 的說明，則把 line 插在 afterCmd 之後，找不到就插在最後一行 (分隔線) 之前 */
    private static boolean insertHelpLineAfter(List<String> help, String cmd, String line, String afterCmd) {
        if (line == null || help.stream().anyMatch(l -> l.contains(cmd))) return false;
        int afterIndex = -1;
        for (int i = 0; i < help.size(); i++) {
            if (help.get(i).contains(afterCmd)) afterIndex = i;
        }
        int insertAt = afterIndex >= 0 ? afterIndex + 1 : Math.max(help.size() - 1, 0);
        help.add(insertAt, line);
        return true;
    }

    public String getFormattedMessage(String path) {
        // 不帶預設值，讓舊版 config.yml 缺少的訊息可自動使用插件內建的預設文字
        String msg = Msg.t(path);
        if (msg == null) msg = "";
        String prefix = Msg.t("prefix");
        return Msg.colorize(msg.replace("%prefix%", prefix));
    }

    public void notifyOnlineReceivers(Iterable<UUID> receivers) {
        String notify = getFormattedMessage("messages.login-notify").replace("%n%", "1");
        for (UUID receiver : receivers) {
            Player onlineTarget = Bukkit.getPlayer(receiver);
            if (onlineTarget != null && onlineTarget.isOnline()) {
                onlineTarget.sendMessage(notify);
            }
        }
    }

    /**
     * 從 DiscordLink 取得所有已綁定 Discord 的玩家，成功時在主執行緒執行 onSuccess。
     * onlineOnly 為 true 時只保留目前在線上的玩家。
     * 讀取失敗或沒有任何符合的玩家時，會直接通知 sender。
     */
    private void withLinkedPlayers(CommandSender sender, boolean onlineOnly, java.util.function.Consumer<List<UUID>> onSuccess) {
        DiscordLinkHook.getLinkedPlayers(this).whenComplete((linked, error) -> Bukkit.getScheduler().runTask(this, () -> {
            if (sender instanceof Player p && !p.isOnline()) return;
            if (error != null) {
                Throwable cause = error.getCause() != null ? error.getCause() : error;
                Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.with-linked-players.m1", "message", cause.getMessage()));
                sender.sendMessage(getFormattedMessage("messages.link-dc-unavailable"));
                return;
            }
            List<UUID> receivers = onlineOnly
                    ? linked.stream().filter(uuid -> Bukkit.getPlayer(uuid) != null).toList()
                    : linked;
            if (receivers.isEmpty()) {
                sender.sendMessage(getFormattedMessage(onlineOnly ? "messages.online-link-dc-empty" : "messages.link-dc-empty"));
                return;
            }
            onSuccess.accept(receivers);
        }));
    }

    private void sendToLinkedPlayers(CommandSender sender, boolean onlineOnly, String message, List<ItemStack> attachments) {
        UUID consoleUUID = new UUID(0L, 0L);
        String sentKey = onlineOnly ? "messages.online-link-dc-sent" : "messages.link-dc-sent";
        withLinkedPlayers(sender, onlineOnly, receivers ->
                db.saveMailToMany(consoleUUID, receivers, message, attachments).thenRun(() ->
                        Bukkit.getScheduler().runTask(this, () -> {
                            notifyOnlineReceivers(receivers);
                            sender.sendMessage(getFormattedMessage(sentKey).replace("%n%", String.valueOf(receivers.size())));
                        })));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length > 0) {
            if (args[0].equalsIgnoreCase("help")) {
                if (sender instanceof Player player && !player.hasPermission("cmail.use")) {
                    player.sendMessage(getFormattedMessage("messages.no-permission"));
                    return true;
                }
                for (String line : Msg.lines("messages.help-menu")) {
                    sender.sendMessage(LegacyComponentSerializer.legacySection().serialize(
                            LegacyComponentSerializer.legacyAmpersand().deserialize(line)
                    ));
                }
                return true;
            } else if (args[0].equalsIgnoreCase("version")) {
                if (!sender.hasPermission("cmail.version")) {
                    sender.sendMessage(getFormattedMessage("messages.no-permission"));
                    return true;
                }
                sender.sendMessage(Msg.t("text.version.current", "version", updateChecker.currentVersion()));
                if (!getConfig().getBoolean("update-checker.check-on-startup", true)) {
                    sender.sendMessage(Msg.t("text.version.disabled"));
                    return true;
                }
                sender.sendMessage(Msg.t("text.version.checking"));
                updateChecker.check(r -> updateChecker.report(sender, r));
                return true;
            } else if (args[0].equalsIgnoreCase("reload")) {
                if (sender instanceof Player player && !player.hasPermission("cmail.admin")) {
                    player.sendMessage(getFormattedMessage("messages.no-permission"));
                    return true;
                }
                reloadConfig();
                Msg.load(this);
                updateConfig();
                startTasks();
                sender.sendMessage(getFormattedMessage("messages.config-reloaded"));
                Bukkit.getConsoleSender().sendMessage(Msg.t("text.main.on-command.m1", "sender", sender.getName()));
                return true;
            } else if (args[0].equalsIgnoreCase("consolesend")) {
                if (sender instanceof Player player && !player.hasPermission("cmail.admin")) {
                    player.sendMessage(getFormattedMessage("messages.no-permission"));
                    return true;
                }
                
                if (args.length < 3) {
                    sender.sendMessage(Msg.t("text.main.on-command.m2"));
                    return true;
                }
                
                String targetsArg = args[1];
                String[] targetNames = targetsArg.split(",");
                
                // Parse items from the end of arguments list
                List<ItemStack> attachments = new ArrayList<>();
                for (int i = 0; i < 27; i++) {
                    attachments.add(null);
                }
                
                int itemArgsCount = 0;
                for (int i = args.length - 1; i >= 2; i--) {
                    String arg = args[i];
                    String[] parts = arg.split(":");
                    if (parts.length == 3) {
                        Material mat = Material.matchMaterial(parts[0].toUpperCase(Locale.ROOT));
                        if (mat != null) {
                            try {
                                int slot = Integer.parseInt(parts[1]);
                                int amount = Integer.parseInt(parts[2]);
                                if (slot >= 0 && slot < 27 && amount > 0) {
                                    ItemStack item = new ItemStack(mat, Math.min(amount, mat.getMaxStackSize()));
                                    attachments.set(slot, item);
                                    itemArgsCount++;
                                    continue;
                                }
                            } catch (NumberFormatException ignored) {}
                        }
                    }
                    break;
                }
                
                StringBuilder msgBuilder = new StringBuilder();
                int messageEndIndex = args.length - itemArgsCount;
                for (int i = 2; i < messageEndIndex; i++) {
                    msgBuilder.append(args[i]).append(" ");
                }
                String message = msgBuilder.toString().trim();
                
                if (message.isEmpty()) {
                    sender.sendMessage(Msg.t("text.main.on-command.m3"));
                    return true;
                }

                if (DiscordLinkHook.isKeyword(targetsArg)) {
                    sendToLinkedPlayers(sender, DiscordLinkHook.isOnlineKeyword(targetsArg), message, attachments);
                    return true;
                }

                UUID consoleUUID = new UUID(0L, 0L);
                db.addLog(actorOf(sender), "consolesend", -1, targetsArg + ": " + message);

                for (String name : targetNames) {
                    String targetName = name.trim();
                    if (targetName.isEmpty()) continue;
                    
                    OfflinePlayer target = Bukkit.getOfflinePlayerIfCached(targetName);
                    if (target == null) {
                        sender.sendMessage(getFormattedMessage("messages.player-not-found").replace("%player%", targetName));
                        continue;
                    }
                    UUID receiverUUID = target.getUniqueId();
                    // 通知回主執行緒做（資料庫完成的回呼在背景執行緒）
                    db.saveMail(consoleUUID, receiverUUID, message, attachments).thenRun(() ->
                            Bukkit.getScheduler().runTask(this, () -> notifyOnlineReceivers(List.of(receiverUUID))));
                }
                
                sender.sendMessage(Msg.t("text.main.on-command.m4"));
                return true;
            } else if (args[0].equalsIgnoreCase("savepack")) {
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(Msg.t("text.main.on-command.m5"));
                    return true;
                }
                if (!player.hasPermission("cmail.admin")) {
                    player.sendMessage(getFormattedMessage("messages.no-permission"));
                    return true;
                }
                if (args.length < 2) {
                    player.sendMessage(Msg.t("text.main.on-command.m6"));
                    return true;
                }
                String packName = args[1].trim();
                if (packName.isEmpty()) {
                    player.sendMessage(Msg.t("text.main.on-command.m7"));
                    return true;
                }
                if (PackFiles.resolve(getDataFolder(), packName) == null) {
                    player.sendMessage(Msg.t("text.main.on-command.pack-name-invalid"));
                    return true;
                }
                
                gui.getActivePackEditors().put(player.getUniqueId(), packName);
                
                org.bukkit.inventory.Inventory inv = CmailHolder.createInventory(36, LegacyComponentSerializer.legacyAmpersand().deserialize(Msg.t("text.main.on-command.m8", "pack-name", packName)), "pack", -1);
                
                ItemStack bg = new ItemStack(Material.BLACK_STAINED_GLASS_PANE);
                org.bukkit.inventory.meta.ItemMeta bgMeta = bg.getItemMeta();
                if (bgMeta != null) {
                    bgMeta.displayName(LegacyComponentSerializer.legacyAmpersand().deserialize(" "));
                    bg.setItemMeta(bgMeta);
                }
                for (int i = 27; i < 35; i++) {
                    inv.setItem(i, bg);
                }
                
                ItemStack saveBtn = new ItemStack(Material.GREEN_STAINED_GLASS_PANE);
                org.bukkit.inventory.meta.ItemMeta btnMeta = saveBtn.getItemMeta();
                if (btnMeta != null) {
                    btnMeta.displayName(LegacyComponentSerializer.legacyAmpersand().deserialize(Msg.t("text.main.on-command.m9")));
                    saveBtn.setItemMeta(btnMeta);
                }
                inv.setItem(35, saveBtn);
                
                java.io.File packFile = PackFiles.resolve(getDataFolder(), packName);
                if (packFile != null && packFile.exists()) {
                    org.bukkit.configuration.file.YamlConfiguration packConfig = 
                        org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(packFile);
                    List<?> items = packConfig.getList("items");
                    if (items != null) {
                        for (int i = 0; i < Math.min(items.size(), 27); i++) {
                            if (items.get(i) instanceof ItemStack stack) {
                                inv.setItem(i, stack);
                            }
                        }
                    }
                }
                
                player.openInventory(inv);
                player.sendMessage(Msg.t("text.main.on-command.m10"));
                return true;
            } else if (args[0].equalsIgnoreCase("sendpack")) {
                if (sender instanceof Player player && !player.hasPermission("cmail.admin")) {
                    player.sendMessage(getFormattedMessage("messages.no-permission"));
                    return true;
                }
                if (args.length < 4) {
                    sender.sendMessage(Msg.t("text.main.on-command.m11"));
                    return true;
                }
                
                String targetsArg = args[1];
                boolean isAll = targetsArg.equalsIgnoreCase("all");
                if (isAll && !sender.hasPermission("cmail.admin")) {
                    sender.sendMessage(getFormattedMessage("messages.no-permission"));
                    return true;
                }
                
                String packName = args[2].trim();
                
                StringBuilder msgBuilder = new StringBuilder();
                for (int i = 3; i < args.length; i++) {
                    msgBuilder.append(args[i]).append(" ");
                }
                String message = msgBuilder.toString().trim();
                
                if (message.isEmpty()) {
                    sender.sendMessage(Msg.t("text.main.on-command.m12"));
                    return true;
                }
                
                java.io.File packFile = PackFiles.resolve(getDataFolder(), packName);
                if (packFile == null || !packFile.exists()) {
                    sender.sendMessage(Msg.t("text.main.on-command.m13", "pack-name", packName, "pack-name", packName));
                    return true;
                }
                
                org.bukkit.configuration.file.YamlConfiguration packConfig = 
                    org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(packFile);
                List<?> itemsRaw = packConfig.getList("items");
                if (itemsRaw == null) {
                    sender.sendMessage(Msg.t("text.main.on-command.m14", "pack-name", packName));
                    return true;
                }
                
                List<ItemStack> attachments = new ArrayList<>();
                for (int i = 0; i < 27; i++) {
                    attachments.add(null);
                }
                
                for (int i = 0; i < Math.min(itemsRaw.size(), 27); i++) {
                    if (itemsRaw.get(i) instanceof ItemStack stack) {
                        attachments.set(i, stack);
                    }
                }
                
                UUID consoleUUID = new UUID(0L, 0L);
                db.addLog(actorOf(sender), "sendpack", -1, targetsArg + " / " + packName + ": " + message);
                
                if (isAll) {
                    db.saveBroadcastMail(consoleUUID, message, attachments).thenRun(() ->
                            Bukkit.getScheduler().runTask(this, () ->
                                    notifyOnlineReceivers(Bukkit.getOnlinePlayers().stream().map(Player::getUniqueId).toList())));
                    sender.sendMessage(Msg.t("text.main.on-command.m15"));
                    return true;
                }

                if (DiscordLinkHook.isKeyword(targetsArg)) {
                    sendToLinkedPlayers(sender, DiscordLinkHook.isOnlineKeyword(targetsArg), message, attachments);
                    return true;
                }

                String[] targetNames = targetsArg.split(",");
                for (String name : targetNames) {
                    String targetName = name.trim();
                    if (targetName.isEmpty()) continue;
                    
                    OfflinePlayer target = Bukkit.getOfflinePlayerIfCached(targetName);
                    if (target == null) {
                        sender.sendMessage(getFormattedMessage("messages.player-not-found").replace("%player%", targetName));
                        continue;
                    }
                    UUID receiverUUID = target.getUniqueId();
                    db.saveMail(consoleUUID, receiverUUID, message, attachments).thenRun(() ->
                            Bukkit.getScheduler().runTask(this, () -> notifyOnlineReceivers(List.of(receiverUUID))));
                }
                
                sender.sendMessage(Msg.t("text.main.on-command.m16"));
                return true;
            }
        }

        // Other commands require sender to be a Player
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Msg.t("text.main.on-command.m17"));
            return true;
        }

        if (args.length == 0) {
            if (!player.hasPermission("cmail.use")) {
                player.sendMessage(getFormattedMessage("messages.no-permission"));
                return true;
            }
            gui.openMainMenu(player);
        } else if (args[0].equalsIgnoreCase("mail")) {
            if (!player.hasPermission("cmail.use")) {
                player.sendMessage(getFormattedMessage("messages.no-permission"));
                return true;
            }
            gui.openMainMenu(player);
        } else if (args[0].equalsIgnoreCase("admin")) {
            if (!player.hasPermission("cmail.admin")) {
                player.sendMessage(getFormattedMessage("messages.no-permission"));
                return true;
            }
            gui.openAdminMainMenu(player, 0);
        } else if (args[0].equalsIgnoreCase("send")) {
            handleSend(player, args, 1, 0L);
        } else if (args[0].equalsIgnoreCase("schedule")) {
            if (!player.hasPermission("cmail.schedule")) {
                player.sendMessage(getFormattedMessage("messages.no-permission"));
                return true;
            }
            if (args.length < 4) {
                player.sendMessage(Msg.t("text.schedule.usage"));
                return true;
            }
            long at = parseTime(args[1], System.currentTimeMillis());
            long maxDays = Math.max(1, getConfig().getInt("schedule.max-days", 365));
            if (at <= System.currentTimeMillis() || at > System.currentTimeMillis() + maxDays * 86_400_000L) {
                player.sendMessage(Msg.t("text.schedule.bad-time", "max", maxDays));
                return true;
            }
            handleSend(player, args, 2, at);
        } else if (args[0].equalsIgnoreCase("drafts")) {
            if (!player.hasPermission("cmail.use")) {
                player.sendMessage(getFormattedMessage("messages.no-permission"));
                return true;
            }
            extra.openDrafts(player, 0);
        } else if (args[0].equalsIgnoreCase("block") || args[0].equalsIgnoreCase("unblock")) {
            if (!player.hasPermission("cmail.use")) {
                player.sendMessage(getFormattedMessage("messages.no-permission"));
                return true;
            }
            if (args.length < 2) {
                player.sendMessage(Msg.t("text.block.usage"));
                return true;
            }
            extra.block(player, args[1], args[0].equalsIgnoreCase("block"));
        } else if (args[0].equalsIgnoreCase("blocklist")) {
            if (!player.hasPermission("cmail.use")) {
                player.sendMessage(getFormattedMessage("messages.no-permission"));
                return true;
            }
            extra.openBlockList(player);
        } else if (args[0].equalsIgnoreCase("logs")) {
            if (!player.hasPermission("cmail.admin")) {
                player.sendMessage(getFormattedMessage("messages.no-permission"));
                return true;
            }
            extra.openLogs(player, 0);
        } else {
            if (player.hasPermission("cmail.use")) {
                player.sendMessage(getFormattedMessage("messages.usage"));
            } else {
                player.sendMessage(getFormattedMessage("messages.no-permission"));
            }
        }
        return true;
    }

    /**
     * /cmail send 與 /cmail schedule 共用：args[offset] 是收件者，之後是內容。
     * @param deliverAt 送達時間，0 = 立即
     */
    private void handleSend(Player player, String[] args, int offset, long deliverAt) {
        if (!player.hasPermission("cmail.use")) {
            player.sendMessage(getFormattedMessage("messages.no-permission"));
            return;
        }
        // 檢查參數長度: /cmail send [收件者] [文字]
        if (args.length < offset + 2) {
            player.sendMessage(deliverAt > 0 ? Msg.t("text.schedule.usage") : getFormattedMessage("messages.usage"));
            return;
        }

        String targetName = args[offset];
        boolean isAll = targetName.equalsIgnoreCase("all");
        boolean isLinkDc = DiscordLinkHook.isKeyword(targetName);
        boolean admin = player.hasPermission("cmail.admin");

        if (isAll || isLinkDc) {
            if (!admin) {
                player.sendMessage(getFormattedMessage("messages.no-permission"));
                return;
            }
        } else if (getConfig().getBoolean("cooldown.enabled", true) && !admin) {
            long now = System.currentTimeMillis();
            long cooldownEnd = cooldowns.getOrDefault(player.getUniqueId(), 0L);
            if (now < cooldownEnd) {
                long remaining = (cooldownEnd - now) / 1000L;
                player.sendMessage(getFormattedMessage("messages.cooldown").replace("%time%", String.valueOf(remaining)));
                return;
            }
        }

        // 組合後續所有文字作為訊息內容
        StringBuilder msgBuilder = new StringBuilder();
        for (int i = offset + 1; i < args.length; i++) {
            msgBuilder.append(args[i]).append(" ");
        }
        String message = cleanMessage(player, msgBuilder.toString().trim());
        if (message.isEmpty()) {
            player.sendMessage(getFormattedMessage("messages.usage"));
            return;
        }

        if (isAll) {
            gui.openSendGUI(player, MailGUI.SendTarget.ALL, List.of(new UUID(0L, 0L)), message, deliverAt, List.of());
        } else if (isLinkDc) {
            // 先取得所有已綁定 Discord 的玩家，再開啟附件 GUI（排程時不限在線上：送達時誰在線上不一定）
            boolean onlineOnly = DiscordLinkHook.isOnlineKeyword(targetName);
            MailGUI.SendTarget target = onlineOnly ? MailGUI.SendTarget.ONLINE_LINK_DC : MailGUI.SendTarget.LINK_DC;
            withLinkedPlayers(player, onlineOnly, receivers -> gui.openSendGUI(player, target, receivers, message, deliverAt, List.of()));
        } else {
            // 只查本地快取（沒進過伺服器的名字直接回 null，不會在主執行緒連線查詢）
            OfflinePlayer target = Bukkit.getOfflinePlayerIfCached(targetName);
            if (getConfig().getBoolean("cooldown.enabled", true) && !admin) {
                // 找不到也算一次冷卻，避免連打
                cooldowns.put(player.getUniqueId(), System.currentTimeMillis() + Math.max(0, getConfig().getInt("cooldown.seconds", 10)) * 1000L);
            }
            if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) {
                player.sendMessage(getFormattedMessage("messages.player-not-found").replace("%player%", targetName));
                return;
            }
            UUID receiver = target.getUniqueId();
            if (admin || !getConfig().getBoolean("block-list.enabled", true)) {
                gui.openSendGUI(player, MailGUI.SendTarget.PLAYER, List.of(receiver), message, deliverAt, List.of());
                return;
            }
            // 先確認沒被對方封鎖，免得放好附件才被擋
            UUID senderId = player.getUniqueId();
            db.isBlocked(receiver, senderId).thenAccept(blocked -> Bukkit.getScheduler().runTask(this, () -> {
                Player p = Bukkit.getPlayer(senderId);
                if (p == null) return;
                if (blocked) {
                    p.sendMessage(Msg.t("text.block.you-are-blocked"));
                    return;
                }
                gui.openSendGUI(p, MailGUI.SendTarget.PLAYER, List.of(receiver), message, deliverAt, List.of());
            }));
        }
    }

    /** 玩家寫的內容：限制長度；沒權限時去掉 & 色碼（避免亂碼字、隱形字）。 */
    private String cleanMessage(Player player, String message) {
        int max = Math.max(16, getConfig().getInt("message.max-length", 256));
        if (!player.hasPermission("cmail.color") && !player.hasPermission("cmail.admin")) {
            message = message.replaceAll("(?i)&[0-9a-fk-orx]", "");
        }
        message = message.replace('\u00A7', ' ').trim();
        return message.length() > max ? message.substring(0, max) : message;
    }

    /** 時間：30m、2h、1d12h（相對），或 2026-12-25_20:00（伺服器時區）。不合法回 -1。 */
    static long parseTime(String s, long now) {
        if (s == null || s.isEmpty()) return -1;
        if (s.matches("\\d{4}-\\d{1,2}-\\d{1,2}_\\d{1,2}:\\d{2}")) {
            try {
                java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-M-d_H:mm");
                f.setLenient(false);
                return f.parse(s).getTime();
            } catch (java.text.ParseException e) {
                return -1;
            }
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{1,5})([smhdw])").matcher(s.toLowerCase(Locale.ROOT));
        long total = 0;
        int consumed = 0;
        while (m.find()) {
            if (m.start() != consumed) return -1;
            consumed = m.end();
            long n = Long.parseLong(m.group(1));
            total += n * switch (m.group(2)) {
                case "s" -> 1_000L;
                case "m" -> 60_000L;
                case "h" -> 3_600_000L;
                case "d" -> 86_400_000L;
                default -> 604_800_000L;
            };
        }
        if (consumed == 0 || consumed != s.length()) return -1;
        return now + total;
    }

    private static UUID actorOf(CommandSender sender) {
        return sender instanceof Player p ? p.getUniqueId() : new UUID(0L, 0L);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        db.getMails(uuid, true).thenAccept(mails -> {
            if (mails.isEmpty()) return;
            Bukkit.getScheduler().runTask(this, () -> {
                Player p = Bukkit.getPlayer(uuid);
                if (p != null) p.sendMessage(getFormattedMessage("messages.login-notify").replace("%n%", String.valueOf(mails.size())));
            });
        });
        // 即將過期提醒：只有「未領的也會被清掉」時才有東西會不見
        if (getConfig().getBoolean("expiration.enabled", true) && getConfig().getBoolean("expiration.delete-unread", false)
                && getConfig().getBoolean("expiration.remind.enabled", true)) {
            int days = Math.max(1, getConfig().getInt("expiration.days", 30));
            int before = Math.max(1, Math.min(days, getConfig().getInt("expiration.remind.days-before", 3)));
            long now = System.currentTimeMillis();
            long from = now - days * 86_400_000L;
            long to = now - (days - before) * 86_400_000L;
            db.countExpiring(uuid, from, to).thenAccept(n -> {
                if (n <= 0) return;
                Bukkit.getScheduler().runTask(this, () -> {
                    Player p = Bukkit.getPlayer(uuid);
                    if (p != null) p.sendMessage(Msg.t("text.expire.remind", "n", n, "days", before));
                });
            });
        }
        // 有新版本時提醒管理員（3 秒後；有 HttpHub 時由它提醒，避免重複）
        if (player.hasPermission("cmail.version") && !httpHubEnabled()
                && getConfig().getBoolean("update-checker.check-on-startup", true)
                && getConfig().getBoolean("update-checker.notify-on-join", true)) {
            UUID id = player.getUniqueId();
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (Bukkit.getPlayer(id) == null) return;
                updateChecker.check(r -> {
                    Player p = Bukkit.getPlayer(id);
                    if (p != null && r.success() && r.newer()) updateChecker.report(p, r);
                });
            }, 60L);
        }
    }

    @EventHandler
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent event) {
        Long until = cooldowns.get(event.getPlayer().getUniqueId());
        if (until != null && until <= System.currentTimeMillis()) cooldowns.remove(event.getPlayer().getUniqueId());
        if (cooldowns.size() > 256) {
            long now = System.currentTimeMillis();
            cooldowns.values().removeIf(t -> t <= now);
        }
    }

    private boolean httpHubEnabled() {
        return Bukkit.getPluginManager().isPluginEnabled("HttpHub") && clre20.httpHub.api.HttpHubAPI.isAvailable();
    }

    @Override
    public @Nullable List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        List<String> suggestions = new ArrayList<>();
        if (args.length == 1) {
            List<String> subCommands = new ArrayList<>();
            if (sender.hasPermission("cmail.use")) {
                subCommands.add("mail");
                subCommands.add("send");
                subCommands.add("help");
                subCommands.add("drafts");
                subCommands.add("block");
                subCommands.add("unblock");
                subCommands.add("blocklist");
            }
            if (sender.hasPermission("cmail.schedule")) {
                subCommands.add("schedule");
            }
            if (sender.hasPermission("cmail.version")) {
                subCommands.add("version");
            }
            if (sender.hasPermission("cmail.admin")) {
                subCommands.add("reload");
                subCommands.add("admin");
                subCommands.add("consolesend");
                subCommands.add("savepack");
                subCommands.add("sendpack");
                subCommands.add("logs");
            }
            String currentArg = args[0].toLowerCase();
            for (String sub : subCommands) {
                if (sub.startsWith(currentArg)) {
                    suggestions.add(sub);
                }
            }
        } else if (args.length == 2 && (args[0].equalsIgnoreCase("send") || args[0].equalsIgnoreCase("consolesend") || args[0].equalsIgnoreCase("sendpack"))) {
            if (sender.hasPermission("cmail.use") || sender.hasPermission("cmail.admin")) {
                String currentArg = args[1].toLowerCase();
                if (sender.hasPermission("cmail.admin") || sender.isOp()) {
                    if (DiscordLinkHook.TARGET_KEYWORD.startsWith(currentArg)) {
                        suggestions.add(DiscordLinkHook.TARGET_KEYWORD);
                    }
                    if (DiscordLinkHook.ONLINE_TARGET_KEYWORD.startsWith(currentArg)) {
                        suggestions.add(DiscordLinkHook.ONLINE_TARGET_KEYWORD);
                    }
                }
                if (args[0].equalsIgnoreCase("sendpack") && (sender.hasPermission("cmail.admin") || sender.isOp())) {
                    if ("all".startsWith(currentArg)) {
                        suggestions.add("all");
                    }
                }
                if (args[0].equalsIgnoreCase("send") && (sender.hasPermission("cmail.admin") || sender.isOp())) {
                    if ("all".startsWith(currentArg)) {
                        suggestions.add("all");
                    }
                }
                for (Player onlinePlayer : Bukkit.getOnlinePlayers()) {
                    if (onlinePlayer.getName().toLowerCase().startsWith(currentArg)) {
                        suggestions.add(onlinePlayer.getName());
                    }
                }
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("schedule") && sender.hasPermission("cmail.schedule")) {
            for (String ex : List.of("30m", "1h", "12h", "1d", "7d")) {
                if (ex.startsWith(args[1].toLowerCase())) suggestions.add(ex);
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("schedule") && sender.hasPermission("cmail.schedule")) {
            String currentArg = args[2].toLowerCase();
            if (sender.hasPermission("cmail.admin")) {
                for (String k : List.of("all", DiscordLinkHook.TARGET_KEYWORD, DiscordLinkHook.ONLINE_TARGET_KEYWORD)) {
                    if (k.startsWith(currentArg)) suggestions.add(k);
                }
            }
            for (Player onlinePlayer : Bukkit.getOnlinePlayers()) {
                if (onlinePlayer.getName().toLowerCase().startsWith(currentArg)) suggestions.add(onlinePlayer.getName());
            }
        } else if (args.length == 2 && (args[0].equalsIgnoreCase("block") || args[0].equalsIgnoreCase("unblock"))
                && sender.hasPermission("cmail.use")) {
            String currentArg = args[1].toLowerCase();
            for (Player onlinePlayer : Bukkit.getOnlinePlayers()) {
                if (onlinePlayer != sender && onlinePlayer.getName().toLowerCase().startsWith(currentArg)) suggestions.add(onlinePlayer.getName());
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("sendpack")) {
            if (sender.hasPermission("cmail.admin")) {
                String currentArg = args[2].toLowerCase();
                for (String packName : PackFiles.names(getDataFolder())) {
                    if (packName.toLowerCase().startsWith(currentArg)) {
                        suggestions.add(packName);
                    }
                }
            }
        } else if (args.length == 2 && args[0].equalsIgnoreCase("savepack")) {
            if (sender.hasPermission("cmail.admin")) {
                String currentArg = args[1].toLowerCase();
                for (String packName : PackFiles.names(getDataFolder())) {
                    if (packName.toLowerCase().startsWith(currentArg)) {
                        suggestions.add(packName);
                    }
                }
            }
        }
        return suggestions;
    }
}