package clre20.cmail;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.jspecify.annotations.NullMarked;

/**
 * Cmail 所有 GUI 共用的 InventoryHolder，供其他外掛（如 Item-lock）辨識 Cmail 介面。
 */
@NullMarked
public final class CmailHolder implements InventoryHolder {
    private Inventory inventory;
    private final String type;
    private final int id;

    private CmailHolder(String type, int id) {
        this.type = type;
        this.id = id;
    }

    /**
     * @param type 介面種類（處理點擊時用它判斷，不看標題；標題可以在 messages.yml 自由修改）
     * @param id   介面對應的郵件 ID（沒有時 -1）
     */
    public static Inventory createInventory(int size, Component title, String type, int id) {
        CmailHolder holder = new CmailHolder(type, id);
        holder.inventory = Bukkit.createInventory(holder, size, title);
        return holder.inventory;
    }

    public String type() {
        return type;
    }

    public int id() {
        return id;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }
}
