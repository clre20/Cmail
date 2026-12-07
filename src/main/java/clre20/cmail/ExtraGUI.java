package clre20.cmail;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.jspecify.annotations.NullMarked;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 草稿箱、封鎖名單、管理員操作日誌三個介面。
 * 全部用 {@link CmailHolder}（種類 drafts／blocklist／admin-logs），所有點擊一律取消，只吃左鍵。
 */
@NullMarked
public final class ExtraGUI implements Listener {

    private static final Set<String> TYPES = Set.of("drafts", "blocklist", "admin-logs");
    private static final int PAGE = 45;

    private final Cmail plugin;
    private final MailGUI gui;
    /** 介面頁碼（每位玩家一個，離線清掉）。 */
    private final Map<UUID, Integer> pages = new HashMap<>();
    /** 正在取回草稿的玩家：資料庫確認前不接受第二次點擊。 */
    private final Set<UUID> busy = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** /mail block、unblock 的冷卻（避免連打一直寫資料庫）。 */
    private final Map<UUID, Long> blockCooldown = new HashMap<>();

    public ExtraGUI(Cmail plugin, MailGUI gui) {
        this.plugin = plugin;
        this.gui = gui;
    }

    private org.bukkit.NamespacedKey key(String name) {
        return new org.bukkit.NamespacedKey(plugin, name);
    }

    private ItemStack tag(ItemStack item, String key, String value) {
        item.editMeta(meta -> meta.getPersistentDataContainer().set(key(key), PersistentDataType.STRING, value));
        return item;
    }

    private static String tagOf(ItemStack item, org.bukkit.NamespacedKey key) {
        if (item == null || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING);
    }

    private void footer(Inventory inv, int page, boolean hasNext) {
        ItemStack bg = gui.createItem(Material.BLACK_STAINED_GLASS_PANE, " ");
        for (int i = PAGE; i < 54; i++) inv.setItem(i, bg);
        if (page > 0) inv.setItem(45, gui.createItem(Material.ARROW, Msg.t("text.extra.prev")));
        inv.setItem(49, gui.createItem(Material.PAPER, Msg.t("text.extra.page", "page", page + 1)));
        inv.setItem(50, gui.createItem(Material.OAK_DOOR, Msg.t("text.extra.back")));
        if (hasNext) inv.setItem(53, gui.createItem(Material.ARROW, Msg.t("text.extra.next")));
    }

    // ---------- 草稿箱 ----------

