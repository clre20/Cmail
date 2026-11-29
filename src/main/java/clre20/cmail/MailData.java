package clre20.cmail;

import org.bukkit.inventory.ItemStack;
import java.util.List;
import java.util.UUID;

/**
 * @param batchId  群發郵件的群組編號（同一次群發相同；單封郵件為 null）
 * @param returned 是否被收件人退回（退回後仍留在群組裡，管理介面標示已退回）
 */
public record MailData(int id, UUID sender, UUID receiver, String message, List<ItemStack> attachments,
                       List<ItemStack> originalAttachments, long timestamp, boolean isRead,
                       String batchId, boolean returned) {}