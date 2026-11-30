package clre20.cmail;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;

import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** 透過 GitHub Releases 檢查新版本（10 分鐘快取，不定時輪詢）。 */
final class UpdateChecker {

    static final String REPO = "clre20/Cmail-Minecraft-Plugin";
    private static final String RELEASES_URL = "https://github.com/" + REPO + "/releases";
    private static final long CACHE_MS = 10 * 60 * 1000L;
    private static final long FAIL_CACHE_MS = 60 * 1000L;

    /** newer：GitHub 比較新；dev：目前版本比 GitHub 新（開發版）。 */
    record Result(boolean success, boolean newer, boolean dev, String latest, String url, String error) {
    }

    private final Cmail plugin;
    private Result lastResult;
    private long checkedAt;
    private CompletableFuture<Result> inFlight;

    UpdateChecker(Cmail plugin) {
        this.plugin = plugin;
    }

    String currentVersion() {
        return plugin.getPluginMeta().getVersion();
    }

    /** 回呼在主執行緒。 */
    void check(Consumer<Result> callback) {
        CompletableFuture<Result> f;
        synchronized (this) {
            long now = System.currentTimeMillis();
            Result cached = lastResult;
            long ttl = cached != null && !cached.success() ? FAIL_CACHE_MS : CACHE_MS;
            if (cached != null && now - checkedAt < ttl) {
                f = CompletableFuture.completedFuture(cached);
            } else if (inFlight != null) {
                f = inFlight;
            } else {
                checkedAt = now;
                f = UpdateLookup.latest(REPO, "Cmail/" + currentVersion()).handle((latest, err) -> {
                    Result r;
                    if (err != null) {
                        Throwable c = err.getCause() != null ? err.getCause() : err;
                        r = new Result(false, false, false, null, RELEASES_URL, c.getClass().getSimpleName());
                    } else if (latest == null) {
                        r = new Result(false, false, false, null, RELEASES_URL, Msg.t("text.version.no-release"));
                    } else {
                        int cmp = UpdateLookup.compare(latest, currentVersion());
                        r = new Result(true, cmp > 0, cmp < 0, latest, RELEASES_URL + "/tag/v" + latest, null);
                    }
                    synchronized (UpdateChecker.this) {
                        lastResult = r;
                        inFlight = null;
                    }
                    return r;
                });
                inFlight = f;
            }
        }
        f.thenAccept(result -> {
            if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, () -> callback.accept(result));
        });
    }

    void report(CommandSender sender, Result r) {
        String v = currentVersion();
        if (!r.success()) {
            sender.sendMessage(Msg.t("text.version.failed", "error", r.error()));
        } else if (r.newer()) {
            sender.sendMessage(Msg.t("text.version.available", "latest", r.latest(), "version", v, "url", r.url()));
        } else if (r.dev()) {
            sender.sendMessage(Msg.t("text.version.dev", "latest", r.latest(), "version", v));
        } else {
            sender.sendMessage(Msg.t("text.version.latest"));
        }
    }
}
