package dev.user.shop.probe;

import me.yic.xconomy.api.XConomyAPI;
import org.black_ixx.playerpoints.PlayerPoints;
import org.black_ixx.playerpoints.PlayerPointsAPI;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.math.BigDecimal;
import java.util.Map;
import java.util.TreeMap;

/**
 * 独立隔离服验证探针：仅用于准备夹具及独立观测背包、XConomy 余额与 PlayerPoints 点券，
 * 不调用任何 FoliaShop 内部类，也不打入生产 JAR。
 */
public final class FoliaShopProbePlugin extends JavaPlugin implements CommandExecutor {

    private XConomyAPI xconomyAPI;
    private PlayerPointsAPI playerPointsAPI;

    @Override
    public void onEnable() {
        if (!Boolean.getBoolean("foliashop.validation") || !"127.0.0.1".equals(getServer().getIp())) {
            getLogger().severe("Validation probe requires server-ip=127.0.0.1 and -Dfoliashop.validation=true");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        try {
            if (getServer().getPluginManager().getPlugin("XConomy") != null) {
                this.xconomyAPI = new XConomyAPI();
            }
        } catch (Throwable t) {
            getLogger().warning("XConomy unavailable in probe: " + t.getMessage());
        }
        try {
            if (getServer().getPluginManager().getPlugin("PlayerPoints") != null) {
                PlayerPoints pp = PlayerPoints.getInstance();
                if (pp != null) {
                    this.playerPointsAPI = pp.getAPI();
                }
            }
        } catch (Throwable t) {
            getLogger().warning("PlayerPoints unavailable in probe: " + t.getMessage());
        }
        var cmd = getCommand("fsprobe");
        if (cmd != null) {
            cmd.setExecutor(this);
        }
        getLogger().info("FoliaShopValidationProbe enabled (isolated loopback mode)");
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (!sender.isOp()) {
            sender.sendMessage("FSPROBE denied");
            return true;
        }
        if (args.length < 2) {
            sender.sendMessage("FSPROBE usage");
            return true;
        }

        String sub = args[0].toLowerCase();
        String playerName = args[1];
        Player target = Bukkit.getPlayerExact(playerName);
        if (target == null) {
            reply(sender, "FSPROBE offline " + playerName);
            return true;
        }

        switch (sub) {
            case "inv" -> target.getScheduler().execute(this, () -> {
                Map<String, Integer> counts = new TreeMap<>();
                int total = 0;
                for (ItemStack item : target.getInventory().getContents()) {
                    if (item == null || item.getType().isAir()) continue;
                    counts.merge(item.getType().name(), item.getAmount(), Integer::sum);
                    total += item.getAmount();
                }
                StringBuilder summary = new StringBuilder();
                for (var entry : counts.entrySet()) {
                    if (!summary.isEmpty()) summary.append(',');
                    summary.append(entry.getKey()).append(':').append(entry.getValue());
                }
                reply(sender, "FSPROBE inv " + target.getName() + " total=" + total
                        + " items=" + (summary.isEmpty() ? "NONE" : summary));
            }, () -> reply(sender, "FSPROBE retired " + playerName), 0L);

            case "clearinv" -> target.getScheduler().execute(this, () -> {
                target.getInventory().clear();
                reply(sender, "FSPROBE clearinv " + target.getName() + " done");
            }, () -> reply(sender, "FSPROBE retired " + playerName), 0L);

            case "give" -> {
                if (args.length < 4) {
                    reply(sender, "FSPROBE usage give");
                    return true;
                }
                Material mat = Material.matchMaterial(args[2]);
                int amount = Integer.parseInt(args[3]);
                if (mat == null) {
                    reply(sender, "FSPROBE invalid-material " + args[2]);
                    return true;
                }
                target.getScheduler().execute(this, () -> {
                    target.getInventory().addItem(new ItemStack(mat, amount));
                    reply(sender, "FSPROBE give " + target.getName() + " " + mat.name() + " " + amount + " done");
                }, () -> reply(sender, "FSPROBE retired " + playerName), 0L);
            }

            case "fillinv" -> {
                if (args.length < 3) {
                    reply(sender, "FSPROBE usage fillinv");
                    return true;
                }
                Material mat = Material.matchMaterial(args[2]);
                if (mat == null) {
                    reply(sender, "FSPROBE invalid-material " + args[2]);
                    return true;
                }
                target.getScheduler().execute(this, () -> {
                    ItemStack[] storage = new ItemStack[36];
                    for (int i = 0; i < 36; i++) {
                        storage[i] = new ItemStack(mat, mat.getMaxStackSize());
                    }
                    target.getInventory().setStorageContents(storage);
                    reply(sender, "FSPROBE fillinv " + target.getName() + " " + mat.name() + " done");
                }, () -> reply(sender, "FSPROBE retired " + playerName), 0L);
            }

            case "bal" -> {
                if (xconomyAPI == null) {
                    reply(sender, "FSPROBE bal " + target.getName() + " UNAVAILABLE");
                    return true;
                }
                var data = xconomyAPI.getPlayerData(target.getUniqueId());
                BigDecimal bal = data != null && data.getBalance() != null ? data.getBalance() : BigDecimal.ZERO;
                reply(sender, "FSPROBE bal " + target.getName() + " " + bal.stripTrailingZeros().toPlainString());
            }

            case "setbal" -> {
                if (xconomyAPI == null || args.length < 3) {
                    reply(sender, "FSPROBE setbal FAIL");
                    return true;
                }
                BigDecimal desired = new BigDecimal(args[2]);
                var data = xconomyAPI.getPlayerData(target.getUniqueId());
                BigDecimal current = data != null && data.getBalance() != null ? data.getBalance() : BigDecimal.ZERO;
                BigDecimal diff = desired.subtract(current);
                if (diff.signum() != 0) {
                    xconomyAPI.changePlayerBalance(target.getUniqueId(), target.getName(), diff.abs(), diff.signum() > 0);
                }
                BigDecimal after = xconomyAPI.getPlayerData(target.getUniqueId()).getBalance();
                reply(sender, "FSPROBE setbal " + target.getName() + " " + after.stripTrailingZeros().toPlainString());
            }

            case "points" -> {
                if (playerPointsAPI == null) {
                    reply(sender, "FSPROBE points " + target.getName() + " UNAVAILABLE");
                    return true;
                }
                int pts = playerPointsAPI.look(target.getUniqueId());
                reply(sender, "FSPROBE points " + target.getName() + " " + pts);
            }

            case "setpoints" -> {
                if (playerPointsAPI == null || args.length < 3) {
                    reply(sender, "FSPROBE setpoints FAIL");
                    return true;
                }
                int desired = Integer.parseInt(args[2]);
                playerPointsAPI.set(target.getUniqueId(), desired);
                int after = playerPointsAPI.look(target.getUniqueId());
                reply(sender, "FSPROBE setpoints " + target.getName() + " " + after);
            }

            default -> reply(sender, "FSPROBE unknown " + sub);
        }
        return true;
    }

    private void reply(CommandSender sender, String line) {
        getLogger().info(line);
        if (sender instanceof Player p) {
            p.getScheduler().execute(this, () -> p.sendMessage(line), () -> {}, 0L);
        } else {
            sender.sendMessage(line);
        }
    }
}
