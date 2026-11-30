package clre20.cmail;

import org.bukkit.entity.Player;
import org.bukkit.plugin.RegisteredServiceProvider;
import net.milkbowl.vault.economy.Economy;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public class VaultHook {
    private static @Nullable Economy econ = null;

    public static boolean setup() {
        if (org.bukkit.Bukkit.getServer().getPluginManager().getPlugin("Vault") == null) {
            return false;
        }
        RegisteredServiceProvider<Economy> rsp = org.bukkit.Bukkit.getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) {
            return false;
        }
        econ = rsp.getProvider();
        return econ != null;
    }

    public static boolean isHooked() {
        return econ != null;
    }

    public static double getBalance(Player player) {
        if (econ == null) return 0.0;
        return econ.getBalance(player);
    }

    /** 扣款；經濟插件拒絕或沒有連接時回傳 false。 */
    public static boolean withdraw(Player player, double amount) {
        if (econ == null) {
            return false;
        }
        return econ.withdrawPlayer(player, amount).transactionSuccess();
    }

    /** 退款（玩家離線也可以）。 */
    public static boolean deposit(org.bukkit.OfflinePlayer player, double amount) {
        if (econ == null || amount <= 0) {
            return false;
        }
        return econ.depositPlayer(player, amount).transactionSuccess();
    }
}