    public void openDrafts(Player player, int page) {
        UUID id = player.getUniqueId();
        plugin.getDb().getDrafts(id).thenAccept(drafts -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) return;
            int p = Math.max(0, Math.min(page, Math.max(0, (drafts.size() - 1) / PAGE)));
            pages.put(id, p);
            Inventory inv = CmailHolder.createInventory(54, gui.color(Msg.t("text.drafts.title", "count", drafts.size(),
                    "max", plugin.getConfig().getInt("drafts.max-per-player", 10))), "drafts", -1);
            for (int i = p * PAGE; i < Math.min(drafts.size(), (p + 1) * PAGE); i++) {
                DatabaseManager.Draft d = drafts.get(i);
                long count = d.items().stream().filter(it -> it != null && it.getType() != Material.AIR).count();
                List<String> lore = new ArrayList<>();
                lore.add(Msg.t("text.drafts.target", "target", targetName(d)));
                lore.add(Msg.t("text.drafts.message", "message", d.message()));
                lore.add(Msg.t("text.drafts.items", "count", count));
                if (d.deliverAt() > System.currentTimeMillis()) {
                    lore.add(Msg.t("text.drafts.deliver-at", "time", MailGUI.formatTime(d.deliverAt())));
                }
                lore.add(Msg.t("text.drafts.created", "time", MailGUI.formatTime(d.created())));
                lore.add("");
                lore.add(Msg.t("text.drafts.click"));
                inv.setItem(i - p * PAGE, tag(gui.createItem(Material.WRITABLE_BOOK, Msg.t("text.drafts.name", "id", d.id()),
                        lore.toArray(new String[0])), "draft", String.valueOf(d.id())));
            }
            if (drafts.isEmpty()) {
                inv.setItem(22, gui.createItem(Material.BARRIER, Msg.t("text.drafts.empty")));
            }
            footer(inv, p, (p + 1) * PAGE < drafts.size());
            player.openInventory(inv);
        }));
    }

    private String targetName(DatabaseManager.Draft d) {
        MailGUI.SendTarget t = parseTarget(d.target());
        return switch (t) {
            case PLAYER -> d.receivers().isEmpty() ? "?" : gui.getReceiverDisplayName(d.receivers().get(0));
            case ALL -> Msg.t("text.drafts.target-all");
            case LINK_DC, ONLINE_LINK_DC -> Msg.t("text.drafts.target-many", "count", d.receivers().size());
        };
    }

    private static MailGUI.SendTarget parseTarget(String s) {
        try {
            return MailGUI.SendTarget.valueOf(s);
        } catch (Exception e) {
            return MailGUI.SendTarget.PLAYER;
        }
    }

    private void restoreDraft(Player player, int draftId) {
        UUID id = player.getUniqueId();
        if (!busy.add(id)) return;
        plugin.getDb().takeDraft(draftId, id).whenComplete((d, err) -> {
            if (!plugin.isEnabled()) {
                busy.remove(id);
                if (d != null) Recovery.save(plugin, id, d.items());
                return;
            }
            Bukkit.getScheduler().runTask(plugin, () -> {
                busy.remove(id);
                Player p = Bukkit.getPlayer(id);
                if (d == null) {
                    if (p != null) {
                        p.sendMessage(gui.color(Msg.t("text.drafts.gone")));
                        openDrafts(p, pages.getOrDefault(id, 0));
                    }
                    return;
                }
                MailGUI.SendTarget target = parseTarget(d.target());
                boolean needsAdmin = target != MailGUI.SendTarget.PLAYER;
                boolean needsSchedule = d.deliverAt() > System.currentTimeMillis();
                if (p == null || (needsAdmin && !p.hasPermission("cmail.admin"))
                        || (needsSchedule && !p.hasPermission("cmail.schedule"))
                        || (target == MailGUI.SendTarget.PLAYER && d.receivers().isEmpty())) {
                    // 取不回寄信介面：物品放回一封寄給自己的郵件，不會消失
                    plugin.getDb().saveMail(id, id, Msg.t("text.drafts.returned-mail"), d.items()).exceptionally(e -> {
                        Recovery.save(plugin, id, d.items());
                        return null;
                    });
                    if (p != null) p.sendMessage(gui.color(Msg.t("text.drafts.no-permission")));
                    return;
                }
                gui.openSendGUI(p, target, d.receivers(), d.message(), d.deliverAt(), d.items());
            });
        });
    }

    // ---------- 封鎖名單 ----------

    public void openBlockList(Player player) {
        UUID id = player.getUniqueId();
        plugin.getDb().getBlocks(id).thenAccept(list -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) return;
            Inventory inv = CmailHolder.createInventory(54, gui.color(Msg.t("text.block.title", "count", list.size())), "blocklist", -1);
            for (int i = 0; i < Math.min(PAGE, list.size()); i++) {
                UUID blocked = list.get(i);
                ItemStack head = gui.createItem(Material.PLAYER_HEAD, Msg.t("text.block.entry", "player", gui.getReceiverDisplayName(blocked)),
                        Msg.t("text.block.click"));
                head.editMeta(meta -> {
                    if (meta instanceof SkullMeta skull) skull.setOwningPlayer(Bukkit.getOfflinePlayer(blocked));
                });
                inv.setItem(i, tag(head, "blocked", blocked.toString()));
            }
            if (list.isEmpty()) {
                inv.setItem(22, gui.createItem(Material.LIME_DYE, Msg.t("text.block.empty"), Msg.t("text.block.usage")));
            }
            footer(inv, 0, false);
            player.openInventory(inv);
        }));
    }

    /** /cmail block 與 unblock。 */
    public void block(Player player, String name, boolean add) {
        long now = System.currentTimeMillis();
        Long until = blockCooldown.get(player.getUniqueId());
        if (until != null && now < until) {
            player.sendMessage(gui.color(Msg.t("text.block.cooldown")));
            return;
        }
        blockCooldown.put(player.getUniqueId(), now + 1000L);
        if (name.length() > 16) {
            player.sendMessage(plugin.getFormattedMessage("messages.player-not-found").replace("%player%", name.substring(0, 16)));
            return;
        }
        OfflinePlayer target = Bukkit.getOfflinePlayerIfCached(name);
        if (target == null || (!target.hasPlayedBefore() && !target.isOnline())) {
            player.sendMessage(plugin.getFormattedMessage("messages.player-not-found").replace("%player%", name));
            return;
        }
        UUID owner = player.getUniqueId();
        UUID other = target.getUniqueId();
        if (other.equals(owner)) {
            player.sendMessage(gui.color(Msg.t("text.block.self")));
            return;
        }
        String display = target.getName() == null ? name : target.getName();
        if (add) {
            int max = Math.max(1, plugin.getConfig().getInt("block-list.max-entries", 100));
            plugin.getDb().addBlock(owner, other, max).thenAccept(r -> Bukkit.getScheduler().runTask(plugin, () -> {
                Player p = Bukkit.getPlayer(owner);
                if (p == null) return;
                p.sendMessage(gui.color(Msg.t(r > 0 ? "text.block.added" : r == 0 ? "text.block.already" : "text.block.full",
                        "player", display, "max", max)));
            }));
        } else {
            plugin.getDb().removeBlock(owner, other).thenAccept(ok -> Bukkit.getScheduler().runTask(plugin, () -> {
                Player p = Bukkit.getPlayer(owner);
                if (p == null) return;
                p.sendMessage(gui.color(Msg.t(ok ? "text.block.removed" : "text.block.not-blocked", "player", display)));
            }));
        }
    }

    // ---------- 管理員操作日誌 ----------

    public void openLogs(Player player, int page) {
        if (!player.hasPermission("cmail.admin")) return;
        int p = Math.max(0, page);
        plugin.getDb().getLogs(p * PAGE, PAGE + 1).thenAccept(logs -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) return;
            pages.put(player.getUniqueId(), p);
            Inventory inv = CmailHolder.createInventory(54, gui.color(Msg.t("text.logs.title")), "admin-logs", -1);
            for (int i = 0; i < Math.min(PAGE, logs.size()); i++) {
                DatabaseManager.LogEntry e = logs.get(i);
                String action = Msg.t("text.logs.actions." + e.action());
                List<String> lore = new ArrayList<>();
                lore.add(Msg.t("text.logs.actor", "actor", gui.getSenderDisplayName(e.actor())));
                if (e.mailId() >= 0) lore.add(Msg.t("text.logs.mail", "id", e.mailId()));
                if (e.detail() != null && !e.detail().isEmpty()) {
                    String d = e.detail().length() > 60 ? e.detail().substring(0, 60) + "…" : e.detail();
                    lore.add(Msg.t("text.logs.detail", "detail", d));
                }
                lore.add(Msg.t("text.logs.time", "time", MailGUI.formatTime(e.at())));
                inv.setItem(i, gui.createItem(Material.PAPER, Msg.t("text.logs.name", "action", action, "id", e.id()), lore.toArray(new String[0])));
            }
            if (logs.isEmpty()) {
                inv.setItem(22, gui.createItem(Material.BARRIER, Msg.t("text.logs.empty")));
            }
            footer(inv, p, logs.size() > PAGE);
            player.openInventory(inv);
        }));
    }

    // ---------- 事件 ----------

    @EventHandler(priority = EventPriority.LOW)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof CmailHolder holder)) return;
        if (!TYPES.contains(holder.type())) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (event.getClick() != ClickType.LEFT || event.getClickedInventory() != event.getView().getTopInventory()) return;
        int slot = event.getRawSlot();
        UUID id = player.getUniqueId();
        int page = pages.getOrDefault(id, 0);
        String type = holder.type();

        if ("admin-logs".equals(type) && !player.hasPermission("cmail.admin")) {
            player.closeInventory();
            return;
        }
        if (slot == 50) {
            if ("admin-logs".equals(type)) gui.openAdminMainMenu(player, 0);
            else gui.openMainMenu(player);
            return;
        }
        if (slot == 45 && page > 0) {
            if ("drafts".equals(type)) openDrafts(player, page - 1);
            else if ("admin-logs".equals(type)) openLogs(player, page - 1);
            return;
        }
        if (slot == 53 && event.getCurrentItem() != null && event.getCurrentItem().getType() == Material.ARROW) {
            if ("drafts".equals(type)) openDrafts(player, page + 1);
            else if ("admin-logs".equals(type)) openLogs(player, page + 1);
            return;
        }
        if (slot >= PAGE) return;
        ItemStack item = event.getCurrentItem();
        if ("drafts".equals(type)) {
            String d = tagOf(item, key("draft"));
            if (d == null) return;
            try {
                restoreDraft(player, Integer.parseInt(d));
            } catch (NumberFormatException ignored) {
            }
        } else if ("blocklist".equals(type)) {
            String b = tagOf(item, key("blocked"));
            if (b == null) return;
            UUID other;
            try {
                other = UUID.fromString(b);
            } catch (IllegalArgumentException e) {
                return;
            }
            plugin.getDb().removeBlock(id, other).thenAccept(ok -> Bukkit.getScheduler().runTask(plugin, () -> {
                Player p = Bukkit.getPlayer(id);
                if (p == null) return;
                if (ok) p.sendMessage(gui.color(Msg.t("text.block.removed", "player", gui.getReceiverDisplayName(other))));
                openBlockList(p);
            }));
        }
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof CmailHolder holder && TYPES.contains(holder.type())) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        pages.remove(event.getPlayer().getUniqueId());
        blockCooldown.remove(event.getPlayer().getUniqueId());
    }
}
