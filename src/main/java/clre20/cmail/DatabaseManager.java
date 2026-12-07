package clre20.cmail;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;
import org.yaml.snakeyaml.external.biz.base64Coder.Base64Coder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public class DatabaseManager {
    private SqlStore sql;
    private final Cmail plugin; // 這裡改為 Cmail

    public DatabaseManager(Cmail plugin) { // 這裡改為 Cmail
        this.plugin = plugin;
        init();
    }

    /** 搬移順序。 */
    static final List<String> TABLES = List.of("mails", "mail_batches", "mail_drafts", "mail_blocks", "mail_logs");

    /**
     * 開啟資料庫（config.yml 的 database：sqlite 預設，或 mysql）。
     * 換資料庫類型時會先升級舊資料庫，再把郵件搬到新的資料庫。
     */
    private void init() {
        try {
            if (!plugin.getDataFolder().exists()) plugin.getDataFolder().mkdirs();
            SqlStore.Settings settings = SqlStore.Settings.load(plugin,
                    plugin.getConfig().getConfigurationSection("database"), "mails.db", "cmail_");
            SqlStore.setText((key, vars) -> Msg.t("text.database." + key, vars));
            sql = SqlStore.openAndMigrate(plugin, settings, TABLES, DatabaseManager::schema);
            plugin.getLogger().info(Msg.t("text.database.init.m1", "key", settings.type().key(), "describe", settings.describe()));
        } catch (SQLException e) {
            plugin.getLogger().severe(Msg.t("text.database.init.m2", "message", e.getMessage()));
            e.printStackTrace();
        }
    }

    /** 建立與升級資料表（可重複執行）。 */
    private static void schema(SqlStore db) throws SQLException {
        db.execute("CREATE TABLE IF NOT EXISTS mails ("
                + "id {id}, sender {key}, receiver {key}, message {text}, items {text}, "
                + "original_items {text}, `timestamp` {int}, is_read {int} DEFAULT 0)");
        db.addColumn("mails", "original_items", "{text}");
        // 6.6.0：群發郵件的群組編號、是否被退回
        db.addColumn("mails", "batch_id", "{key}");
        db.addColumn("mails", "returned", "{int} NOT NULL DEFAULT 0");
        db.createIndex("mails_receiver", "mails", "receiver", false);
        db.createIndex("mails_batch", "mails", "batch_id", false);
        // 6.8.0：群發郵件的附件只存一份；收件人的 items／original_items 是 NULL 時代表「跟群組一樣、還沒動過」
        db.execute("CREATE TABLE IF NOT EXISTS mail_batches (batch_id {key} NOT NULL, items {text})");
        db.createIndex("mail_batches_id", "mail_batches", "batch_id", true);
        // 6.9.0：定時寄送（timestamp 在未來 = 排程中）、草稿、封鎖名單、管理員操作日誌
        db.addColumn("mails", "scheduled", "{int} NOT NULL DEFAULT 0");
        db.createIndex("mails_time", "mails", "`timestamp`", false);
        db.execute("CREATE TABLE IF NOT EXISTS mail_drafts (id {id}, owner {key} NOT NULL, target {key}, receivers {text}, "
                + "message {text}, items {text}, deliver_at {int} NOT NULL DEFAULT 0, created {int} NOT NULL DEFAULT 0)");
        db.createIndex("mail_drafts_owner", "mail_drafts", "owner", false);
        db.execute("CREATE TABLE IF NOT EXISTS mail_blocks (owner {key} NOT NULL, blocked {key} NOT NULL)");
        db.createIndex("mail_blocks_pair", "mail_blocks", "owner, blocked", true);
        db.execute("CREATE TABLE IF NOT EXISTS mail_logs (id {id}, actor {key}, action {key}, mail_id {int}, detail {text}, at {int} NOT NULL DEFAULT 0)");
        db.createIndex("mail_logs_at", "mail_logs", "at", false);
    }

    /** 群組共用的附件（序列化字串）；同一次查詢內用 cache 避免重複讀取。 */
    private String batchItems(String batchId, Map<String, String> cache) throws SQLException {
        if (batchId == null) return null;
        if (cache.containsKey(batchId)) return cache.get(batchId);
        String data = null;
        try (PreparedStatement ps = conn().prepareStatement("SELECT items FROM mail_batches WHERE batch_id = ?")) {
            ps.setString(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) data = rs.getString(1);
            }
        }
        cache.put(batchId, data);
        return data;
    }

    /** 這封郵件現在的附件（沒動過時用群組共用的那份）。 */
    private String rowItems(ResultSet rs, Map<String, String> cache) throws SQLException {
        String items = rs.getString("items");
        return items != null ? items : batchItems(rs.getString("batch_id"), cache);
    }

    /** 這封郵件寄出時的附件。 */
    private String rowOriginal(ResultSet rs, Map<String, String> cache) throws SQLException {
        String orig = rs.getString("original_items");
        return orig != null ? orig : rowItemsOrBatch(rs, cache);
    }

    private String rowItemsOrBatch(ResultSet rs, Map<String, String> cache) throws SQLException {
        String batch = batchItems(rs.getString("batch_id"), cache);
        return batch != null ? batch : rs.getString("items");
    }

    /** 刪掉已經沒有郵件的群組附件。 */
    private void dropOrphanBatches() {
        try (PreparedStatement ps = conn().prepareStatement(
                "DELETE FROM mail_batches WHERE batch_id NOT IN (SELECT DISTINCT batch_id FROM mails WHERE batch_id IS NOT NULL)")) {
            ps.executeUpdate();
        } catch (SQLException e) {
            plugin.getLogger().warning(Msg.t("text.database.orphan-cleanup-failed", "reason", e.getMessage()));
        }
    }

    /** 寫入這封郵件自己的附件前，先把「寄出時的附件」固定下來（之後改群組附件不會影響它）。 */
    private static final String PIN_ORIGINAL =
            "original_items = COALESCE(original_items, (SELECT b.items FROM mail_batches b WHERE b.batch_id = mails.batch_id), items)";

    /** 目前的連線（MySQL 斷線時自動重連；只在 synchronized 區塊內使用）。 */
    private Connection conn() throws SQLException {
        if (sql == null) throw new SQLException(Msg.t("text.database.conn.m1"));
        return sql.connection();
    }

    /** 關閉連線（等進行中的資料庫工作結束）。 */
    public synchronized void close() {
        if (sql != null) {
            sql.close();
            plugin.getLogger().info(Msg.t("text.database.close.m1"));
        }
    }

    /** 立即寫入一封信（插件停用中、不能再排程時用）。失敗時拋出例外。 */
    public synchronized void saveMailNow(UUID sender, UUID receiver, String msg, List<ItemStack> items) throws Exception {
        String sql = "INSERT INTO mails (sender, receiver, message, items, original_items, `timestamp`) VALUES (?,?,?,?,?,?)";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            String serialized = serializeItems(items);
            ps.setString(1, sender.toString());
            ps.setString(2, receiver.toString());
            ps.setString(3, msg);
            ps.setString(4, serialized);
            ps.setString(5, serialized);
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        }
    }

    public CompletableFuture<Void> saveMail(UUID sender, UUID receiver, String msg, List<ItemStack> items) {
        return saveMail(sender, receiver, msg, items, 0L);
    }

    /** @param deliverAt 送達時間（毫秒）；0 或已過去 = 立即 */
    public CompletableFuture<Void> saveMail(UUID sender, UUID receiver, String msg, List<ItemStack> items, long deliverAt) {
        return CompletableFuture.runAsync(() -> {
            synchronized (this) {
                String sql = "INSERT INTO mails (sender, receiver, message, items, original_items, `timestamp`, scheduled) VALUES (?,?,?,?,?,?,?)";
                try (PreparedStatement ps = conn().prepareStatement(sql)) {
                    ps.setInt(7, deliverAt > System.currentTimeMillis() ? 1 : 0);
                    ps.setString(1, sender.toString());
                    ps.setString(2, receiver.toString());
                    ps.setString(3, msg);
                    String serialized = serializeItems(items);
                    ps.setString(4, serialized);
                    ps.setString(5, serialized);
                    ps.setLong(6, Math.max(System.currentTimeMillis(), deliverAt));
                    ps.executeUpdate();
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.save-mail.m1", "sender", sender, "receiver", receiver));
                } catch (Exception e) {
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.save-mail.m2"));
                    e.printStackTrace();
                    // 讓呼叫端知道沒寄出（退還附件與費用），並讓下次重新確認連線
                    if (this.sql != null) this.sql.markSuspect();
                    throw new java.util.concurrent.CompletionException(e);
                }
            }
        });
    }

    public CompletableFuture<List<MailData>> getMails(UUID receiver, boolean onlyUnread) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                List<MailData> list = new ArrayList<>();
                // 排程中（還沒到送達時間）的郵件收件人看不到
                String sql = onlyUnread ? "SELECT * FROM mails WHERE receiver = ? AND is_read = 0 AND `timestamp` <= ? ORDER BY `timestamp` DESC, id DESC"
                        : "SELECT * FROM mails WHERE receiver = ? AND `timestamp` <= ? ORDER BY `timestamp` DESC, id DESC";
                try (PreparedStatement ps = conn().prepareStatement(sql)) {
                    ps.setString(1, receiver.toString());
                    ps.setLong(2, System.currentTimeMillis());
                    Map<String, String> cache = new HashMap<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            List<ItemStack> origItems = deserializeItems(rowOriginal(rs, cache));
                            list.add(new MailData(rs.getInt("id"), UUID.fromString(rs.getString("sender")),
                                    receiver, rs.getString("message"), deserializeItems(rowItems(rs, cache)),
                                    origItems, rs.getLong("timestamp"), rs.getInt("is_read") == 1,
                                    rs.getString("batch_id"), rs.getInt("returned") == 1));
                        }
                    }
                } catch (Exception e) { 
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.get-mails.m1", "receiver", receiver));
                    e.printStackTrace(); 
                }
                return list;
            }
        });
    }

    public void markAsRead(int id) {
        CompletableFuture.runAsync(() -> {
            synchronized (this) {
                try (PreparedStatement ps = conn().prepareStatement("UPDATE mails SET is_read = 1 WHERE id = ?")) {
                    ps.setInt(1, id);
                    ps.executeUpdate();
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.mark-as-read.m1", "id", id));
                } catch (SQLException e) { 
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.mark-as-read.m2", "id", id));
                    e.printStackTrace(); 
                }
            }
        });
    }

    public CompletableFuture<List<MailData>> getAllMails() {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                List<MailData> list = new ArrayList<>();
                String sql = "SELECT * FROM mails ORDER BY id DESC";
                Map<String, String> cache = new HashMap<>();
                try (PreparedStatement ps = conn().prepareStatement(sql);
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        List<ItemStack> origItems = deserializeItems(rowOriginal(rs, cache));
                        list.add(new MailData(rs.getInt("id"), UUID.fromString(rs.getString("sender")),
                                UUID.fromString(rs.getString("receiver")), rs.getString("message"),
                                deserializeItems(rowItems(rs, cache)), origItems, rs.getLong("timestamp"),
                                rs.getInt("is_read") == 1, rs.getString("batch_id"), rs.getInt("returned") == 1));
                    }
                } catch (Exception e) { 
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.get-all-mails.m1"));
                    e.printStackTrace(); 
                }
                return list;
            }
        });
    }

    public CompletableFuture<Void> updateMail(int id, String newMsg, List<ItemStack> newItems) {
        return CompletableFuture.runAsync(() -> {
            synchronized (this) {
                String sql = "UPDATE mails SET message = ?, " + PIN_ORIGINAL + ", items = ? WHERE id = ?";
                try (PreparedStatement ps = conn().prepareStatement(sql)) {
                    ps.setString(1, newMsg);
                    ps.setString(2, serializeItems(newItems));
                    ps.setInt(3, id);
                    ps.executeUpdate();
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.update-mail.m1", "id", id));
                } catch (Exception e) { 
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.update-mail.m2", "id", id));
                    e.printStackTrace(); 
                }
            }
        });
    }

    /** 只改附件（不讀整張表、不動內容）。 */
    public CompletableFuture<Void> updateMailItems(int id, List<ItemStack> newItems) {
        return CompletableFuture.runAsync(() -> {
            synchronized (this) {
                try (PreparedStatement ps = conn().prepareStatement("UPDATE mails SET " + PIN_ORIGINAL + ", items = ? WHERE id = ?")) {
                    ps.setString(1, serializeItems(newItems));
                    ps.setInt(2, id);
                    ps.executeUpdate();
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.update-mail.m1", "id", id));
                } catch (Exception e) {
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.update-mail.m2", "id", id));
                    e.printStackTrace();
                }
            }
        });
    }

    /** 只改內容（不碰附件，避免把剛被領走的附件寫回去）。 */
    public CompletableFuture<Void> updateMailMessage(int id, String newMsg) {
        return CompletableFuture.runAsync(() -> {
            synchronized (this) {
                try (PreparedStatement ps = conn().prepareStatement("UPDATE mails SET message = ? WHERE id = ?")) {
                    ps.setString(1, newMsg);
                    ps.setInt(2, id);
                    ps.executeUpdate();
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.update-mail.m1", "id", id));
                } catch (Exception e) {
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.update-mail.m2", "id", id));
                    e.printStackTrace();
                }
            }
        });
    }

    /**
     * 原子領取附件：在資料庫鎖內讀出、清空、寫回，回傳實際領到的物品。
     * 只有收件人本人能領；已經被領走的格子不會再給一次（連點、同時開兩個介面都不會重複）。
     *
     * @param index 附件位置（0 起算）；-1 = 全部
     */
    public CompletableFuture<List<ItemStack>> claimAttachments(int id, UUID receiver, int index) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                return claimLocked(id, receiver, index);
            }
        });
    }

    /** 一鍵領取：收件人所有郵件的附件，全部在同一個鎖內完成。 */
    public CompletableFuture<List<ItemStack>> claimAllAttachments(UUID receiver) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                List<Integer> ids = new ArrayList<>();
                try (PreparedStatement ps = conn().prepareStatement("SELECT id FROM mails WHERE receiver = ? AND `timestamp` <= ?")) {
                    ps.setString(1, receiver.toString());
                    ps.setLong(2, System.currentTimeMillis());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            ids.add(rs.getInt(1));
                        }
                    }
                } catch (SQLException e) {
                    plugin.getLogger().warning("claimAll: " + e.getMessage());
                    return List.<ItemStack>of();
                }
                List<ItemStack> all = new ArrayList<>();
                for (int id : ids) {
                    all.addAll(claimLocked(id, receiver, -1));
                }
                return all;
            }
        });
    }

    private List<ItemStack> claimLocked(int id, UUID receiver, int index) {
        List<ItemStack> taken = new ArrayList<>();
        try (PreparedStatement ps = conn().prepareStatement("SELECT items, batch_id FROM mails WHERE id = ? AND receiver = ? AND `timestamp` <= ?")) {
            ps.setInt(1, id);
            ps.setString(2, receiver.toString());
            ps.setLong(3, System.currentTimeMillis());
            List<ItemStack> items;
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return taken;
                }
                items = new ArrayList<>(deserializeItems(rowItems(rs, new HashMap<>())));
            }
            for (int i = 0; i < items.size(); i++) {
                if (index >= 0 && i != index) {
                    continue;
                }
                ItemStack item = items.get(i);
                if (item != null && item.getType() != Material.AIR) {
                    taken.add(item);
                    items.set(i, null);
                }
            }
            if (taken.isEmpty()) {
                return taken;
            }
            boolean empty = items.stream().allMatch(it -> it == null || it.getType() == Material.AIR);
            try (PreparedStatement up = conn().prepareStatement(
                    "UPDATE mails SET " + PIN_ORIGINAL + ", items = ?, is_read = CASE WHEN ? THEN 1 ELSE is_read END WHERE id = ?")) {
                up.setString(1, serializeItems(empty ? new ArrayList<>() : items));
                up.setBoolean(2, empty);
                up.setInt(3, id);
                if (up.executeUpdate() != 1) {
                    taken.clear();
                }
            }
        } catch (Exception e) {
            plugin.getLogger().warning(Msg.t("text.database.claim-failed", "id", id, "reason", e.getMessage()));
            if (this.sql != null) this.sql.markSuspect();
            taken.clear();
        }
        return taken;
    }

    public CompletableFuture<Void> deleteMail(int id) {
        return CompletableFuture.runAsync(() -> {
            synchronized (this) {
                String sql = "DELETE FROM mails WHERE id = ?";
                try (PreparedStatement ps = conn().prepareStatement(sql)) {
                    ps.setInt(1, id);
                    ps.executeUpdate();
                    dropOrphanBatches();
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.delete-mail.m1", "id", id));
                } catch (SQLException e) {
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.delete-mail.m2", "id", id));
                    e.printStackTrace();
                }
            }
        });
    }

    public CompletableFuture<Void> returnMail(int id) {
        return CompletableFuture.runAsync(() -> {
            synchronized (this) {
                String selectSql = "SELECT sender, receiver, message FROM mails WHERE id = ?";
                try (PreparedStatement ps = conn().prepareStatement(selectSql)) {
                    ps.setInt(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            String originalSender = rs.getString("sender");
                            String originalReceiver = rs.getString("receiver");
                            String originalMsg = rs.getString("message");
                            
                            String newMsg = originalMsg.startsWith(Msg.t("text.status.returned-prefix")) ? originalMsg : Msg.t("text.status.returned-prefix") + originalMsg;
                            
                            String updateSql = "UPDATE mails SET sender = ?, receiver = ?, message = ?, is_read = 0, `timestamp` = ?, returned = 1 WHERE id = ?";
                            try (PreparedStatement ups = conn().prepareStatement(updateSql)) {
                                ups.setString(1, originalReceiver);
                                ups.setString(2, originalSender);
                                ups.setString(3, newMsg);
                                ups.setLong(4, System.currentTimeMillis());
                                ups.setInt(5, id);
                                ups.executeUpdate();
                                org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.return-mail.m2", "id", id));
                            }
                        }
                    }
                } catch (SQLException e) {
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.return-mail.m3", "id", id));
                    e.printStackTrace();
                }
            }
        });
    }

    public CompletableFuture<Void> saveBroadcastMail(UUID sender, String msg, List<ItemStack> items) {
        return saveBroadcastMail(sender, msg, items, 0L);
    }

    public CompletableFuture<Void> saveBroadcastMail(UUID sender, String msg, List<ItemStack> items, long deliverAt) {
        return CompletableFuture.runAsync(() -> {
            List<UUID> receivers = new ArrayList<>();
            for (org.bukkit.OfflinePlayer target : org.bukkit.Bukkit.getOfflinePlayers()) {
                receivers.add(target.getUniqueId());
            }
            insertBatch(sender, receivers, msg, items, Msg.t("text.database.save-broadcast-mail.m1"), deliverAt);
        });
    }

    /** 一次寄送同一封郵件給多位收件者 (例如所有已綁定 Discord 的玩家) */
    public CompletableFuture<Void> saveMailToMany(UUID sender, java.util.Collection<UUID> receivers, String msg, List<ItemStack> items) {
        return saveMailToMany(sender, receivers, msg, items, 0L);
    }

    public CompletableFuture<Void> saveMailToMany(UUID sender, java.util.Collection<UUID> receivers, String msg, List<ItemStack> items, long deliverAt) {
        return CompletableFuture.runAsync(() -> insertBatch(sender, receivers, msg, items, Msg.t("text.database.save-mail-to-many.m1", "receivers", receivers.size()), deliverAt));
    }

    private synchronized void insertBatch(UUID sender, java.util.Collection<UUID> receivers, String msg, List<ItemStack> items, String label, long deliverAt) {
        if (receivers.isEmpty()) return;
        String sql = "INSERT INTO mails (sender, receiver, message, items, original_items, `timestamp`, batch_id, scheduled) VALUES (?,?,?,?,?,?,?,?)";
        // 群發的郵件共用一個群組編號，管理介面會合併成一包
        String batchId = receivers.size() > 1 ? UUID.randomUUID().toString() : null;
        try {
            conn().setAutoCommit(false);
            try (PreparedStatement ps = conn().prepareStatement(sql)) {
                String serialized = serializeItems(items);
                // 群發：附件只在 mail_batches 存一份，每位收件人的列留空（代表跟群組一樣）
                String perRow = serialized;
                if (batchId != null) {
                    try (PreparedStatement b = conn().prepareStatement("INSERT INTO mail_batches (batch_id, items) VALUES (?,?)")) {
                        b.setString(1, batchId);
                        b.setString(2, serialized);
                        b.executeUpdate();
                    }
                    perRow = null;
                }
                long time = Math.max(System.currentTimeMillis(), deliverAt);
                for (UUID receiver : receivers) {
                    ps.setString(1, sender.toString());
                    ps.setString(2, receiver.toString());
                    ps.setString(3, msg);
                    ps.setString(4, perRow);
                    ps.setString(5, perRow);
                    ps.setLong(6, time);
                    ps.setString(7, batchId);
                    ps.setInt(8, deliverAt > System.currentTimeMillis() ? 1 : 0);
                    ps.addBatch();
                }
                ps.executeBatch();
                conn().commit();
                org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.insert-batch.m1", "label", label));
            } catch (Exception e) {
                conn().rollback();
                throw e;
            } finally {
                conn().setAutoCommit(true);
            }
        } catch (Exception e) {
            org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.insert-batch.m2", "label", label));
            e.printStackTrace();
            // 讓呼叫端知道沒寄出（退還附件與費用），並讓下次重新確認連線
            if (this.sql != null) this.sql.markSuspect();
            throw new java.util.concurrent.CompletionException(e);
        }
    }

    // ---------- 群發群組（管理員） ----------

    /** 群組裡的所有郵件（含已退回的）。 */
    public CompletableFuture<List<MailData>> getBatchMails(String batchId) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                List<MailData> list = new ArrayList<>();
                try (PreparedStatement ps = conn().prepareStatement("SELECT * FROM mails WHERE batch_id = ? ORDER BY id")) {
                    ps.setString(1, batchId);
                    Map<String, String> cache = new HashMap<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            List<ItemStack> items = deserializeItems(rowItems(rs, cache));
                            list.add(new MailData(rs.getInt("id"), UUID.fromString(rs.getString("sender")),
                                    UUID.fromString(rs.getString("receiver")), rs.getString("message"), items,
                                    deserializeItems(rowOriginal(rs, cache)),
                                    rs.getLong("timestamp"), rs.getInt("is_read") == 1,
                                    rs.getString("batch_id"), rs.getInt("returned") == 1));
                        }
                    }
                } catch (Exception e) {
                    plugin.getLogger().warning(Msg.t("text.database.get-batch-mails.m1", "message", e.getMessage()));
                }
                return list;
            }
        });
    }

    /** 群組全部改成新的文字內容，回傳修改的封數。 */
    public CompletableFuture<Integer> updateBatchMessage(String batchId, String message) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                try (PreparedStatement ps = conn().prepareStatement("UPDATE mails SET message = ? WHERE batch_id = ?")) {
                    ps.setString(1, message);
                    ps.setString(2, batchId);
                    return ps.executeUpdate();
                } catch (SQLException e) {
                    plugin.getLogger().warning(Msg.t("text.database.update-batch-message.m1", "message", e.getMessage()));
                    return 0;
                }
            }
        });
    }

    /**
     * 覆蓋群組附件，回傳修改的封數。
     *
     * @param onlyUntouched true = 只改「沒動作」的郵件（附件沒被領過、沒被退回）；false = 全部覆蓋（領過的人可以再領）
     */
    public CompletableFuture<Integer> updateBatchAttachments(String batchId, List<ItemStack> items, boolean onlyUntouched) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                try {
                    String data = serializeItems(items);
                    List<Integer> ids = new ArrayList<>();
                    Map<String, String> cache = new HashMap<>();
                    try (PreparedStatement ps = conn().prepareStatement(
                            "SELECT id, items, original_items, returned, batch_id FROM mails WHERE batch_id = ?")) {
                        ps.setString(1, batchId);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                if (!onlyUntouched || (rs.getInt("returned") == 0
                                        && untouched(rowItems(rs, cache), rowOriginal(rs, cache)))) {
                                    ids.add(rs.getInt("id"));
                                }
                            }
                        }
                    }
                    if (ids.isEmpty()) return 0;
                    Connection c = conn();
                    c.setAutoCommit(false);
                    try (PreparedStatement up = c.prepareStatement("UPDATE mails SET items = NULL, original_items = NULL WHERE id = ?")) {
                        // 先記住舊的群組附件（下面固定沒選到的郵件時要用舊的）
                        batchItems(batchId, cache);
                        // 群組共用的附件換成新的，選到的郵件改回「跟群組一樣」
                        int changed;
                        try (PreparedStatement b = c.prepareStatement("UPDATE mail_batches SET items = ? WHERE batch_id = ?")) {
                            b.setString(1, data);
                            b.setString(2, batchId);
                            changed = b.executeUpdate();
                        }
                        if (changed == 0) {
                            try (PreparedStatement b = c.prepareStatement("INSERT INTO mail_batches (batch_id, items) VALUES (?,?)")) {
                                b.setString(1, batchId);
                                b.setString(2, data);
                                b.executeUpdate();
                            }
                        }
                        // 沒選到的郵件先固定自己的附件，才不會跟著群組改變
                        try (PreparedStatement pin = c.prepareStatement("UPDATE mails SET items = ?, original_items = ? WHERE id = ?")) {
                            boolean any = false;
                            try (PreparedStatement all = c.prepareStatement(
                                    "SELECT id, items, original_items, batch_id FROM mails WHERE batch_id = ?")) {
                                all.setString(1, batchId);
                                try (ResultSet rs = all.executeQuery()) {
                                    while (rs.next()) {
                                        if (ids.contains(rs.getInt("id"))) continue;
                                        pin.setString(1, rowItems(rs, cache));
                                        pin.setString(2, rowOriginal(rs, cache));
                                        pin.setInt(3, rs.getInt("id"));
                                        pin.addBatch();
                                        any = true;
                                    }
                                }
                            }
                            if (any) pin.executeBatch();
                        }
                        for (int id : ids) {
                            up.setInt(1, id);
                            up.addBatch();
                        }
                        up.executeBatch();
                        c.commit();
                    } catch (SQLException e) {
                        c.rollback();
                        throw e;
                    } finally {
                        c.setAutoCommit(true);
                    }
                    return ids.size();
                } catch (Exception e) {
                    plugin.getLogger().warning(Msg.t("text.database.update-batch-attachments.m1", "message", e.getMessage()));
                    return 0;
                }
            }
        });
    }

    /** 附件沒被領過：現在的附件數量和寄出時一樣。 */
    private boolean untouched(String items, String original) throws Exception {
        long now = deserializeItems(items).stream().filter(i -> i != null && i.getType() != Material.AIR).count();
        long orig = original == null ? now
                : deserializeItems(original).stream().filter(i -> i != null && i.getType() != Material.AIR).count();
        return now == orig;
    }

    /**
     * 刪除群組郵件，回傳刪除的封數。
     *
     * @param onlyClaimed true = 只刪附件已經領完（或本來就沒有附件）的郵件
     */
    public CompletableFuture<Integer> deleteBatch(String batchId, boolean onlyClaimed) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                try {
                    if (!onlyClaimed) {
                        try (PreparedStatement ps = conn().prepareStatement("DELETE FROM mails WHERE batch_id = ?")) {
                            ps.setString(1, batchId);
                            int n = ps.executeUpdate();
                            dropOrphanBatches();
                            return n;
                        }
                    }
                    List<Integer> ids = new ArrayList<>();
                    Map<String, String> cache = new HashMap<>();
                    try (PreparedStatement ps = conn().prepareStatement("SELECT id, items, batch_id FROM mails WHERE batch_id = ?")) {
                        ps.setString(1, batchId);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                boolean empty = deserializeItems(rowItems(rs, cache)).stream()
                                        .allMatch(i -> i == null || i.getType() == Material.AIR);
                                if (empty) ids.add(rs.getInt("id"));
                            }
                        }
                    }
                    try (PreparedStatement del = conn().prepareStatement("DELETE FROM mails WHERE id = ?")) {
                        for (int id : ids) {
                            del.setInt(1, id);
                            del.addBatch();
                        }
                        del.executeBatch();
                    }
                    dropOrphanBatches();
                    return ids.size();
                } catch (Exception e) {
                    plugin.getLogger().warning(Msg.t("text.database.delete-batch.m1", "message", e.getMessage()));
                    return 0;
                }
            }
        });
    }

    public CompletableFuture<Integer> cleanupExpiredMails(int days, boolean deleteUnread) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                long cutoffTime = System.currentTimeMillis() - (days * 24L * 3600L * 1000L);
                List<Integer> idsToDelete = new ArrayList<>();
                String selectSql = "SELECT id, items, is_read, batch_id FROM mails WHERE `timestamp` < ?";
                Map<String, String> cache = new HashMap<>();
                try (PreparedStatement ps = conn().prepareStatement(selectSql)) {
                    ps.setLong(1, cutoffTime);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            int id = rs.getInt("id");
                            int isRead = rs.getInt("is_read");
                            String itemsStr = rowItems(rs, cache);
                            
                            boolean shouldDelete = false;
                            if (deleteUnread) {
                                shouldDelete = true;
                            } else {
                                if (isRead == 1) {
                                    try {
                                        List<ItemStack> attachments = deserializeItems(itemsStr);
                                        boolean hasAttachments = attachments.stream().anyMatch(item -> item != null && item.getType() != Material.AIR);
                                        if (!hasAttachments) {
                                            shouldDelete = true;
                                        }
                                    } catch (Exception e) {
                                        shouldDelete = true;
                                    }
                                }
                            }
                            
                            if (shouldDelete) {
                                idsToDelete.add(id);
                            }
                        }
                    }
                } catch (SQLException e) {
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.cleanup-expired-mails.m1"));
                    e.printStackTrace();
                }
                
                if (idsToDelete.isEmpty()) {
                    return 0;
                }
                
                int deletedCount = 0;
                String deleteSql = "DELETE FROM mails WHERE id = ?";
                try {
                    conn().setAutoCommit(false);
                    try (PreparedStatement ps = conn().prepareStatement(deleteSql)) {
                        for (int id : idsToDelete) {
                            ps.setInt(1, id);
                            ps.addBatch();
                        }
                        int[] results = ps.executeBatch();
                        for (int r : results) {
                            if (r >= 0 || r == Statement.SUCCESS_NO_INFO) deletedCount++;
                        }
                        conn().commit();
                    } catch (Exception e) {
                        conn().rollback();
                        throw e;
                    } finally {
                        conn().setAutoCommit(true);
                    }
                } catch (SQLException e) {
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.cleanup-expired-mails.m2"));
                    e.printStackTrace();
                }
                
                if (deletedCount > 0) {
                    dropOrphanBatches();
                    org.bukkit.Bukkit.getConsoleSender().sendMessage(Msg.t("text.database.cleanup-expired-mails.m3", "deleted-count", deletedCount));
                }
                return deletedCount;
            }
        });
    }

    // ---------- 單封、排程、過期 ----------

    /** 只讀一封（管理員預覽用，不讀整張表）；找不到回 null。 */
    public CompletableFuture<MailData> getMail(int id) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                try (PreparedStatement ps = conn().prepareStatement("SELECT * FROM mails WHERE id = ?")) {
                    ps.setInt(1, id);
                    Map<String, String> cache = new HashMap<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) return null;
                        return new MailData(rs.getInt("id"), UUID.fromString(rs.getString("sender")),
                                UUID.fromString(rs.getString("receiver")), rs.getString("message"),
                                deserializeItems(rowItems(rs, cache)), deserializeItems(rowOriginal(rs, cache)),
                                rs.getLong("timestamp"), rs.getInt("is_read") == 1,
                                rs.getString("batch_id"), rs.getInt("returned") == 1);
                    }
                } catch (Exception e) {
                    plugin.getLogger().warning(Msg.t("text.database.get-mail-failed", "id", id, "reason", e.getMessage()));
                    return null;
                }
            }
        });
    }

    /** 送達時間落在 (from, to] 的排程郵件收件人（送達時通知線上玩家）。 */
    public CompletableFuture<java.util.Set<UUID>> dueReceivers(long from, long to) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                java.util.Set<UUID> set = new java.util.HashSet<>();
                try (PreparedStatement ps = conn().prepareStatement(
                        "SELECT DISTINCT receiver FROM mails WHERE scheduled = 1 AND `timestamp` > ? AND `timestamp` <= ?")) {
                    ps.setLong(1, from);
                    ps.setLong(2, to);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            try {
                                set.add(UUID.fromString(rs.getString(1)));
                            } catch (IllegalArgumentException ignored) {
                            }
                        }
                    }
                } catch (SQLException e) {
                    plugin.getLogger().warning(Msg.t("text.database.due-failed", "reason", e.getMessage()));
                }
                return set;
            }
        });
    }

    /** 寄出時間落在 [from, to) 的郵件數（即將過期提醒；只算已送達的）。 */
    public CompletableFuture<Integer> countExpiring(UUID receiver, long from, long to) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                try (PreparedStatement ps = conn().prepareStatement(
                        "SELECT COUNT(*) FROM mails WHERE receiver = ? AND `timestamp` >= ? AND `timestamp` < ?")) {
                    ps.setString(1, receiver.toString());
                    ps.setLong(2, from);
                    ps.setLong(3, to);
                    try (ResultSet rs = ps.executeQuery()) {
                        return rs.next() ? rs.getInt(1) : 0;
                    }
                } catch (SQLException e) {
                    return 0;
                }
            }
        });
    }

    // ---------- 草稿 ----------

    public record Draft(int id, UUID owner, String target, List<UUID> receivers, String message,
                        List<ItemStack> items, long deliverAt, long created) {}

    private static String joinUuids(java.util.Collection<UUID> ids) {
        StringBuilder sb = new StringBuilder();
        for (UUID u : ids) {
            if (sb.length() > 0) sb.append(',');
            sb.append(u);
        }
        return sb.toString();
    }

    private static List<UUID> splitUuids(String s) {
        List<UUID> out = new ArrayList<>();
        if (s == null || s.isEmpty()) return out;
        for (String part : s.split(",")) {
            try {
                out.add(UUID.fromString(part.trim()));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return out;
    }

    /** 存一份草稿；超過上限回傳 false（呼叫端把物品還給玩家）。失敗時拋出例外。 */
    public CompletableFuture<Boolean> saveDraft(UUID owner, String target, java.util.Collection<UUID> receivers, String message,
                                                List<ItemStack> items, long deliverAt, int max) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                try {
                    try (PreparedStatement c = conn().prepareStatement("SELECT COUNT(*) FROM mail_drafts WHERE owner = ?")) {
                        c.setString(1, owner.toString());
                        try (ResultSet rs = c.executeQuery()) {
                            if (rs.next() && rs.getInt(1) >= max) return false;
                        }
                    }
                    try (PreparedStatement ps = conn().prepareStatement(
                            "INSERT INTO mail_drafts (owner, target, receivers, message, items, deliver_at, created) VALUES (?,?,?,?,?,?,?)")) {
                        ps.setString(1, owner.toString());
                        ps.setString(2, target);
                        ps.setString(3, joinUuids(receivers));
                        ps.setString(4, message);
                        ps.setString(5, serializeItems(items));
                        ps.setLong(6, deliverAt);
                        ps.setLong(7, System.currentTimeMillis());
                        ps.executeUpdate();
                    }
                    return true;
                } catch (Exception e) {
                    if (this.sql != null) this.sql.markSuspect();
                    throw new java.util.concurrent.CompletionException(e);
                }
            }
        });
    }

    public CompletableFuture<List<Draft>> getDrafts(UUID owner) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                List<Draft> list = new ArrayList<>();
                try (PreparedStatement ps = conn().prepareStatement("SELECT * FROM mail_drafts WHERE owner = ? ORDER BY id DESC")) {
                    ps.setString(1, owner.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) list.add(readDraft(rs));
                    }
                } catch (Exception e) {
                    plugin.getLogger().warning(Msg.t("text.database.draft-failed", "reason", e.getMessage()));
                }
                return list;
            }
        });
    }

    /** 取出並刪除草稿（原子；同一份草稿只會被取出一次）。不是本人的或不存在回 null。 */
    public CompletableFuture<Draft> takeDraft(int id, UUID owner) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                try {
                    Draft d;
                    try (PreparedStatement ps = conn().prepareStatement("SELECT * FROM mail_drafts WHERE id = ? AND owner = ?")) {
                        ps.setInt(1, id);
                        ps.setString(2, owner.toString());
                        try (ResultSet rs = ps.executeQuery()) {
                            if (!rs.next()) return null;
                            d = readDraft(rs);
                        }
                    }
                    try (PreparedStatement del = conn().prepareStatement("DELETE FROM mail_drafts WHERE id = ? AND owner = ?")) {
                        del.setInt(1, id);
                        del.setString(2, owner.toString());
                        if (del.executeUpdate() != 1) return null;
                    }
                    return d;
                } catch (Exception e) {
                    plugin.getLogger().warning(Msg.t("text.database.draft-failed", "reason", e.getMessage()));
                    if (this.sql != null) this.sql.markSuspect();
                    return null;
                }
            }
        });
    }

    private Draft readDraft(ResultSet rs) throws Exception {
        return new Draft(rs.getInt("id"), UUID.fromString(rs.getString("owner")), rs.getString("target"),
                splitUuids(rs.getString("receivers")), rs.getString("message"), deserializeItems(rs.getString("items")),
                rs.getLong("deliver_at"), rs.getLong("created"));
    }

    // ---------- 封鎖名單 ----------

    /** @return 1 = 新增、0 = 本來就有、-1 = 超過上限 */
    public CompletableFuture<Integer> addBlock(UUID owner, UUID blocked, int max) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                try {
                    if (isBlockedLocked(owner, blocked)) return 0;
                    try (PreparedStatement c = conn().prepareStatement("SELECT COUNT(*) FROM mail_blocks WHERE owner = ?")) {
                        c.setString(1, owner.toString());
                        try (ResultSet rs = c.executeQuery()) {
                            if (rs.next() && rs.getInt(1) >= max) return -1;
                        }
                    }
                    try (PreparedStatement ps = conn().prepareStatement("INSERT INTO mail_blocks (owner, blocked) VALUES (?,?)")) {
                        ps.setString(1, owner.toString());
                        ps.setString(2, blocked.toString());
                        ps.executeUpdate();
                    }
                    return 1;
                } catch (SQLException e) {
                    plugin.getLogger().warning(Msg.t("text.database.block-failed", "reason", e.getMessage()));
                    return 0;
                }
            }
        });
    }

    public CompletableFuture<Boolean> removeBlock(UUID owner, UUID blocked) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                try (PreparedStatement ps = conn().prepareStatement("DELETE FROM mail_blocks WHERE owner = ? AND blocked = ?")) {
                    ps.setString(1, owner.toString());
                    ps.setString(2, blocked.toString());
                    return ps.executeUpdate() > 0;
                } catch (SQLException e) {
                    plugin.getLogger().warning(Msg.t("text.database.block-failed", "reason", e.getMessage()));
                    return false;
                }
            }
        });
    }

    public CompletableFuture<List<UUID>> getBlocks(UUID owner) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                List<UUID> list = new ArrayList<>();
                try (PreparedStatement ps = conn().prepareStatement("SELECT blocked FROM mail_blocks WHERE owner = ?")) {
                    ps.setString(1, owner.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            try {
                                list.add(UUID.fromString(rs.getString(1)));
                            } catch (IllegalArgumentException ignored) {
                            }
                        }
                    }
                } catch (SQLException e) {
                    plugin.getLogger().warning(Msg.t("text.database.block-failed", "reason", e.getMessage()));
                }
                return list;
            }
        });
    }

    /** owner 是否封鎖了 sender。 */
    public CompletableFuture<Boolean> isBlocked(UUID owner, UUID sender) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                try {
                    return isBlockedLocked(owner, sender);
                } catch (SQLException e) {
                    return false;
                }
            }
        });
    }

    private boolean isBlockedLocked(UUID owner, UUID sender) throws SQLException {
        try (PreparedStatement ps = conn().prepareStatement("SELECT 1 FROM mail_blocks WHERE owner = ? AND blocked = ?")) {
            ps.setString(1, owner.toString());
            ps.setString(2, sender.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    // ---------- 管理員操作日誌 ----------

    public record LogEntry(int id, UUID actor, String action, int mailId, String detail, long at) {}

    public void addLog(UUID actor, String action, int mailId, String detail) {
        String d = detail == null ? "" : (detail.length() > 500 ? detail.substring(0, 500) : detail);
        CompletableFuture.runAsync(() -> {
            synchronized (this) {
                try (PreparedStatement ps = conn().prepareStatement(
                        "INSERT INTO mail_logs (actor, action, mail_id, detail, at) VALUES (?,?,?,?,?)")) {
                    ps.setString(1, actor.toString());
                    ps.setString(2, action);
                    ps.setInt(3, mailId);
                    ps.setString(4, d);
                    ps.setLong(5, System.currentTimeMillis());
                    ps.executeUpdate();
                } catch (SQLException e) {
                    plugin.getLogger().warning(Msg.t("text.database.log-failed", "reason", e.getMessage()));
                }
            }
        });
    }

    /** 一頁日誌（新的在前）；多讀一筆用來判斷有沒有下一頁。 */
    public CompletableFuture<List<LogEntry>> getLogs(int offset, int limit) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                List<LogEntry> list = new ArrayList<>();
                try (PreparedStatement ps = conn().prepareStatement("SELECT * FROM mail_logs ORDER BY id DESC LIMIT ? OFFSET ?")) {
                    ps.setInt(1, limit);
                    ps.setInt(2, offset);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            UUID actor;
                            try {
                                actor = UUID.fromString(rs.getString("actor"));
                            } catch (Exception ex) {
                                actor = new UUID(0L, 0L);
                            }
                            list.add(new LogEntry(rs.getInt("id"), actor, rs.getString("action"), rs.getInt("mail_id"),
                                    rs.getString("detail"), rs.getLong("at")));
                        }
                    }
                } catch (SQLException e) {
                    plugin.getLogger().warning(Msg.t("text.database.log-failed", "reason", e.getMessage()));
                }
                return list;
            }
        });
    }

    /** 刪除超過保留天數的日誌。 */
    public CompletableFuture<Integer> cleanupLogs(int days) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (this) {
                try (PreparedStatement ps = conn().prepareStatement("DELETE FROM mail_logs WHERE at < ?")) {
                    ps.setLong(1, System.currentTimeMillis() - days * 24L * 3600L * 1000L);
                    return ps.executeUpdate();
                } catch (SQLException e) {
                    plugin.getLogger().warning(Msg.t("text.database.log-failed", "reason", e.getMessage()));
                    return 0;
                }
            }
        });
    }

    private String serializeItems(List<ItemStack> items) throws Exception {
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        BukkitObjectOutputStream dataOutput = new BukkitObjectOutputStream(outputStream);
        dataOutput.writeInt(items.size());
        for (ItemStack item : items) dataOutput.writeObject(item);
        dataOutput.close();
        return Base64Coder.encodeLines(outputStream.toByteArray());
    }

    private List<ItemStack> deserializeItems(String data) throws Exception {
        ByteArrayInputStream inputStream = new ByteArrayInputStream(Base64Coder.decodeLines(data));
        BukkitObjectInputStream dataInput = new BukkitObjectInputStream(inputStream);
        int size = dataInput.readInt();
        List<ItemStack> items = new ArrayList<>();
        for (int i = 0; i < size; i++) items.add((ItemStack) dataInput.readObject());
        dataInput.close();
        return items;
    }
}