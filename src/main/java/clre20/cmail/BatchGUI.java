package clre20.cmail;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 管理員後台的群發群組：同一次群發的郵件合併成一包，可以一起改內容、覆蓋附件、刪除。
 * <ul>
 *   <li>群組列表：每封郵件一格，點擊進入原本的單封預覽與編輯；被退回的郵件留在群組裡並標示「已退回」。</li>
 *   <li>覆蓋附件：「全部覆蓋」（領過的人可以再領）或「只覆蓋沒動作的」（附件沒被領過、沒被退回）。</li>
 *   <li>刪除：「全部刪除」（沒領的附件一起消失）或「只刪已領完的」。</li>
 * </ul>
 * 介面一律用 {@link CmailHolder}；目前看的群組記在每位管理員自己的狀態裡，不從標題解析。只吃左鍵。
 */
public final class BatchGUI implements Listener {

    static final String PERMISSION = "cmail.admin";

    private static final String TITLE_LIST = "&5群發群組";
    private static final String TITLE_ATTACH = "&5群組附件覆蓋";
    private static final String TITLE_DELETE = "&4群組刪除確認";

    private enum Screen { LIST, ATTACH, DELETE }

    /** 管理員目前開著的群組畫面。 */
    private record View(Screen screen, String batchId, int page, Inventory inventory) {
    }

    private final Cmail plugin;
    private final MailGUI gui;
    private final Map<UUID, View> views = new ConcurrentHashMap<>();
    /** 開著「覆蓋附件」的管理員（另外記，切換畫面時關閉事件才找得到要退還的物品）。 */
    private final Map<UUID, View> attaching = new ConcurrentHashMap<>();
    /** 等待在聊天室輸入新內容的管理員 → 群組編號。 */
    private final Map<UUID, String> chatEdit = new ConcurrentHashMap<>();

    public BatchGUI(Cmail plugin, MailGUI gui) {
        this.plugin = plugin;
        this.gui = gui;
    }

    // ---------- 開啟 ----------

