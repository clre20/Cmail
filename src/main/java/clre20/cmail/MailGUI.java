package clre20.cmail;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import java.util.concurrent.CompletableFuture;

import java.util.*;

@NullMarked
public class MailGUI implements Listener {
    private final Cmail plugin;

    /** 寄件對象: 單一玩家、全服、所有已綁定 Discord 的玩家、已綁定 Discord 且在線上的玩家 */
    public enum SendTarget { PLAYER, ALL, LINK_DC, ONLINE_LINK_DC }

    /** @param deliverAt 送達時間（毫秒），0 = 立即 */
    private record PendingMail(SendTarget target, List<UUID> receivers, String message, List<ItemStack> attachments, long deliverAt) {
        PendingMail withAttachments(List<ItemStack> items) {
            return new PendingMail(target, receivers, message, items, deliverAt);
        }
    }

    /** 管理員總表的篩選。 */
    enum AdminFilter { ALL, UNCLAIMED, UNREAD, RETURNED, SCHEDULED }

    /** 管理員總表的篩選與搜尋（搜尋：玩家 UUID 或內容關鍵字）。 */
    private record AdminView(AdminFilter filter, @Nullable String query, @Nullable UUID queryUuid) {
        static final AdminView DEFAULT = new AdminView(AdminFilter.ALL, null, null);
    }

    /** 本類別處理的介面種類（其他種類由 BatchGUI／ExtraGUI 自己處理）。 */
    private static final Set<String> OWN_TYPES = Set.of("main", "inbox", "read", "send", "fee-confirm", "delete-confirm",
            "admin-list", "admin-preview", "admin-delete-confirm", "original-preview", "pack");
    private final Map<UUID, PendingMail> pendingMails = new HashMap<>();
    private final Map<UUID, Integer> adminPages = new HashMap<>();
    /** 管理員總表上每一格對應的群發群組（不是群組時為 null）。 */
    private final Map<UUID, String[]> adminBatchSlots = new HashMap<>();
    private BatchGUI batch;

    void setBatchGUI(BatchGUI batch) {
        this.batch = batch;
    }
    private final Map<UUID, Boolean> adminSafetyLock = new HashMap<>();
    /** 聊天輸入（非同步聊天事件會讀，所以用執行緒安全的集合）。 */
    private final Map<UUID, Integer> chatEditMail = new java.util.concurrent.ConcurrentHashMap<>();
    private final Set<UUID> adminSearchPrompt = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Map<UUID, AdminView> adminViews = new HashMap<>();
    private ExtraGUI extra;

    void setExtraGUI(ExtraGUI extra) {
        this.extra = extra;
    }
    private final Set<UUID> isRefreshing = new HashSet<>();
    private final Map<UUID, Integer> inboxPages = new HashMap<>();
    private final Map<UUID, String> activePackEditors = new HashMap<>();
    /** 正在領取附件的玩家：資料庫確認前不接受第二次領取。 */
    private final Set<UUID> claiming = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 管理員解開安全鎖正在改附件的郵件 → 管理員（主執行緒用）：這段時間收件人不能領取、退回、刪除。 */
    private final Map<Integer, UUID> adminEditing = new HashMap<>();
    /** 管理員目前預覽的郵件所屬群發群組（返回時回到群組列表）。 */
    private final Map<UUID, String> previewBatch = new HashMap<>();

    public MailGUI(Cmail plugin) { this.plugin = plugin; }

    public Map<UUID, String> getActivePackEditors() {
        return activePackEditors;
    }

    private Component getFormattedMessage(String path) {
        String msg = Msg.t(path);
        String prefix = Msg.t("prefix");
        msg = msg.replace("%prefix%", prefix);
        return color(msg);
    }

    String getSenderDisplayName(java.util.UUID senderUUID) {
        if (senderUUID.equals(new java.util.UUID(0L, 0L))) {
            String rawName = Msg.t("system-sender-name");
            return LegacyComponentSerializer.legacySection().serialize(
                    LegacyComponentSerializer.legacyAmpersand().deserialize(rawName)
            );
        }
        String name = Bukkit.getOfflinePlayer(senderUUID).getName();
        return name != null ? name : Msg.t("text.mail.get-sender-display-name.m1", "uuid", senderUUID.toString().substring(0, 8));
    }

    String getReceiverDisplayName(java.util.UUID receiverUUID) {
        if (receiverUUID.equals(new java.util.UUID(0L, 0L))) {
            return Msg.t("text.mail.get-receiver-display-name.m1");
        }
        String name = Bukkit.getOfflinePlayer(receiverUUID).getName();
        return name != null ? name : Msg.t("text.mail.get-receiver-display-name.m2", "uuid", receiverUUID.toString().substring(0, 8));
    }

    private void playSound(Player player, String configPath, String defaultSound) {
        if ("sounds.success".equals(configPath)) return;
        playSoundWithPitch(player, configPath, defaultSound, 1.0f);
    }

    private void playSoundWithPitch(Player player, String configPath, String defaultSound, float pitch) {
        if (plugin.getConfig().getBoolean("sounds.enabled", true)) {
            String soundStr = plugin.getConfig().getString(configPath, defaultSound);
            if (soundStr == null || soundStr.isEmpty()) return;
            
            String cleanStr = soundStr.toLowerCase(java.util.Locale.ROOT).trim();
            if (cleanStr.startsWith("minecraft:")) {
                cleanStr = cleanStr.substring(10);
            }
            
            java.util.List<String> candidates = new java.util.ArrayList<>();
            candidates.add(cleanStr);
            candidates.add(cleanStr.replace("_", "."));
            
            if (cleanStr.contains("experience_orb")) {
                String special = cleanStr.replace("experience_orb", "EXP_ORB_PLACEHOLDER")
                                         .replace("_", ".")
                                         .replace("EXP_ORB_PLACEHOLDER", "experience_orb");
                candidates.add(special);
            }
            if (cleanStr.contains("note_block")) {
                String special = cleanStr.replace("note_block", "NOTE_BLOCK_PLACEHOLDER")
                                         .replace("_", ".")
                                         .replace("NOTE_BLOCK_PLACEHOLDER", "note_block");
                candidates.add(special);
            }
            
            org.bukkit.Sound sound = null;
            for (String cand : candidates) {
                try {
                    org.bukkit.NamespacedKey key = org.bukkit.NamespacedKey.minecraft(cand);
                    sound = org.bukkit.Registry.SOUNDS.get(key);
                    if (sound != null) break;
                } catch (IllegalArgumentException ignored) {}
            }
            
            if (sound != null) {
                player.playSound(player.getLocation(), sound, 1f, pitch);
            } else {
                try {
                    player.playSound(player.getLocation(), cleanStr, 1f, pitch);
                } catch (Exception ignored) {}
            }
        }
    }

    private void playSuccessSound(Player player) {
        // Muted by user request
    }