    /** 群組列表（每頁 45 封）。 */
    public void openList(Player player, String batchId, int page) {
        plugin.getDb().getBatchMails(batchId).thenAccept(mails -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) return;
            if (mails.isEmpty()) {
                player.sendMessage(gui.color("&c[Cmail] 這個群組已經沒有郵件了。"));
                gui.openAdminMainMenu(player, 0);
                return;
            }
            int pages = (mails.size() + 44) / 45;
            int p = Math.max(0, Math.min(page, pages - 1));
            Inventory inv = CmailHolder.createInventory(54, gui.color(TITLE_LIST + " &8(" + mails.size() + " 封)"));
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy/MM/dd HH:mm:ss");
            int claimed = 0;
            int returned = 0;
            int unclaimed = 0;
            for (MailData m : mails) {
                if (m.returned()) returned++;
                if (count(m.attachments()) == 0 && count(m.originalAttachments()) > 0) claimed++;
                if (count(m.attachments()) > 0) unclaimed++;
            }
            for (int i = p * 45; i < Math.min(mails.size(), (p + 1) * 45); i++) {
                MailData m = mails.get(i);
                long now = count(m.attachments());
                long orig = count(m.originalAttachments());
                inv.addItem(gui.createItem(m.returned() ? Material.WRITABLE_BOOK : Material.WRITTEN_BOOK,
                        "&f郵件 ID: " + m.id(),
                        "&7收件者: &e" + gui.getReceiverDisplayName(m.receiver()),
                        "&7附件: &b" + now + " &7/ " + orig + (now < orig ? " &8(已領取部分)" : ""),
                        "&7狀態: " + (m.returned() ? "&c已退回" : m.isRead() ? "&8已讀" : "&a未讀"),
                        "&7時間: &7" + sdf.format(new Date(m.timestamp())),
                        "",
                        "&e左鍵進入預覽與編輯"));
            }
            ItemStack bg = gui.createItem(Material.BLACK_STAINED_GLASS_PANE, " ");
            for (int i = 45; i < 54; i++) inv.setItem(i, bg);
            MailData first = mails.get(0);
            if (p > 0) inv.setItem(45, gui.createItem(Material.ARROW, "&e上一頁"));
            inv.setItem(46, gui.createItem(Material.WRITABLE_BOOK, "&e修改全部內容",
                    "&7目前內容: &f" + first.message(), "&7在聊天室輸入新的內容，整個群組一起修改", "&e左鍵開始輸入"));
            inv.setItem(47, gui.createItem(Material.CHEST, "&b覆蓋附件",
                    "&7放入新的附件，選擇覆蓋全部或只覆蓋沒動作的", "&e左鍵開啟"));
            inv.setItem(48, gui.createItem(Material.TNT, "&c刪除群組",
                    "&7可選擇全部刪除或只刪已領完的", "&e左鍵開啟"));
            inv.setItem(49, gui.createItem(Material.PAPER, "&f群組資訊",
                    "&7寄件者: &e" + gui.getSenderDisplayName(first.sender()),
                    "&7郵件數: &f" + mails.size(),
                    "&7已領完附件: &a" + claimed + " &7還有附件: &e" + unclaimed,
                    "&7已退回: &c" + returned,
                    "&7第 " + (p + 1) + " / " + pages + " 頁"));
            inv.setItem(50, gui.createItem(Material.OAK_DOOR, "&7返回郵件總表"));
            if (p < pages - 1) inv.setItem(53, gui.createItem(Material.ARROW, "&e下一頁"));
            show(player, new View(Screen.LIST, batchId, p, inv));
        }));
    }

    private void openAttach(Player player, String batchId) {
        Inventory inv = CmailHolder.createInventory(54, gui.color(TITLE_ATTACH));
        ItemStack bg = gui.createItem(Material.BLACK_STAINED_GLASS_PANE, " ");
        for (int i = 27; i < 54; i++) inv.setItem(i, bg);
        inv.setItem(31, gui.createItem(Material.BOOK, "&f說明",
                "&7把新的附件放進上面 3 排",
                "&7每一封郵件都會換成這些附件（各一份）",
                "&7關閉介面不會套用，放入的物品會還給你"));
        inv.setItem(47, gui.createItem(Material.LIME_STAINED_GLASS_PANE, "&a覆蓋全部",
                "&7群組裡每一封都換成新附件", "&c已經領過的人可以再領一次", "&e左鍵套用"));
        inv.setItem(49, gui.createItem(Material.YELLOW_STAINED_GLASS_PANE, "&e只覆蓋沒動作的",
                "&7只改附件沒被領過、沒被退回的郵件", "&7已經領過的不受影響", "&e左鍵套用"));
        inv.setItem(51, gui.createItem(Material.RED_STAINED_GLASS_PANE, "&c取消", "&7返回群組，放入的物品會還給你"));
        View v = new View(Screen.ATTACH, batchId, 0, inv);
        attaching.put(player.getUniqueId(), v);
        show(player, v);
    }

    private void openDelete(Player player, String batchId) {
        plugin.getDb().getBatchMails(batchId).thenAccept(mails -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) return;
            int unclaimed = 0;
            for (MailData m : mails) {
                if (count(m.attachments()) > 0) unclaimed++;
            }
            int done = mails.size() - unclaimed;
            Inventory inv = CmailHolder.createInventory(27, gui.color(TITLE_DELETE));
            ItemStack bg = gui.createItem(Material.BLACK_STAINED_GLASS_PANE, " ");
            for (int i = 0; i < 27; i++) inv.setItem(i, bg);
            inv.setItem(11, gui.createItem(Material.RED_STAINED_GLASS_PANE, "&4全部刪除（" + mails.size() + " 封）",
                    "&7其中 &e" + unclaimed + " &7封還有附件沒領，會一起消失", "&c刪除後無法復原", "&e左鍵確認"));
            inv.setItem(13, gui.createItem(Material.ORANGE_STAINED_GLASS_PANE, "&6只刪已領完的（" + done + " 封）",
                    "&7還有附件沒領的郵件會留在群組裡", "&e左鍵確認"));
            inv.setItem(15, gui.createItem(Material.GREEN_STAINED_GLASS_PANE, "&a取消", "&7返回群組"));
            show(player, new View(Screen.DELETE, batchId, 0, inv));
        }));
    }

    private void show(Player player, View view) {
        // 先記下新畫面再開啟：開啟時舊畫面的關閉事件會看到新狀態，不會誤退物品
        views.put(player.getUniqueId(), view);
        player.openInventory(view.inventory());
    }

    private static long count(List<ItemStack> items) {
        return items.stream().filter(i -> i != null && i.getType() != Material.AIR).count();
    }

    // ---------- 事件 ----------

    private View viewOf(Player player, Inventory top) {
        View v = views.get(player.getUniqueId());
        return v != null && v.inventory() == top ? v : null;
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof CmailHolder)) return;
        if (!(event.getWhoClicked() instanceof Player player)) return;
        View v = viewOf(player, event.getView().getTopInventory());
        if (v == null) return;
        if (!player.hasPermission(PERMISSION)) {
            event.setCancelled(true);
            player.closeInventory();
            return;
        }
        int slot = event.getRawSlot();
        boolean top = event.getClickedInventory() == v.inventory();
        if (v.screen() == Screen.ATTACH) {
            // 上面 3 排可以自由放附件；按鈕區與雙擊收集一律取消
            if (top && slot < 27) return;
            if (!top) {
                return; // 自己的背包照常操作；Shift 只會移進上面 3 排（底下按鈕格都有物品）
            }
            event.setCancelled(true);
            if (event.getClick() != ClickType.LEFT) return;
            if (slot == 47 || slot == 49) applyAttachments(player, v, slot == 49);
            else if (slot == 51) openListLater(player, v.batchId(), 0);
            return;
        }
        event.setCancelled(true);
        if (!top || event.getClick() != ClickType.LEFT) return;
        if (v.screen() == Screen.LIST) {
            if (slot < 45) {
                ItemStack item = event.getCurrentItem();
                int id = mailId(item);
                if (id >= 0) {
                    views.remove(player.getUniqueId());
                    gui.openMailPreview(player, id);
                }
            } else if (slot == 45 && v.page() > 0) {
                openList(player, v.batchId(), v.page() - 1);
            } else if (slot == 53) {
                openList(player, v.batchId(), v.page() + 1);
            } else if (slot == 46) {
                views.remove(player.getUniqueId());
                chatEdit.put(player.getUniqueId(), v.batchId());
                player.closeInventory();
                player.sendMessage(gui.color("&e[Cmail] 請在聊天欄輸入群組的新內容（輸入 &ccancel &e取消）："));
            } else if (slot == 47) {
                openAttach(player, v.batchId());
            } else if (slot == 48) {
                openDelete(player, v.batchId());
            } else if (slot == 50) {
                views.remove(player.getUniqueId());
                gui.openAdminMainMenu(player, 0);
            }
        } else if (v.screen() == Screen.DELETE) {
            if (slot == 11 || slot == 13) {
                boolean onlyClaimed = slot == 13;
                String batchId = v.batchId();
                plugin.getDb().deleteBatch(batchId, onlyClaimed).thenAccept(n -> Bukkit.getScheduler().runTask(plugin, () -> {
                    player.sendMessage(gui.color("&a[Cmail] 已刪除群組中的 " + n + " 封郵件。"));
                    if (onlyClaimed) openList(player, batchId, 0);
                    else {
                        views.remove(player.getUniqueId());
                        gui.openAdminMainMenu(player, 0);
                    }
                }));
            } else if (slot == 15) {
                openList(player, v.batchId(), 0);
            }
        }
    }

    /** 群組列表裡郵件的 ID（名稱「郵件 ID: x」，這是本插件產生的物品）。 */
    private static int mailId(ItemStack item) {
        if (item == null || item.getItemMeta() == null || item.getItemMeta().displayName() == null) return -1;
        String name = PlainTextComponentSerializer.plainText().serialize(item.getItemMeta().displayName());
        int i = name.lastIndexOf(' ');
        try {
            return name.startsWith("郵件 ID:") ? Integer.parseInt(name.substring(i + 1).trim()) : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void applyAttachments(Player player, View v, boolean onlyUntouched) {
        List<ItemStack> items = new ArrayList<>();
        for (int i = 0; i < 27; i++) {
            ItemStack it = v.inventory().getItem(i);
            items.add(it == null || it.getType() == Material.AIR ? null : it.clone());
        }
        if (items.stream().allMatch(java.util.Objects::isNull)) {
            player.sendMessage(gui.color("&c[Cmail] 請先把新的附件放進上面 3 排。"));
            return;
        }
        // 物品交給郵件：先從介面移走，關閉時就不會退還
        for (int i = 0; i < 27; i++) v.inventory().setItem(i, null);
        attaching.remove(player.getUniqueId());
        String batchId = v.batchId();
        plugin.getDb().updateBatchAttachments(batchId, items, onlyUntouched).thenAccept(n ->
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (n == 0) {
                        // 沒有任何郵件被修改：物品還給管理員
                        giveBack(player, items);
                        player.sendMessage(gui.color("&e[Cmail] 沒有符合條件的郵件，附件已退還給你。"));
                    } else {
                        player.sendMessage(gui.color("&a[Cmail] 已覆蓋 " + n + " 封郵件的附件。"));
                    }
                    openList(player, batchId, 0);
                }));
    }

    private void openListLater(Player player, String batchId, int page) {
        Bukkit.getScheduler().runTask(plugin, () -> openList(player, batchId, page));
    }

    private static void giveBack(Player player, List<ItemStack> items) {
        for (ItemStack it : items) {
            if (it == null) continue;
            for (ItemStack rest : player.getInventory().addItem(it).values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), rest);
            }
        }
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onDrag(InventoryDragEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof CmailHolder)) return;
        if (!(event.getWhoClicked() instanceof Player player)) return;
        View v = viewOf(player, event.getView().getTopInventory());
        if (v == null) return;
        for (int raw : event.getRawSlots()) {
            if (raw < event.getView().getTopInventory().getSize() && (v.screen() != Screen.ATTACH || raw >= 27)) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof CmailHolder)) return;
        if (!(event.getPlayer() instanceof Player player)) return;
        Inventory top = event.getView().getTopInventory();
        views.remove(player.getUniqueId(), viewOf(player, top));
        View v = attaching.get(player.getUniqueId());
        if (v != null && v.inventory() == top) {
            attaching.remove(player.getUniqueId());
            List<ItemStack> left = new ArrayList<>();
            for (int i = 0; i < 27; i++) {
                ItemStack it = v.inventory().getItem(i);
                if (it != null && it.getType() != Material.AIR) left.add(it);
                v.inventory().setItem(i, null);
            }
            giveBack(player, left);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncChatEvent event) {
        if (chatEdit.isEmpty()) return;
        UUID id = event.getPlayer().getUniqueId();
        String batchId = chatEdit.remove(id);
        if (batchId == null) return;
        event.setCancelled(true);
        String message = PlainTextComponentSerializer.plainText().serialize(event.message()).trim();
        Player player = event.getPlayer();
        if (message.equalsIgnoreCase("cancel") || message.isEmpty()) {
            player.sendMessage(gui.color("&c[Cmail] 已取消修改群組內容。"));
            openListLater(player, batchId, 0);
            return;
        }
        if (message.length() > 1000) message = message.substring(0, 1000);
        plugin.getDb().updateBatchMessage(batchId, message).thenAccept(n -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) return;
            player.sendMessage(gui.color("&a[Cmail] 已修改群組中 " + n + " 封郵件的內容。"));
            openList(player, batchId, 0);
        }));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        views.remove(event.getPlayer().getUniqueId());
        chatEdit.remove(event.getPlayer().getUniqueId());
        // 開著覆蓋附件下線：關閉事件會先觸發並退還物品；保險起見再清一次
        attaching.remove(event.getPlayer().getUniqueId());
    }
}