    private void playTripleDing(Player player) {
        if (plugin.getConfig().getBoolean("sounds.enabled", true)) {
            playSoundWithPitch(player, "sounds.success", "BLOCK_NOTE_BLOCK_PLING", 1.0f);
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                playSoundWithPitch(player, "sounds.success", "BLOCK_NOTE_BLOCK_PLING", 1.2f);
            }, 2L);
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                playSoundWithPitch(player, "sounds.success", "BLOCK_NOTE_BLOCK_PLING", 1.4f);
            }, 4L);
        }
    }

    public void openMainMenu(Player player) {
        Inventory inv = CmailHolder.createInventory(27, color(Msg.t("gui.main.title")), "main", -1);
        
        Material inboxMat = Material.matchMaterial(plugin.getConfig().getString("gui.main.inbox-button.material", "CHEST"));
        if (inboxMat == null) inboxMat = Material.CHEST;
        inv.setItem(11, createItem(inboxMat, Msg.t("gui.main.inbox-button.name")));
        
        Material sendMat = Material.matchMaterial(plugin.getConfig().getString("gui.main.send-button.material", "PAPER"));
        if (sendMat == null) sendMat = Material.PAPER;
        List<String> sendLore = Msg.lines("gui.main.send-button.lore");
        inv.setItem(15, createItem(sendMat, Msg.t("gui.main.send-button.name"), sendLore.toArray(new String[0])));
        inv.setItem(13, createItem(Material.WRITABLE_BOOK, Msg.t("gui.main.drafts-button.name"), Msg.lines("gui.main.drafts-button.lore").toArray(new String[0])));
        inv.setItem(22, createItem(Material.BARRIER, Msg.t("gui.main.blocklist-button.name"), Msg.lines("gui.main.blocklist-button.lore").toArray(new String[0])));
        
        player.openInventory(inv);
        playSound(player, "sounds.open-gui", "UI_TOAST_IN");
    }

    public void openInbox(Player player) {
        openInbox(player, inboxPages.getOrDefault(player.getUniqueId(), 0));
    }

    public void openInbox(Player player, int page) {
        inboxPages.put(player.getUniqueId(), page);
        plugin.getDb().getMails(player.getUniqueId(), false).thenAccept(mails -> {
            Bukkit.getScheduler().runTask(plugin, () -> {
                Inventory inv = CmailHolder.createInventory(54, color(Msg.t("gui.inbox.title")), "inbox", -1);
                
                String unreadMatStr = plugin.getConfig().getString("gui.inbox.mail-item.unread-material", "BOOK");
                String readMatStr = plugin.getConfig().getString("gui.inbox.mail-item.read-material", "PAPER");
                Material unreadMat = Material.matchMaterial(unreadMatStr);
                if (unreadMat == null) unreadMat = Material.BOOK;
                Material readMat = Material.matchMaterial(readMatStr);
                if (readMat == null) readMat = Material.PAPER;
                
                String mailNameTemplate = Msg.t("gui.inbox.mail-item.name");
                List<String> mailLoreTemplates = Msg.lines("gui.inbox.mail-item.lore");
                
                int start = page * 45;
                int end = Math.min(start + 45, mails.size());
                
                for (int i = start; i < end; i++) {
                    MailData mail = mails.get(i);
                    String senderName = getSenderDisplayName(mail.sender());
                    
                    Material mailMat = mail.isRead() ? readMat : unreadMat;
                    String mailName = mailNameTemplate.replace("%sender%", senderName);
                    List<String> mailLore = new ArrayList<>();
                    for (String line : mailLoreTemplates) {
                        mailLore.add(line.replace("%message%", mail.message())
                                         .replace("%id%", String.valueOf(mail.id()))
                                         .replace("%status%", mail.isRead() ? Msg.t("text.mail.open-inbox.m1") : Msg.t("text.mail.open-inbox.m2")));
                    }
                    String expire = expiryLine(mail);
                    if (expire != null) mailLore.add(expire);
                    mailLore.add("");
                    mailLore.add(Msg.t("text.mail.open-inbox.m3"));
                    inv.addItem(withMailId(createItem(mailMat, mailName, mailLore.toArray(new String[0])), mail.id()));
                }
                
                // Footer Row (45-53)
                ItemStack bg = createItem(Material.BLACK_STAINED_GLASS_PANE, " ");
                for (int i = 45; i < 54; i++) {
                    inv.setItem(i, bg);
                }
                
                if (page > 0) {
                    inv.setItem(45, createItem(Material.ARROW, Msg.t("text.mail.open-inbox.m4")));
                }
                
                // 一鍵領取按鈕
                inv.setItem(47, createItem(Material.CHEST, Msg.t("text.mail.open-inbox.m5"), Msg.t("text.mail.open-inbox.m6")));
                
                inv.setItem(49, createItem(Material.PAPER, Msg.t("text.mail.open-inbox.m7", "page", (page + 1))));
                
                if (end < mails.size()) {
                    inv.setItem(53, createItem(Material.ARROW, Msg.t("text.mail.open-inbox.m8")));
                }
                
                player.openInventory(inv);
                playSound(player, "sounds.open-gui", "UI_TOAST_IN");
            });
        });
    }

    /** 這封信會被自動清理時，顯示剩幾天；不會被清理回 null。 */
    private @Nullable String expiryLine(MailData mail) {
        if (!plugin.getConfig().getBoolean("expiration.enabled", true)) return null;
        int days = Math.max(1, plugin.getConfig().getInt("expiration.days", 30));
        boolean deleteUnread = plugin.getConfig().getBoolean("expiration.delete-unread", false);
        boolean hasItems = mail.attachments().stream().anyMatch(i -> i != null && i.getType() != Material.AIR);
        if (!deleteUnread && !(mail.isRead() && !hasItems)) return null;
        long left = mail.timestamp() + days * 86_400_000L - System.currentTimeMillis();
        long leftDays = Math.max(0, (left + 86_399_999L) / 86_400_000L);
        return Msg.t("text.mail.open-inbox.expire", "days", leftDays);
    }

    public void openSendGUI(Player player, UUID receiverUUID, String message, boolean isBroadcast) {
        openSendGUI(player, isBroadcast ? SendTarget.ALL : SendTarget.PLAYER, List.of(receiverUUID), message);
    }

    public void openSendGUI(Player player, SendTarget target, List<UUID> receivers, String message) {
        openSendGUI(player, target, receivers, message, 0L, List.of());
    }

    /** @param preset 預先放進附件格的物品（從草稿取回） */
    public void openSendGUI(Player player, SendTarget target, List<UUID> receivers, String message, long deliverAt, List<ItemStack> preset) {
        pendingMails.put(player.getUniqueId(), new PendingMail(target, receivers, message, new ArrayList<>(), deliverAt));
        String title = deliverAt > System.currentTimeMillis()
                ? Msg.t("gui.send.title-scheduled", "time", formatTime(deliverAt)) : Msg.t("gui.send.title");
        Inventory inv = CmailHolder.createInventory(36, color(title), "send", -1);
        for (int i = 0; i < Math.min(27, preset.size()); i++) {
            inv.setItem(i, preset.get(i));
        }

        Material bgMat = Material.matchMaterial(plugin.getConfig().getString("gui.send.background.material", "BLACK_STAINED_GLASS_PANE"));
        if (bgMat == null) bgMat = Material.BLACK_STAINED_GLASS_PANE;
        ItemStack blackGlass = createItem(bgMat, " ");
        
        Material confirmMat = Material.matchMaterial(plugin.getConfig().getString("gui.send.confirm-button.material", "GREEN_STAINED_GLASS_PANE"));
        if (confirmMat == null) confirmMat = Material.GREEN_STAINED_GLASS_PANE;
        ItemStack confirmBtn = createItem(confirmMat, Msg.t("gui.send.confirm-button.name"));
        
        Material cancelMat = Material.matchMaterial(plugin.getConfig().getString("gui.send.cancel-button.material", "RED_STAINED_GLASS_PANE"));
        if (cancelMat == null) cancelMat = Material.RED_STAINED_GLASS_PANE;
        ItemStack cancelBtn = createItem(cancelMat, Msg.t("gui.send.cancel-button.name"));

        for (int i = 27; i < 36; i++) {
            if (i == 29) {
                inv.setItem(i, confirmBtn);
            } else if (i == 31) {
                inv.setItem(i, createItem(Material.WRITABLE_BOOK, Msg.t("gui.send.draft-button.name"), Msg.lines("gui.send.draft-button.lore").toArray(new String[0])));
            } else if (i == 33) {
                inv.setItem(i, cancelBtn);
            } else {
                inv.setItem(i, blackGlass);
            }
        }
        openRefreshing(player, inv);
        playSound(player, "sounds.open-gui", "UI_TOAST_IN");
    }

    static String formatTime(long millis) {
        return new java.text.SimpleDateFormat("yyyy/MM/dd HH:mm").format(new Date(millis));
    }

    public void openMailRead(Player player, int id) {
        plugin.getDb().getMails(player.getUniqueId(), false).thenAccept(mails -> {
            if (mails.stream().noneMatch(m -> m.id() == id)) {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!player.isOnline()) return;
                    player.sendMessage(color(Msg.t("text.mail.read-gone")));
                    playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                    openInbox(player, 0);
                });
                return;
            }
            mails.stream().filter(m -> m.id() == id).findFirst().ifPresent(mail -> {
                // Mark as read immediately when opened
                plugin.getDb().markAsRead(id);
                
                Bukkit.getScheduler().runTask(plugin, () -> {
                    Inventory inv = CmailHolder.createInventory(54, color(Msg.t("text.mail.open-mail-read.m1", "id", id)), "read", id);
                    
                    // Header Row (0-8)
                    ItemStack bg = createItem(Material.BLACK_STAINED_GLASS_PANE, " ");
                    for (int i = 0; i < 9; i++) {
                        inv.setItem(i, bg);
                    }
                    
                    String senderName = getSenderDisplayName(mail.sender());
                    
                    ItemStack info = createItem(Material.BOOK, Msg.t("text.mail.open-mail-read.m2"),
                            Msg.t("text.mail.open-mail-read.m3", "sender-name", senderName),
                            Msg.t("text.mail.open-mail-read.m4", "message", mail.message()),
                            Msg.t("text.mail.open-mail-read.m5"));
                    inv.setItem(0, info);
                    
                    ItemStack returnBtn = createItem(Material.RECOVERY_COMPASS, Msg.t("text.mail.open-mail-read.m6"), Msg.t("text.mail.open-mail-read.m7"));
                    inv.setItem(2, returnBtn);
                    
                    ItemStack deleteBtn = createItem(Material.BARRIER, Msg.t("text.mail.open-mail-read.m8"), Msg.t("text.mail.open-mail-read.m9"));
                    inv.setItem(4, deleteBtn);
                    
                    ItemStack claimBtn = createItem(Material.CHEST, Msg.t("text.mail.open-mail-read.m10"), Msg.t("text.mail.open-mail-read.m11"));
                    inv.setItem(6, claimBtn);
                    
                    inv.setItem(8, createItem(Material.ARROW, Msg.t("text.mail.open-mail-read.m12")));
                    
                    // Attachment slots (9-35)
                    List<ItemStack> attachments = mail.attachments();
                    for (int i = 0; i < Math.min(attachments.size(), 27); i++) {
                        inv.setItem(9 + i, attachments.get(i));
                    }
                    
                    // Footer Row (36-53)
                    for (int i = 36; i < 54; i++) {
                        inv.setItem(i, bg);
                    }
                    
                    openRefreshing(player, inv);
                    playSound(player, "sounds.open-gui", "UI_TOAST_IN");
                });
            });
        });
    }

    public void openDeleteConfirmGUI(Player player, int id) {
        Inventory inv = CmailHolder.createInventory(27, color(Msg.t("text.mail.open-delete-confirm-gui.m1", "id", id)), "delete-confirm", id);
        ItemStack bg = createItem(Material.BLACK_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < 27; i++) {
            inv.setItem(i, bg);
        }
        
        ItemStack confirmBtn = createItem(Material.RED_STAINED_GLASS_PANE, Msg.t("text.mail.open-delete-confirm-gui.m2"), 
                Msg.t("text.mail.open-delete-confirm-gui.m3"), 
                Msg.t("text.mail.open-delete-confirm-gui.m4"));
        ItemStack cancelBtn = createItem(Material.GREEN_STAINED_GLASS_PANE, Msg.t("text.mail.open-delete-confirm-gui.m5"), 
                Msg.t("text.mail.open-delete-confirm-gui.m6"));
                
        inv.setItem(11, confirmBtn);
        inv.setItem(15, cancelBtn);
        
        openRefreshing(player, inv);
        playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
    }

        public void openAdminDeleteConfirmGUI(Player player, int id) {
        Inventory inv = CmailHolder.createInventory(27, color(Msg.t("text.mail.open-admin-delete-confirm-gui.m1", "id", id)), "admin-delete-confirm", id);
        ItemStack bg = createItem(Material.BLACK_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < 27; i++) {
            inv.setItem(i, bg);
        }
        
        ItemStack confirmBtn = createItem(Material.RED_STAINED_GLASS_PANE, Msg.t("text.mail.open-admin-delete-confirm-gui.m2"), 
                Msg.t("text.mail.open-admin-delete-confirm-gui.m3"), 
                Msg.t("text.mail.open-admin-delete-confirm-gui.m4"));
        ItemStack cancelBtn = createItem(Material.GREEN_STAINED_GLASS_PANE, Msg.t("text.mail.open-admin-delete-confirm-gui.m5"), 
                Msg.t("text.mail.open-admin-delete-confirm-gui.m6"));
                
        inv.setItem(11, confirmBtn);
        inv.setItem(15, cancelBtn);
        
        openRefreshing(player, inv);
        playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
    }

    /** 換到另一個 Cmail 介面：舊介面的關閉事件跳過；目前沒開 Cmail 介面時不會有關閉事件，不留旗標。 */
    private void openRefreshing(Player player, Inventory inv) {
        if (player.getOpenInventory().getTopInventory().getHolder(false) instanceof CmailHolder) {
            isRefreshing.add(player.getUniqueId());
        } else {
            isRefreshing.remove(player.getUniqueId());
        }
        player.openInventory(inv);
    }

    /** 郵件是否正被管理員編輯附件（是的話提示玩家）。 */
    private boolean blockedByAdmin(Player player, int id) {
        if (!adminEditing.containsKey(id)) return false;
        player.sendMessage(color(Msg.t("text.mail.admin-editing")));
        playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
        return true;
    }

    /** 管理員預覽第 9–35 格的附件快照（保留空格位置）。 */
    private static List<ItemStack> previewItems(Inventory inv) {
        List<ItemStack> items = new ArrayList<>(27);
        for (int i = 9; i <= 35; i++) {
            ItemStack item = inv.getItem(i);
            items.add(item == null || item.getType() == Material.AIR ? null : item.clone());
        }
        return items;
    }

    /** 管理員離開解鎖中的預覽：存檔、上鎖、解除編輯標記。 */
    private CompletableFuture<Void> saveAndLock(Player player, int id, Inventory inv) {
        UUID admin = player.getUniqueId();
        adminSafetyLock.remove(admin);
        CompletableFuture<Void> f = plugin.getDb().updateMailItems(id, previewItems(inv));
        plugin.getDb().addLog(admin, "attach-edit", id, "");
        f.whenComplete((ok, err) -> {
            if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> adminEditing.remove(id, admin));
        });
        return f;
    }

    /** 可自由放取物品的格子（寄信附件、禮包、管理員修改附件）與玩家自己的背包。 */
    private static boolean inItemArea(String type, InventoryClickEvent event) {
        int slot = event.getRawSlot();
        int top = event.getView().getTopInventory().getSize();
        return switch (type) {
            case "send" -> slot < 27 || slot >= top;
            case "pack" -> slot < 27 || slot >= top;
            case "admin-preview" -> (slot >= 9 && slot <= 35) || slot >= top;
            default -> false;
        };
    }

    /** 玩家離線：清掉介面相關的暫存（關閉介面的事件會先觸發，附件已退還）。 */
    @EventHandler
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        adminPages.remove(id);
        adminBatchSlots.remove(id);
        adminSafetyLock.remove(id);
        chatEditMail.remove(id);
        inboxPages.remove(id);
        pendingMails.remove(id);
        isRefreshing.remove(id);
        previewBatch.remove(id);
        adminSearchPrompt.remove(id);
        adminViews.remove(id);
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof CmailHolder)) return;
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (event.getView().title() == null) return;
        CmailHolder holder = (CmailHolder) event.getView().getTopInventory().getHolder(false);
        String type = holder.type();
        if (!OWN_TYPES.contains(type)) return;

        // 管理員介面：權限中途被拿掉就直接關閉
        if ((type.startsWith("admin") || "original-preview".equals(type)) && !player.hasPermission("cmail.admin")) {
            event.setCancelled(true);
            player.closeInventory();
            return;
        }

        // 雙擊收集會從上方介面吸走同種物品（按鈕、背景、唯讀附件），一律取消
        if (event.getAction() == org.bukkit.event.inventory.InventoryAction.COLLECT_TO_CURSOR) {
            event.setCancelled(true);
            return;
        }

        if (event.getClick() != org.bukkit.event.inventory.ClickType.LEFT && !inItemArea(type, event)) {
            event.setCancelled(true);
            return;
        }

        if ("pack".equals(type)) {
            int slot = event.getRawSlot();
            if (slot >= 27 && slot <= 34) {
                event.setCancelled(true);
            } else if (slot == 35) {
                event.setCancelled(true);
                player.closeInventory();
            }
            return;
        }

        if ("fee-confirm".equals(type)) {
            event.setCancelled(true);
            int slot = event.getRawSlot();
            if (slot == 11) {
                PendingMail pending = pendingMails.remove(player.getUniqueId());
                if (pending == null) {
                    player.closeInventory();
                    return;
                }
                long nonAirCount = pending.attachments().stream().filter(item -> item != null && item.getType() != Material.AIR).count();
                double cost = plugin.getConfig().getDouble("economy.cost-send-mail", 10.0)
                        + (nonAirCount * plugin.getConfig().getDouble("economy.cost-per-attachment", 5.0));
                
                if (VaultHook.getBalance(player) < cost) {
                    player.sendMessage(plugin.getFormattedMessage("messages.insufficient-funds").replace("%cost%", String.valueOf(cost)));
                    playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                    returnPendingMailAttachments(player, pending.attachments());
                    player.closeInventory();
                    return;
                }
                
                if (!VaultHook.withdraw(player, cost)) {
                    // 經濟插件拒絕扣款（例如餘額在這段時間變少了）：不寄出，退還附件
                    player.sendMessage(plugin.getFormattedMessage("messages.insufficient-funds").replace("%cost%", String.valueOf(cost)));
                    playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                    returnPendingMailAttachments(player, pending.attachments());
                    player.closeInventory();
                    return;
                }
                player.sendMessage(plugin.getFormattedMessage("messages.mail-cost-deducted").replace("%cost%", String.valueOf(cost)));
                sendPendingMail(player, pending, cost);
            } else if (slot == 15) {
                PendingMail pending = pendingMails.remove(player.getUniqueId());
                if (pending != null) {
                    returnPendingMailAttachments(player, pending.attachments());
                }
                player.sendMessage(color(Msg.t("text.mail.on-click.m1")));
                playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                player.closeInventory();
            }
            return;
        }

        if ("original-preview".equals(type)) {
            // 原始附件只能看：全部取消，第 8 格返回預覽
            event.setCancelled(true);
            if (event.getRawSlot() == 8) {
                openMailPreview(player, holder.id());
            }
            return;
        }

        if ("delete-confirm".equals(type)) {
            event.setCancelled(true);
            int id = holder.id();
            int slot = event.getRawSlot();
            if (slot == 11) {
                if (blockedByAdmin(player, id)) return;
                plugin.getDb().deleteMail(id).thenRun(() -> {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        player.sendMessage(color(Msg.t("text.mail.on-click.m2")));
                        openInbox(player, 0);
                    });
                });
            } else if (slot == 15) {
                openMailRead(player, id);
            }
            return;
        }

        if ("admin-delete-confirm".equals(type)) {
            event.setCancelled(true);
            int id = holder.id();
            int slot = event.getRawSlot();
            if (slot == 11) {
                plugin.getDb().addLog(player.getUniqueId(), "delete", id, "");
                plugin.getDb().deleteMail(id).thenRun(() -> {
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        player.sendMessage(color(Msg.t("text.mail.on-click.m3")));
                        openAdminMainMenu(player, adminPages.getOrDefault(player.getUniqueId(), 0));
                    });
                });
            } else if (slot == 15) {
                openMailPreview(player, id);
            }
            return;
        }

        if ("inbox".equals(type)) {
            event.setCancelled(true);
            int slot = event.getRawSlot();
            if (slot >= 0 && slot < 45) {
                ItemStack clickedItem = event.getCurrentItem();
                if (clickedItem == null || clickedItem.getItemMeta() == null) return;

                int clickedId = mailIdOf(clickedItem);
                if (clickedId >= 0) openMailRead(player, clickedId);
            } else if (slot == 45) {
                int page = inboxPages.getOrDefault(player.getUniqueId(), 0);
                if (page > 0) openInbox(player, page - 1);
            } else if (slot == 53 && isArrow(event.getCurrentItem())) {
                int page = inboxPages.getOrDefault(player.getUniqueId(), 0);
                openInbox(player, page + 1);
            } else if (slot == 47) {
                // 一鍵領取所有附件：先在背景數附件、回主執行緒檢查空間，再由資料庫原子領取
                if (claiming.contains(player.getUniqueId())) return;
                plugin.getDb().getMails(player.getUniqueId(), false).thenAccept(mails -> {
                    List<ItemStack> all = new ArrayList<>();
                    for (MailData mail : mails) {
                        for (ItemStack item : mail.attachments()) {
                            if (item != null && item.getType() != Material.AIR) {
                                all.add(item);
                            }
                        }
                    }
                    int needed = all.size();
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        if (!player.isOnline()) return;
                        for (MailData mail : mails) {
                            if (blockedByAdmin(player, mail.id())) return;
                        }
                        if (needed == 0) {
                            player.sendMessage(color(Msg.t("text.mail.on-click.m4")));
                            playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                            return;
                        }
                        if (!fits(player, all)) {
                            player.sendMessage(color(Msg.t("text.mail.on-click.m5", "needed", needed)));
                            playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                            return;
                        }
                        claim(player, () -> plugin.getDb().claimAllAttachments(player.getUniqueId()), () -> openInbox(player, 0));
                    });
                });
            }
        } else if ("read".equals(type)) {
            int id = holder.id();
            int slot = event.getRawSlot();
            if (slot >= 0 && slot < 54) {
                if (slot >= 9 && slot <= 35) {
                    event.setCancelled(true);
                    ItemStack clickedItem = event.getCurrentItem();
                    if (clickedItem != null && clickedItem.getType() != Material.AIR) {
                        if (blockedByAdmin(player, id)) return;
                        if (!fits(player, List.of(clickedItem))) {
                            player.sendMessage(color(Msg.t("text.mail.on-click.m6")));
                            playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                            return;
                        }
                        // 以資料庫為準領取這一格（介面上的物品只是顯示）
                        event.getInventory().setItem(slot, null);
                        claim(player, () -> plugin.getDb().claimAttachments(id, player.getUniqueId(), slot - 9), () -> openMailRead(player, id));
                    }
                } else {
                    event.setCancelled(true);
                    if (slot == 8) {
                        openInbox(player, inboxPages.getOrDefault(player.getUniqueId(), 0));
                    } else if (slot == 6) {
                        if (blockedByAdmin(player, id)) return;
                        List<ItemStack> toClaim = new ArrayList<>();
                        for (int i = 9; i <= 35; i++) {
                            ItemStack item = event.getInventory().getItem(i);
                            if (item != null && item.getType() != Material.AIR) {
                                toClaim.add(item);
                            }
                        }
                        if (toClaim.isEmpty()) {
                            player.sendMessage(color(Msg.t("text.mail.on-click.m7")));
                            playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                            return;
                        }
                        if (!fits(player, toClaim)) {
                            player.sendMessage(color(Msg.t("text.mail.on-click.m8", "to-claim", toClaim.size())));
                            playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                            return;
                        }
                        for (int i = 9; i <= 35; i++) {
                            event.getInventory().setItem(i, null);
                        }
                        claim(player, () -> plugin.getDb().claimAttachments(id, player.getUniqueId(), -1), () -> openMailRead(player, id));
                    } else if (slot == 4) {
                        if (blockedByAdmin(player, id)) return;
                        boolean hasAttachments = false;
                        for (int i = 9; i <= 35; i++) {
                            ItemStack item = event.getInventory().getItem(i);
                            if (item != null && item.getType() != Material.AIR) {
                                hasAttachments = true;
                                break;
                            }
                        }
                        if (hasAttachments) {
                            openDeleteConfirmGUI(player, id);
                        } else {
                            plugin.getDb().deleteMail(id).thenRun(() -> {
                                Bukkit.getScheduler().runTask(plugin, () -> {
                                    player.sendMessage(color(Msg.t("text.mail.on-click.m9")));
                                    playSound(player, "sounds.success", "BLOCK_NOTE_BLOCK_PLING");
                                    openInbox(player, 0);
                                });
                            });
                        }
                    } else if (slot == 2) {
                        if (blockedByAdmin(player, id)) return;
                        plugin.getDb().getMails(player.getUniqueId(), false).thenAccept(mails -> {
                            mails.stream().filter(m -> m.id() == id).findFirst().ifPresent(mail -> {
                                if (mail.sender().equals(new UUID(0L, 0L)) || mail.sender().equals(player.getUniqueId())) {
                                    // 系統郵件退回後收件人會變成「伺服器」，郵件與附件就沒人領得到
                                    Bukkit.getScheduler().runTask(plugin, () -> {
                                        player.sendMessage(color(Msg.t("text.mail.return-system")));
                                        playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                                    });
                                    return;
                                }
                                long origCount = mail.originalAttachments().stream().filter(item -> item != null && item.getType() != Material.AIR).count();
                                long currCount = mail.attachments().stream().filter(item -> item != null && item.getType() != Material.AIR).count();
                                if (currCount < origCount) {
                                    Bukkit.getScheduler().runTask(plugin, () -> {
                                        player.sendMessage(color(Msg.t("text.mail.on-click.m10")));
                                        playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                                    });
                                    return;
                                }
                                plugin.getDb().returnMail(id).thenRun(() -> {
                                    Bukkit.getScheduler().runTask(plugin, () -> {
                                         player.sendMessage(color(Msg.t("text.mail.on-click.m11")));
                                         playSuccessSound(player);
                                         openInbox(player, 0);
                                     });
                                 });
                            });
                        });
                    }
                }
            } else {
                if (event.isShiftClick()) {
                    event.setCancelled(true);
                }
            }
        } else if ("send".equals(type)) {
            int slot = event.getRawSlot();
            if (slot >= 27 && slot <= 35) {
                event.setCancelled(true);
                if (slot == 29) {
                    PendingMail pending = pendingMails.remove(player.getUniqueId());
                    if (pending == null) return;

                    List<ItemStack> items = new ArrayList<>();
                    for (int i = 0; i < 27; i++) {
                        ItemStack item = event.getInventory().getItem(i);
                        if (item != null && item.getType() != Material.AIR) {
                            items.add(item);
                        } else {
                            items.add(null);
                        }
                    }

                    boolean economyEnabled = plugin.getConfig().getBoolean("economy.enabled", false) && VaultHook.isHooked();
                    if (economyEnabled) {
                        long nonAirCount = items.stream().filter(item -> item != null && item.getType() != Material.AIR).count();
                        double cost = plugin.getConfig().getDouble("economy.cost-send-mail", 10.0)
                                + (nonAirCount * plugin.getConfig().getDouble("economy.cost-per-attachment", 5.0));
                        if (VaultHook.getBalance(player) < cost) {
                            player.sendMessage(plugin.getFormattedMessage("messages.insufficient-funds").replace("%cost%", String.valueOf(cost)));
                            playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                            
                            // Return items to inventory
                            for (ItemStack item : items) {
                                if (item != null && item.getType() != Material.AIR) {
                                    Map<Integer, ItemStack> leftOver = player.getInventory().addItem(item);
                                    for (ItemStack drop : leftOver.values()) {
                                        player.getWorld().dropItemNaturally(player.getLocation(), drop);
                                    }
                                }
                            }
                            // Clear GUI slots
                            for (int i = 0; i < 27; i++) {
                                event.getInventory().setItem(i, null);
                            }
                            player.closeInventory();
                            return;
                        }
                        
                        pendingMails.put(player.getUniqueId(), pending.withAttachments(items));
                        for (int i = 0; i < 27; i++) {
                            event.getInventory().setItem(i, null);
                        }
                        openSendConfirmGUI(player, cost);
                        return;
                    }

                    for (int i = 0; i < 27; i++) {
                        event.getInventory().setItem(i, null);
                    }
                    sendPendingMail(player, pending.withAttachments(items), 0);
                } else if (slot == 31) {
                    PendingMail pending = pendingMails.get(player.getUniqueId());
                    if (pending == null) return;
                    List<ItemStack> items = new ArrayList<>();
                    for (int i = 0; i < 27; i++) {
                        ItemStack item = event.getInventory().getItem(i);
                        items.add(item == null || item.getType() == Material.AIR ? null : item);
                    }
                    saveDraft(player, pending.withAttachments(items));
                    // 物品交給草稿：先清掉介面，關閉時就不會退還
                    for (int i = 0; i < 27; i++) {
                        event.getInventory().setItem(i, null);
                    }
                    pendingMails.remove(player.getUniqueId());
                    player.closeInventory();
                } else if (slot == 33) {
                    pendingMails.remove(player.getUniqueId());
                    player.closeInventory();
                }
            }
        } else if ("main".equals(type)) {
            event.setCancelled(true);
            if (event.getRawSlot() == 11) openInbox(player);
            else if (event.getRawSlot() == 13 && extra != null) extra.openDrafts(player, 0);
            else if (event.getRawSlot() == 22 && extra != null) extra.openBlockList(player);
        } else if ("admin-list".equals(type)) {
            event.setCancelled(true);
            int slot = event.getRawSlot();
            if (slot >= 0 && slot < 45) {
                String[] batches = adminBatchSlots.get(player.getUniqueId());
                if (batches != null && batches[slot] != null && batch != null && player.hasPermission(BatchGUI.PERMISSION)) {
                    batch.openList(player, batches[slot], 0);
                    return;
                }
                ItemStack clickedItem = event.getCurrentItem();
                int clickedId = mailIdOf(clickedItem);
                if (clickedId >= 0) openMailPreview(player, clickedId);
            } else if (slot == 45) {
                int page = adminPages.getOrDefault(player.getUniqueId(), 0);
                if (page > 0) openAdminMainMenu(player, page - 1);
            } else if (slot == 53 && isArrow(event.getCurrentItem())) {
                int page = adminPages.getOrDefault(player.getUniqueId(), 0);
                openAdminMainMenu(player, page + 1);
            } else if (slot == 46) {
                AdminView v = adminViews.getOrDefault(player.getUniqueId(), AdminView.DEFAULT);
                AdminFilter[] all = AdminFilter.values();
                adminViews.put(player.getUniqueId(), new AdminView(all[(v.filter().ordinal() + 1) % all.length], v.query(), v.queryUuid()));
                openAdminMainMenu(player, 0);
            } else if (slot == 47) {
                adminSearchPrompt.add(player.getUniqueId());
                player.closeInventory();
                player.sendMessage(color(Msg.t("text.admin-filter.search-prompt")));
            } else if (slot == 48) {
                AdminView v = adminViews.getOrDefault(player.getUniqueId(), AdminView.DEFAULT);
                adminViews.put(player.getUniqueId(), new AdminView(v.filter(), null, null));
                openAdminMainMenu(player, 0);
            } else if (slot == 50 && extra != null) {
                extra.openLogs(player, 0);
            }
        } else if ("admin-preview".equals(type)) {
            int id = holder.id();
            int slot = event.getRawSlot();
            boolean isUnlocked = adminSafetyLock.getOrDefault(player.getUniqueId(), false);

            if (slot >= 0 && slot < 54) {
                if (slot >= 9 && slot <= 35) {
                    if (!isUnlocked) {
                        event.setCancelled(true);
                    }
                } else {
                    event.setCancelled(true);
                    if (slot == 8) {
                        playSound(player, "sounds.success", "BLOCK_NOTE_BLOCK_PLING");
                        if (isUnlocked) {
                            // 上鎖：先把畫面上的修改存起來再重開（不然拿走的物品會複製、放進去的會消失）
                            saveAndLock(player, id, event.getInventory()).thenRun(() -> Bukkit.getScheduler().runTask(plugin, () -> openMailPreview(player, id)));
                        } else {
                            UUID other = adminEditing.get(id);
                            if (other != null && !other.equals(player.getUniqueId())) {
                                player.sendMessage(color(Msg.t("text.mail.admin-editing-other", "player", getSenderDisplayName(other))));
                                playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                                return;
                            }
                            adminEditing.put(id, player.getUniqueId());
                            adminSafetyLock.put(player.getUniqueId(), true);
                            openMailPreview(player, id);
                        }
                    } else if (slot == 2) {
                        if (!isUnlocked) {
                            player.sendMessage(color(Msg.t("text.mail.on-click.m12")));
                            playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                            return;
                        }
                        chatEditMail.put(player.getUniqueId(), id);
                        player.closeInventory();
                        player.sendMessage(color(Msg.t("text.mail.on-click.m13")));
                    } else if (slot == 4) {
                        if (!isUnlocked) {
                            player.sendMessage(color(Msg.t("text.mail.on-click.m14")));
                            playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                            return;
                        }
                        plugin.getDb().updateMailItems(id, previewItems(event.getInventory())).thenRun(() -> {
                            plugin.getDb().addLog(player.getUniqueId(), "attach-edit", id, "");
                            Bukkit.getScheduler().runTask(plugin, () -> {
                                player.sendMessage(color(Msg.t("text.mail.on-click.m15")));
                                playSound(player, "sounds.success", "BLOCK_NOTE_BLOCK_PLING");
                                openMailPreview(player, id);
                            });
                        });
                    } else if (slot == 5 || slot == 6) {
                        Runnable next = slot == 5 ? () -> openAdminDeleteConfirmGUI(player, id) : () -> openAdminOriginalAttachments(player, id);
                        if (isUnlocked) {
                            // 換畫面前先存檔上鎖（換畫面時不會觸發關閉自動存檔）
                            saveAndLock(player, id, event.getInventory()).thenRun(() -> Bukkit.getScheduler().runTask(plugin, next));
                        } else {
                            next.run();
                        }
                    } else if (slot == 49) {
                        String batchId = previewBatch.get(player.getUniqueId());
                        if (batchId != null && batch != null && player.hasPermission(BatchGUI.PERMISSION)) {
                            batch.openList(player, batchId, 0);
                        } else {
                            openAdminMainMenu(player, adminPages.getOrDefault(player.getUniqueId(), 0));
                        }
                    }
                }
            } else {
                if (!isUnlocked && event.isShiftClick()) {
                    event.setCancelled(true);
                }
            }
        }
    }

    private static boolean isArrow(@Nullable ItemStack item) {
        return item != null && item.getType() == Material.ARROW;
    }

    /** 這些物品放不放得進背包（在背包複本上模擬，包含疊進現有物品的空間；不動到玩家的背包）。 */
    private static boolean fits(Player player, List<ItemStack> items) {
        ItemStack[] contents = player.getInventory().getStorageContents();
        Inventory copy = Bukkit.createInventory(null, ((contents.length + 8) / 9) * 9);
        for (int i = 0; i < contents.length; i++) {
            copy.setItem(i, contents[i] == null ? null : contents[i].clone());
        }
        for (int i = contents.length; i < copy.getSize(); i++) {
            copy.setItem(i, new ItemStack(Material.BARRIER));
        }
        List<ItemStack> clones = new ArrayList<>(items.size());
        for (ItemStack it : items) {
            if (it != null && it.getType() != Material.AIR) {
                clones.add(it.clone());
            }
        }
        return copy.addItem(clones.toArray(new ItemStack[0])).isEmpty();
    }

    /**
     * 領取：同一位玩家同時只能有一個領取在進行；資料庫確認清空後才在主執行緒給物品，
     * 背包放不下的掉在腳下（只有本人撿得起來）。
     */
    private void claim(Player player, java.util.function.Supplier<CompletableFuture<List<ItemStack>>> start, Runnable reopen) {
        UUID uuid = player.getUniqueId();
        // 先拿到鎖才開始資料庫領取；已在領取中就直接忽略這次點擊（不能先送出再取消，資料庫照樣會清空附件）
        if (!claiming.add(uuid)) {
            return;
        }
        CompletableFuture<List<ItemStack>> future;
        try {
            future = start.get();
        } catch (RuntimeException e) {
            claiming.remove(uuid);
            throw e;
        }
        future.whenComplete((items, error) -> {
            if (!plugin.isEnabled()) {
                claiming.remove(uuid);
                // 停用中不能再排程：物品已從郵件取出，直接寫回成寄給自己的郵件
                if (items != null && !items.isEmpty()) {
                    try {
                        plugin.getDb().saveMailNow(uuid, uuid, Msg.t("text.mail.claim.m2"), items);
                    } catch (Exception e) {
                        Recovery.save(plugin, uuid, items);
                    }
                }
                return;
            }
            Bukkit.getScheduler().runTask(plugin, () -> {
                claiming.remove(uuid);
                Player p = Bukkit.getPlayer(uuid);
                if (items == null || items.isEmpty()) {
                    if (p != null) {
                        p.sendMessage(color(Msg.t("text.mail.claim.m1")));
                        playSound(p, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                        reopen.run();
                    }
                    return;
                }
                if (p == null) {
                    // 玩家剛好離線：物品已從郵件取出，放回一封寄給自己的郵件，不會消失
                    plugin.getDb().saveMail(uuid, uuid, Msg.t("text.mail.claim.m2"), items).exceptionally(err -> {
                        // 連寄給自己都寫不進去：暫存成檔案，稍後自動放回
                        Recovery.save(plugin, uuid, items);
                        return null;
                    });
                    return;
                }
                for (ItemStack item : items) {
                    for (ItemStack rest : p.getInventory().addItem(item).values()) {
                        org.bukkit.entity.Item drop = p.getWorld().dropItem(p.getLocation(), rest);
                        drop.setOwner(uuid);
                    }
                }
                p.sendMessage(getFormattedMessage("messages.attachments-claimed"));
                playSuccessSound(p);
                reopen.run();
            });
        });
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof CmailHolder)) return;
        if (!(event.getPlayer() instanceof Player player)) return;
        if (isRefreshing.remove(player.getUniqueId())) {
            return;
        }

        String packName = activePackEditors.remove(player.getUniqueId());
        if (packName != null) {
            List<ItemStack> items = new ArrayList<>();
            for (int i = 0; i < 27; i++) {
                ItemStack item = event.getInventory().getItem(i);
                if (item != null && item.getType() != Material.AIR) {
                    items.add(item);
                } else {
                    items.add(null);
                }
            }
            
            java.io.File packFile = PackFiles.resolve(plugin.getDataFolder(), packName);
            if (packFile == null) {
                // 名稱在 /cmail savepack 已檢查過，這裡只是保險：退還物品
                player.sendMessage(color(Msg.t("text.main.on-command.pack-name-invalid")));
                returnPendingMailAttachments(player, items);
                return;
            }
            packFile.getParentFile().mkdirs();
            org.bukkit.configuration.file.YamlConfiguration packConfig = new org.bukkit.configuration.file.YamlConfiguration();
            packConfig.set("items", items);
            try {
                packConfig.save(packFile);
                PackFiles.invalidate();
                player.sendMessage(color(Msg.t("text.mail.on-close.m1", "pack-name", packName)));
            } catch (Exception e) {
                player.sendMessage(color(Msg.t("text.mail.on-close.m2", "message", e.getMessage())));
                plugin.getLogger().log(java.util.logging.Level.SEVERE, Msg.t("text.database.pack-save-failed", "pack", packName), e);
                for (ItemStack item : items) {
                    if (item != null) {
                        Map<Integer, ItemStack> leftOver = player.getInventory().addItem(item);
                        for (ItemStack drop : leftOver.values()) {
                            player.getWorld().dropItemNaturally(player.getLocation(), drop);
                        }
                    }
                }
            }
            return;
        }

        if (event.getView().title() != null) {
            CmailHolder holder = (CmailHolder) event.getView().getTopInventory().getHolder(false);
        String type = holder.type();
            if ("send".equals(type)) {
                for (int i = 0; i < 27; i++) {
                    ItemStack item = event.getInventory().getItem(i);
                    if (item != null && item.getType() != Material.AIR) {
                        Map<Integer, ItemStack> leftOver = player.getInventory().addItem(item);
                        for (ItemStack drop : leftOver.values()) {
                            player.getWorld().dropItemNaturally(player.getLocation(), drop);
                        }
                    }
                }
            } else if ("admin-preview".equals(type)) {
                try {
                    int mailId = holder.id();
                    Boolean isUnlocked = adminSafetyLock.get(player.getUniqueId());
                    if (isUnlocked != null && isUnlocked) {
                        saveAndLock(player, mailId, event.getInventory());
                        player.sendMessage(color(Msg.t("text.mail.on-close.m3")));
                    } else {
                        adminSafetyLock.remove(player.getUniqueId());
                        adminEditing.remove(mailId, player.getUniqueId());
                    }
                } catch (Exception ignored) {}
            } else if ("read".equals(type)) {
                boolean hasLeftOver = false;
                for (int i = 9; i <= 35; i++) {
                    ItemStack item = event.getInventory().getItem(i);
                    if (item != null && item.getType() != Material.AIR) {
                        hasLeftOver = true;
                        break;
                    }
                }
                if (hasLeftOver) {
                    player.sendMessage(color(Msg.t("text.mail.on-close.m4")));
                    playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                }
            } else if ("fee-confirm".equals(type)) {
                PendingMail pending = pendingMails.remove(player.getUniqueId());
                if (pending != null) {
                    returnPendingMailAttachments(player, pending.attachments());
                    player.sendMessage(color(Msg.t("text.mail.on-close.m5")));
                    playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                }
            }
        }
        pendingMails.remove(player.getUniqueId());
    }

    @EventHandler
    public void onDrag(org.bukkit.event.inventory.InventoryDragEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof CmailHolder)) return;
        if (event.getView().title() == null) return;
        CmailHolder holder = (CmailHolder) event.getView().getTopInventory().getHolder(false);
        String type = holder.type();

        if ("inbox".equals(type) || "main".equals(type) || "admin-list".equals(type) || "read".equals(type) || "delete-confirm".equals(type) || "admin-delete-confirm".equals(type) || "original-preview".equals(type) || "fee-confirm".equals(type)) {
            event.setCancelled(true);
        } else if ("send".equals(type) || "admin-preview".equals(type)) {
            int minAllowed = "send".equals(type) ? 0 : 9;
            int maxAllowed = "send".equals(type) ? 26 : 35;
            
            if ("admin-preview".equals(type)) {
                Player player = (Player) event.getWhoClicked();
                boolean isUnlocked = adminSafetyLock.getOrDefault(player.getUniqueId(), false);
                if (!isUnlocked) {
                    event.setCancelled(true);
                    return;
                }
            }
            
            for (int rawSlot : event.getRawSlots()) {
                if (rawSlot < 54) {
                    if (rawSlot < minAllowed || rawSlot > maxAllowed) {
                        event.setCancelled(true);
                        return;
                    }
                }
            }
        }
    }

    @EventHandler(priority = org.bukkit.event.EventPriority.LOWEST)
    public void onChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        boolean search = adminSearchPrompt.remove(uuid);
        Integer mailId = search ? null : chatEditMail.remove(uuid);
        if (!search && mailId == null) return;
        event.setCancelled(true);
        String message = PlainTextComponentSerializer.plainText().serialize(event.message()).trim();

        if (search) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!player.isOnline() || !player.hasPermission("cmail.admin")) return;
                if (message.isEmpty() || message.equalsIgnoreCase("cancel")) {
                    player.sendMessage(color(Msg.t("text.admin-filter.search-cancelled")));
                } else {
                    String q = message.length() > 32 ? message.substring(0, 32) : message;
                    org.bukkit.OfflinePlayer op = Bukkit.getOfflinePlayerIfCached(q);
                    AdminView v = adminViews.getOrDefault(uuid, AdminView.DEFAULT);
                    adminViews.put(uuid, new AdminView(v.filter(), q, op == null ? null : op.getUniqueId()));
                }
                openAdminMainMenu(player, 0);
            });
            return;
        }

        if (message.equalsIgnoreCase("cancel") || message.isEmpty()) {
            player.sendMessage(color(Msg.t("text.mail.on-chat.m1")));
            Bukkit.getScheduler().runTask(plugin, () -> openMailPreview(player, mailId));
            return;
        }

        String text = message.length() > 1000 ? message.substring(0, 1000) : message;
        plugin.getDb().addLog(uuid, "message-edit", mailId, text);
        plugin.getDb().updateMailMessage(mailId, text).thenRun(() -> {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!player.isOnline()) return;
                player.sendMessage(color(Msg.t("text.mail.on-chat.m2")));
                openMailPreview(player, mailId);
            });
        });
    }

    /** 管理員總表：同一次群發的郵件合併成一個箱子（點開是群組列表），其他郵件一封一格。 */
    public void openAdminMainMenu(Player player, int page) {
        adminPages.put(player.getUniqueId(), page);
        AdminView view = adminViews.getOrDefault(player.getUniqueId(), AdminView.DEFAULT);
        long now = System.currentTimeMillis();
        plugin.getDb().getAllMails().thenAccept(all -> {
            // 篩選與分組在背景執行緒做，主執行緒只放物品
            String q = view.query() == null ? null : view.query().toLowerCase(java.util.Locale.ROOT);
            List<MailData> mails = new ArrayList<>();
            for (MailData m : all) {
                if (matches(m, view.filter(), now) && (q == null
                        || m.sender().equals(view.queryUuid()) || m.receiver().equals(view.queryUuid())
                        || (m.message() != null && m.message().toLowerCase(java.util.Locale.ROOT).contains(q)))) {
                    mails.add(m);
                }
            }
            List<Object> entries = new ArrayList<>();
            Map<String, List<MailData>> groups = new java.util.LinkedHashMap<>();
            for (MailData m : mails) {
                if (m.batchId() == null) {
                    entries.add(m);
                    continue;
                }
                List<MailData> g = groups.get(m.batchId());
                if (g == null) {
                    g = new ArrayList<>();
                    groups.put(m.batchId(), g);
                    entries.add(m.batchId());
                }
                g.add(m);
            }
            Bukkit.getScheduler().runTask(plugin, () -> {
                Inventory inv = CmailHolder.createInventory(54, color(Msg.t("text.mail.open-admin-main-menu.m1")), "admin-list", -1);

                int start = page * 45;
                int end = Math.min(start + 45, entries.size());
                String[] slotBatch = new String[45];

                java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy/MM/dd HH:mm:ss");

                for (int i = start; i < end; i++) {
                    Object entry = entries.get(i);
                    List<MailData> group = entry instanceof String b ? groups.get(b) : null;
                    MailData mail = group != null ? group.get(0) : (MailData) entry;
                    if (group != null && group.size() > 1) {
                        long unclaimed = group.stream().filter(m -> m.attachments().stream()
                                .anyMatch(item -> item != null && item.getType() != Material.AIR)).count();
                        long returned = group.stream().filter(MailData::returned).count();
                        slotBatch[i - start] = mail.batchId();
                        inv.setItem(i - start, createItem(Material.CHEST, Msg.t("text.mail.open-admin-main-menu.m2", "group", group.size()),
                                Msg.t("text.mail.open-admin-main-menu.m3", "sender", getSenderDisplayName(mail.sender())),
                                Msg.t("text.mail.open-admin-main-menu.m4", "message", mail.message()),
                                Msg.t("text.mail.open-admin-main-menu.m5", "unclaimed", unclaimed),
                                Msg.t("text.mail.open-admin-main-menu.m6", "returned", returned),
                                Msg.t("text.mail.open-admin-main-menu.m7", "timestamp", sdf.format(new Date(mail.timestamp()))),
                                "",
                                Msg.t("text.mail.open-admin-main-menu.m8")));
                        continue;
                    }
                    String senderName = getSenderDisplayName(mail.sender());
                    String receiverName = getReceiverDisplayName(mail.receiver());

                    ItemStack mailItem = createItem(Material.WRITTEN_BOOK, Msg.t("text.mail.open-admin-main-menu.m9", "id", mail.id()),
                            Msg.t("text.mail.open-admin-main-menu.m10", "sender-name", senderName),
                            Msg.t("text.mail.open-admin-main-menu.m11", "receiver-name", receiverName),
                            Msg.t("text.mail.open-admin-main-menu.m12", "message", mail.message()),
                            Msg.t("text.mail.open-admin-main-menu.m13", "count", mail.attachments().stream().filter(item -> item != null && item.getType() != Material.AIR).count()),
                            Msg.t("text.mail.open-admin-main-menu.m14", "read", statusOf(mail, now)),
                            Msg.t("text.mail.open-admin-main-menu.m15", "timestamp", sdf.format(new Date(mail.timestamp()))),
                            "",
                            Msg.t("text.mail.open-admin-main-menu.m16"));
                    inv.setItem(i - start, withMailId(mailItem, mail.id()));
                }
                adminBatchSlots.put(player.getUniqueId(), slotBatch);

                ItemStack bg = createItem(Material.BLACK_STAINED_GLASS_PANE, " ");
                for (int i = 45; i < 54; i++) {
                    inv.setItem(i, bg);
                }

                if (page > 0) {
                    inv.setItem(45, createItem(Material.ARROW, Msg.t("text.mail.open-admin-main-menu.m17")));
                }
                inv.setItem(49, createItem(Material.PAPER, Msg.t("text.mail.open-admin-main-menu.m18", "page", (page + 1))));
                inv.setItem(46, createItem(Material.HOPPER, Msg.t("text.admin-filter.filter-button"),
                        Msg.t("text.admin-filter.current", "filter", Msg.t("text.admin-filter.modes." + view.filter().name().toLowerCase(java.util.Locale.ROOT))),
                        Msg.t("text.admin-filter.filter-hint")));
                inv.setItem(47, createItem(Material.SPYGLASS, Msg.t("text.admin-filter.search-button"),
                        Msg.t("text.admin-filter.search-current", "query", view.query() == null ? Msg.t("text.admin-filter.none") : view.query()),
                        Msg.t("text.admin-filter.search-hint")));
                if (view.query() != null) {
                    inv.setItem(48, createItem(Material.MILK_BUCKET, Msg.t("text.admin-filter.clear-button")));
                }
                inv.setItem(50, createItem(Material.KNOWLEDGE_BOOK, Msg.t("text.logs.button"), Msg.t("text.logs.button-hint")));
                if (end < entries.size()) {
                    inv.setItem(53, createItem(Material.ARROW, Msg.t("text.mail.open-admin-main-menu.m19")));
                }

                player.openInventory(inv);
                playSound(player, "sounds.open-gui", "UI_TOAST_IN");
            });
        });
    }

    private static boolean matches(MailData m, AdminFilter f, long now) {
        return switch (f) {
            case ALL -> true;
            case UNCLAIMED -> m.attachments().stream().anyMatch(i -> i != null && i.getType() != Material.AIR);
            case UNREAD -> !m.isRead() && m.timestamp() <= now;
            case RETURNED -> m.returned();
            case SCHEDULED -> m.timestamp() > now;
        };
    }

    private String statusOf(MailData mail, long now) {
        if (mail.timestamp() > now) return Msg.t("text.status.scheduled", "time", formatTime(mail.timestamp()));
        return Msg.t(mail.returned() ? "text.status.returned" : mail.isRead() ? "text.status.read" : "text.status.unread");
    }

    public void openMailPreview(Player player, int id) {
        plugin.getDb().getMail(id).thenAccept(mail -> {
            if (mail == null) {
                Bukkit.getScheduler().runTask(plugin, () -> adminMailGone(player, id));
                return;
            }
            {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!player.isOnline()) return;
                    if (mail.batchId() != null) previewBatch.put(player.getUniqueId(), mail.batchId());
                    else previewBatch.remove(player.getUniqueId());
                    Inventory inv = CmailHolder.createInventory(54, color(Msg.t("text.mail.open-mail-preview.m1", "id", id)), "admin-preview", id);
                    
                    ItemStack bg = createItem(Material.BLACK_STAINED_GLASS_PANE, " ");
                    for (int i = 0; i < 9; i++) {
                        inv.setItem(i, bg);
                    }
                    
                    String senderName = getSenderDisplayName(mail.sender());
                    String receiverName = getReceiverDisplayName(mail.receiver());
                    
                    ItemStack info = createItem(Material.BOOK, Msg.t("text.mail.open-mail-preview.m2"),
                            Msg.t("text.mail.open-mail-preview.m3", "sender-name", senderName),
                            Msg.t("text.mail.open-mail-preview.m4", "receiver-name", receiverName),
                            Msg.t("text.mail.open-mail-preview.m5", "read", statusOf(mail, System.currentTimeMillis())));
                    inv.setItem(0, info);
                    
                    boolean isUnlocked = adminSafetyLock.getOrDefault(player.getUniqueId(), false);
                    
                    ItemStack editMsg = createItem(Material.WRITABLE_BOOK, Msg.t("text.mail.open-mail-preview.m6"),
                            Msg.t("text.mail.open-mail-preview.m7", "message", mail.message()),
                            "",
                            Msg.t("text.mail.open-mail-preview.m8"),
                            Msg.t("text.mail.open-mail-preview.m9", "unlocked", Msg.t(isUnlocked ? "text.status.unlocked" : "text.status.locked")));
                    inv.setItem(2, editMsg);
                    
                    ItemStack saveBtn = createItem(Material.EMERALD, Msg.t("text.mail.open-mail-preview.m10"),
                            Msg.t("text.mail.open-mail-preview.m11"),
                            "",
                            Msg.t("text.mail.open-mail-preview.m12", "unlocked", Msg.t(isUnlocked ? "text.status.unlocked" : "text.status.locked")));
                    inv.setItem(4, saveBtn);

                    ItemStack deleteBtn = createItem(Material.BARRIER, Msg.t("text.mail.open-mail-preview.m13"), 
                            Msg.t("text.mail.open-mail-preview.m14"), 
                            Msg.t("text.mail.open-mail-preview.m15"));
                    inv.setItem(5, deleteBtn);
                    
                    ItemStack origBtn = createItem(Material.BOOK, Msg.t("text.mail.open-mail-preview.m16"), Msg.t("text.mail.open-mail-preview.m17"));
                    inv.setItem(6, origBtn);
                    
                    ItemStack lockBtn = isUnlocked ?
                            createItem(Material.LIME_DYE, Msg.t("text.mail.open-mail-preview.m18"), Msg.t("text.mail.open-mail-preview.m19")) :
                            createItem(Material.RED_DYE, Msg.t("text.mail.open-mail-preview.m20"), Msg.t("text.mail.open-mail-preview.m21"));
                    inv.setItem(8, lockBtn);
                    
                    List<ItemStack> attachments = mail.attachments();
                    for (int i = 0; i < Math.min(attachments.size(), 27); i++) {
                        inv.setItem(9 + i, attachments.get(i));
                    }
                    
                    for (int i = 36; i < 54; i++) {
                        inv.setItem(i, bg);
                    }
                    inv.setItem(49, createItem(Material.ARROW, Msg.t("text.mail.open-mail-preview.m22")));
                    
                    openRefreshing(player, inv);
                    playSound(player, "sounds.open-gui", "UI_TOAST_IN");
                });
            }
        });
    }

    public void openSendConfirmGUI(Player player, double cost) {
        Inventory inv = CmailHolder.createInventory(27, color(Msg.t("text.mail.open-send-confirm-gui.m1")), "fee-confirm", -1);
        ItemStack bg = createItem(Material.BLACK_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < 27; i++) {
            inv.setItem(i, bg);
        }
        
        ItemStack confirmBtn = createItem(Material.GREEN_STAINED_GLASS_PANE, Msg.t("text.mail.open-send-confirm-gui.m2"), 
                Msg.t("text.mail.open-send-confirm-gui.m3"), 
                Msg.t("text.mail.open-send-confirm-gui.m4", "cost", cost),
                "",
                Msg.t("text.mail.open-send-confirm-gui.m5"));
        ItemStack cancelBtn = createItem(Material.RED_STAINED_GLASS_PANE, Msg.t("text.mail.open-send-confirm-gui.m6"), 
                Msg.t("text.mail.open-send-confirm-gui.m7"));
                
        inv.setItem(11, confirmBtn);
        inv.setItem(15, cancelBtn);
        
        openRefreshing(player, inv);
        playSound(player, "sounds.open-gui", "UI_TOAST_IN");
    }

    private void returnPendingMailAttachments(Player player, List<ItemStack> attachments) {
        for (ItemStack item : attachments) {
            if (item != null && item.getType() != Material.AIR) {
                Map<Integer, ItemStack> leftOver = player.getInventory().addItem(item);
                for (ItemStack drop : leftOver.values()) {
                    player.getWorld().dropItemNaturally(player.getLocation(), drop);
                }
            }
        }
    }

    /**
     * 寫入資料庫；成功後才提示寄出。寫入失敗時退還附件與已扣的費用（paid）；
     * 玩家已離線或插件正在停用時，附件暫存到 recovery/，稍後自動寄回給本人。
     */
    /** 寄出前確認收件人沒有封鎖寄件人（管理員不受限）；被封鎖時退還附件與費用。 */
    private void sendPendingMail(Player player, PendingMail pending, double paid) {
        UUID senderId = player.getUniqueId();
        if (pending.target() == SendTarget.PLAYER && !player.hasPermission("cmail.admin")
                && plugin.getConfig().getBoolean("block-list.enabled", true)) {
            plugin.getDb().isBlocked(pending.receivers().get(0), senderId).thenAccept(blocked -> {
                if (!blocked) {
                    doSendPendingMail(senderId, pending, paid);
                    return;
                }
                if (!plugin.isEnabled()) {
                    Recovery.save(plugin, senderId, pending.attachments());
                    return;
                }
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (paid > 0 && !VaultHook.deposit(Bukkit.getOfflinePlayer(senderId), paid)) {
                        plugin.getLogger().warning(Msg.t("text.status.refund-lost", "uuid", senderId, "amount", paid));
                    }
                    Player p = Bukkit.getPlayer(senderId);
                    if (p == null) {
                        Recovery.save(plugin, senderId, pending.attachments());
                        return;
                    }
                    returnPendingMailAttachments(p, pending.attachments());
                    p.sendMessage(color(Msg.t("text.block.you-are-blocked-refund")));
                    playSound(p, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                    p.closeInventory();
                });
            });
            return;
        }
        doSendPendingMail(senderId, pending, paid);
    }

    private void doSendPendingMail(UUID senderId, PendingMail pending, double paid) {
        long at = pending.deliverAt();
        boolean scheduled = at > System.currentTimeMillis();
        java.util.concurrent.CompletableFuture<Void> save;
        Runnable onSent;
        if (pending.target() == SendTarget.ALL) {
            save = plugin.getDb().saveBroadcastMail(senderId, pending.message(), pending.attachments(), at);
            plugin.getDb().addLog(senderId, scheduled ? "schedule" : "broadcast", -1, "all: " + pending.message());
            onSent = () -> {
                if (!scheduled) {
                    plugin.notifyOnlineReceivers(Bukkit.getOnlinePlayers().stream().map(Player::getUniqueId).toList());
                }
                sentFeedback(senderId, scheduled ? scheduledText(at) : plugin.getFormattedMessage("messages.broadcast-sent"));
            };
        } else if (pending.target() == SendTarget.LINK_DC || pending.target() == SendTarget.ONLINE_LINK_DC) {
            String sentKey = pending.target() == SendTarget.ONLINE_LINK_DC ? "messages.online-link-dc-sent" : "messages.link-dc-sent";
            save = plugin.getDb().saveMailToMany(senderId, pending.receivers(), pending.message(), pending.attachments(), at);
            plugin.getDb().addLog(senderId, scheduled ? "schedule" : "broadcast", -1,
                    pending.target().name().toLowerCase(java.util.Locale.ROOT) + " (" + pending.receivers().size() + "): " + pending.message());
            onSent = () -> {
                if (scheduled) {
                    sentFeedback(senderId, scheduledText(at));
                    return;
                }
                plugin.notifyOnlineReceivers(pending.receivers());
                sentFeedback(senderId, plugin.getFormattedMessage(sentKey).replace("%n%", String.valueOf(pending.receivers().size())));
            };
        } else {
            UUID receiver = pending.receivers().get(0);
            save = plugin.getDb().saveMail(senderId, receiver, pending.message(), pending.attachments(), at);
            if (scheduled) {
                plugin.getDb().addLog(senderId, "schedule", -1, getReceiverDisplayName(receiver) + ": " + pending.message());
            }
            onSent = () -> {
                if (scheduled) {
                    sentFeedback(senderId, scheduledText(at));
                    return;
                }
                plugin.notifyOnlineReceivers(List.of(receiver));
                sentFeedback(senderId, plugin.getFormattedMessage("messages.mail-sent"));
            };
        }
        save.whenComplete((ok, err) -> {
            if (!plugin.isEnabled()) {
                if (err != null) {
                    // 停用中不能再排程：附件暫存成檔案，費用嘗試直接退回
                    Recovery.save(plugin, senderId, pending.attachments());
                    if (paid > 0 && !VaultHook.deposit(Bukkit.getOfflinePlayer(senderId), paid)) {
                        plugin.getLogger().warning(Msg.t("text.status.refund-lost", "uuid", senderId, "amount", paid));
                    }
                }
                return;
            }
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (err == null) {
                    onSent.run();
                    return;
                }
                if (paid > 0 && !VaultHook.deposit(Bukkit.getOfflinePlayer(senderId), paid)) {
                    plugin.getLogger().warning(Msg.t("text.status.refund-lost", "uuid", senderId, "amount", paid));
                }
                Player p = Bukkit.getPlayer(senderId);
                if (p != null) {
                    returnPendingMailAttachments(p, pending.attachments());
                    p.sendMessage(color(Msg.t("text.mail.send-failed")));
                    playSound(p, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                    p.closeInventory();
                } else {
                    Recovery.save(plugin, senderId, pending.attachments());
                }
            });
        });
    }

    private String scheduledText(long at) {
        return Msg.t("text.schedule.scheduled", "time", formatTime(at));
    }

    /** 存成草稿；失敗或超過上限時把物品還給玩家。 */
    private void saveDraft(Player player, PendingMail pending) {
        UUID owner = player.getUniqueId();
        int max = Math.max(1, plugin.getConfig().getInt("drafts.max-per-player", 10));
        List<ItemStack> items = pending.attachments();
        plugin.getDb().saveDraft(owner, pending.target().name(), pending.receivers(), pending.message(), items, pending.deliverAt(), max)
                .whenComplete((ok, err) -> {
                    boolean saved = err == null && Boolean.TRUE.equals(ok);
                    if (!plugin.isEnabled()) {
                        if (!saved) Recovery.save(plugin, owner, items);
                        return;
                    }
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        Player p = Bukkit.getPlayer(owner);
                        if (saved) {
                            if (p != null) p.sendMessage(color(Msg.t("text.drafts.saved")));
                            return;
                        }
                        if (p == null) {
                            Recovery.save(plugin, owner, items);
                            return;
                        }
                        returnPendingMailAttachments(p, items);
                        p.sendMessage(color(Msg.t(err == null ? "text.drafts.full" : "text.drafts.save-failed", "max", max)));
                        playSound(p, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
                    });
                });
    }

    private void sentFeedback(UUID senderId, String message) {
        Player p = Bukkit.getPlayer(senderId);
        if (p == null) {
            return;
        }
        p.sendMessage(message);
        playSuccessSound(p);
        p.closeInventory();
    }

    public void openAdminOriginalAttachments(Player player, int id) {
        plugin.getDb().getMail(id).thenAccept(mail -> {
            if (mail == null) {
                Bukkit.getScheduler().runTask(plugin, () -> adminMailGone(player, id));
                return;
            }
            {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!player.isOnline()) return;
                    Inventory inv = CmailHolder.createInventory(54, color(Msg.t("text.mail.open-admin-original-attachments.m1", "id", id)), "original-preview", id);
                    
                    ItemStack bg = createItem(Material.BLACK_STAINED_GLASS_PANE, " ");
                    for (int i = 0; i < 9; i++) {
                        inv.setItem(i, bg);
                    }
                    
                    inv.setItem(4, createItem(Material.BOOK, Msg.t("text.mail.open-admin-original-attachments.m2"), Msg.t("text.mail.open-admin-original-attachments.m3"), Msg.t("text.mail.open-admin-original-attachments.m4")));
                    inv.setItem(8, createItem(Material.ARROW, Msg.t("text.mail.open-admin-original-attachments.m5")));
                    
                    List<ItemStack> orig = mail.originalAttachments();
                    for (int i = 0; i < Math.min(orig.size(), 27); i++) {
                        inv.setItem(9 + i, orig.get(i));
                    }
                    
                    for (int i = 36; i < 54; i++) {
                        inv.setItem(i, bg);
                    }
                    
                    openRefreshing(player, inv);
                    playSound(player, "sounds.open-gui", "UI_TOAST_IN");
                });
            }
        });
    }

    /** 郵件已不存在（領完被清掉、被退回或別的管理員刪了）：提示後回到總表。 */
    private void adminMailGone(Player player, int id) {
        if (!player.isOnline()) return;
        adminEditing.remove(id, player.getUniqueId());
        adminSafetyLock.remove(player.getUniqueId());
        player.sendMessage(color(Msg.t("text.mail.mail-gone", "id", id)));
        playSound(player, "sounds.error", "BLOCK_NOTE_BLOCK_BASS");
        openAdminMainMenu(player, adminPages.getOrDefault(player.getUniqueId(), 0));
    }

    /** 介面裡代表一封郵件的物品：郵件 ID 存在 PDC（點擊時讀它，不解析顯示文字）。 */
    ItemStack withMailId(ItemStack item, int id) {
        item.editMeta(meta -> meta.getPersistentDataContainer().set(mailIdKey(), org.bukkit.persistence.PersistentDataType.INTEGER, id));
        return item;
    }

    int mailIdOf(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return -1;
        Integer id = item.getItemMeta().getPersistentDataContainer().get(mailIdKey(), org.bukkit.persistence.PersistentDataType.INTEGER);
        return id == null ? -1 : id;
    }

    private org.bukkit.NamespacedKey mailIdKey() {
        return new org.bukkit.NamespacedKey(plugin, "mail_id");
    }

    ItemStack createItem(Material m, String name, String... lore) {
        ItemStack s = new ItemStack(m);
        ItemMeta meta = s.getItemMeta();
        if (meta != null) {
            meta.displayName(color(name));
            if (lore.length > 0) {
                List<Component> l = new ArrayList<>();
                for (String line : lore) l.add(color(line));
                meta.lore(l);
            }
            s.setItemMeta(meta);
        }
        return s;
    }

    Component color(String s) { return LegacyComponentSerializer.legacySection().deserialize(Msg.colorize(s)); }
}




