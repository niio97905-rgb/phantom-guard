package dev.phantom.phantomguard;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class PhantomGuardPlugin extends JavaPlugin {
    private final Map<UUID, Map<String, Integer>> violations = new ConcurrentHashMap<>();
    private final Map<UUID, Deque<Long>> attackTimes = new ConcurrentHashMap<>();
    private final Map<UUID, Deque<Long>> breakTimes = new ConcurrentHashMap<>();
    private final Set<UUID> alertSubscribers = ConcurrentHashMap.newKeySet();
    private final Set<UUID> exempt = ConcurrentHashMap.newKeySet();
    private BukkitTask decayTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        Bukkit.getPluginManager().registerEvents(new CheckListener(this), this);
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (online.hasPermission("phantomguard.alerts")) {
                // Staff with the permission receive alerts by default.
            }
        }
        scheduleDecay();
        getLogger().info("PhantomGuard enabled with " + enabledChecks() + " checks.");
    }

    @Override
    public void onDisable() {
        if (decayTask != null) {
            decayTask.cancel();
            decayTask = null;
        }
        violations.clear();
        attackTimes.clear();
        breakTimes.clear();
    }

    private void scheduleDecay() {
        if (decayTask != null) decayTask.cancel();
        long interval = getConfig().getLong("decay.interval-seconds", 15) * 20L;
        int amount = getConfig().getInt("decay.amount", 1);
        if (interval <= 0 || amount <= 0) return;
        decayTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Map.Entry<UUID, Map<String, Integer>> entry : violations.entrySet()) {
                entry.getValue().entrySet().removeIf(e -> {
                    int next = e.getValue() - amount;
                    e.setValue(next);
                    return next <= 0;
                });
            }
            violations.entrySet().removeIf(e -> e.getValue().isEmpty());
        }, interval, interval);
    }

    private int enabledChecks() {
        int count = 0;
        for (String check : new String[]{"speed", "fly", "reach", "autoclicker", "nuker"}) {
            if (getConfig().getBoolean("checks." + check + ".enabled", true)) count++;
        }
        return count;
    }

    public boolean checkEnabled(String check) {
        return getConfig().getBoolean("checks." + check + ".enabled", true);
    }

    public boolean canFlag(Player player) {
        return player != null
                && player.isOnline()
                && !exempt.contains(player.getUniqueId())
                && !player.hasPermission("phantomguard.bypass");
    }

    public FileConfiguration config() {
        return getConfig();
    }

    /**
     * Records a violation, alerts staff and runs punish commands at the check's max VL.
     */
    public void flag(Player player, String check, String detail) {
        if (!canFlag(player)) return;
        Map<String, Integer> perCheck = violations.computeIfAbsent(player.getUniqueId(), id -> new ConcurrentHashMap<>());
        int vl = perCheck.merge(check, 1, Integer::sum);
        int maxVl = getConfig().getInt("checks." + check + ".max-vl", 10);

        String alert = ChatColor.translateAlternateColorCodes('&',
                getConfig().getString("alerts.prefix", "&8[&dPhantomGuard&8] &7"))
                + "&e" + player.getName() + " &7failed &d" + check + " &8(" + vl + "/" + maxVl + ")"
                + (detail == null || detail.isEmpty() ? "" : " &8- &7" + detail);
        String plain = ChatColor.translateAlternateColorCodes('&', alert);
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (alertSubscribers.contains(online.getUniqueId())
                    || online.hasPermission(getConfig().getString("alerts.permission", "phantomguard.alerts"))) {
                online.sendMessage(plain);
            }
        }
        if (getConfig().getBoolean("alerts.to-console", true)) {
            getLogger().info(player.getName() + " failed " + check + " (" + vl + "/" + maxVl + ")" + (detail == null ? "" : " - " + detail));
        }

        if (vl >= maxVl) {
            punish(player, check);
        }
    }

    private void punish(Player player, String check) {
        for (String raw : getConfig().getStringList("punish.commands")) {
            String cmd = raw.replace("%player%", player.getName()).replace("%check%", check);
            if (cmd.startsWith("kick ")) {
                String message = cmd.length() > 5 ? cmd.substring(5) : "";
                Bukkit.getScheduler().runTask(this, () -> {
                    if (player.isOnline()) {
                        player.kickPlayer(ChatColor.translateAlternateColorCodes('&', message));
                    }
                });
            } else {
                Bukkit.getScheduler().runTask(this, () -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd));
            }
        }
        if (getConfig().getBoolean("punish.reset-after-punish", true)) {
            violations.remove(player.getUniqueId());
        }
    }

    public Deque<Long> attackTimes(UUID uuid) {
        return attackTimes.computeIfAbsent(uuid, id -> new ArrayDeque<>());
    }

    public Deque<Long> breakTimes(UUID uuid) {
        return breakTimes.computeIfAbsent(uuid, id -> new ArrayDeque<>());
    }

    public void clearPlayer(UUID uuid) {
        violations.remove(uuid);
        attackTimes.remove(uuid);
        breakTimes.remove(uuid);
    }

    public Map<String, Integer> getViolations(UUID uuid) {
        return violations.getOrDefault(uuid, new HashMap<>());
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            sender.sendMessage(ChatColor.translateAlternateColorCodes('&',
                    "&8&m------&r &dPhantomGuard &8&m------\n"
                    + "&d/pg alerts &8- &7toggle staff alerts\n"
                    + "&d/pg vl <player> &8- &7view violation levels\n"
                    + "&d/pg reset <player> &8- &7clear violations\n"
                    + "&d/pg exempt <player> &8- &7toggle check exemption\n"
                    + "&d/pg reload &8- &7reload config"));
            return true;
        }

        switch (args[0].toLowerCase()) {
            case "alerts" -> {
                if (!(sender instanceof Player player)) {
                    sender.sendMessage("Only players can toggle alerts.");
                    return true;
                }
                if (alertSubscribers.remove(player.getUniqueId())) {
                    player.sendMessage(ChatColor.translateAlternateColorCodes('&', "&8[&dPhantomGuard&8] &7Alerts &coff&7."));
                } else {
                    alertSubscribers.add(player.getUniqueId());
                    player.sendMessage(ChatColor.translateAlternateColorCodes('&', "&8[&dPhantomGuard&8] &7Alerts &aon&7."));
                }
                return true;
            }
            case "reload" -> {
                if (!sender.hasPermission("phantomguard.admin")) {
                    sender.sendMessage(ChatColor.RED + "No permission.");
                    return true;
                }
                reloadConfig();
                scheduleDecay();
                sender.sendMessage(ChatColor.translateAlternateColorCodes('&', "&8[&dPhantomGuard&8] &aConfig reloaded."));
                return true;
            }
            case "vl" -> {
                if (!sender.hasPermission("phantomguard.admin")) {
                    sender.sendMessage(ChatColor.RED + "No permission.");
                    return true;
                }
                if (args.length < 2) {
                    sender.sendMessage(ChatColor.translateAlternateColorCodes('&', "&dUsage: /pg vl <player>"));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    sender.sendMessage(ChatColor.RED + "Player not found.");
                    return true;
                }
                Map<String, Integer> vl = getViolations(target.getUniqueId());
                if (vl.isEmpty()) {
                    sender.sendMessage(ChatColor.translateAlternateColorCodes('&', "&8[&dPhantomGuard&8] &7" + target.getName() + " has no violations."));
                } else {
                    StringBuilder sb = new StringBuilder(ChatColor.translateAlternateColorCodes('&', "&8[&dPhantomGuard&8] &e" + target.getName() + ": &7"));
                    vl.forEach((check, level) -> sb.append(check).append("=").append(level).append(" "));
                    sender.sendMessage(sb.toString());
                }
                return true;
            }
            case "reset" -> {
                if (!sender.hasPermission("phantomguard.admin")) {
                    sender.sendMessage(ChatColor.RED + "No permission.");
                    return true;
                }
                if (args.length < 2) {
                    sender.sendMessage(ChatColor.translateAlternateColorCodes('&', "&dUsage: /pg reset <player>"));
                    return true;
                }
                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    sender.sendMessage(ChatColor.RED + "Player not found.");
                    return true;
                }
                clearPlayer(target.getUniqueId());
                sender.sendMessage(ChatColor.translateAlternateColorCodes('&', "&8[&dPhantomGuard&8] &aCleared violations for " + target.getName() + "."));
                return true;
            }
            case "exempt" -> {
                if (!sender.hasPermission("phantomguard.admin")) {
                    sender.sendMessage(ChatColor.RED + "No permission.");
                    return true;
                }
                if (args.length < 2) {
                    sender.sendMessage(ChatColor.translateAlternateColorCodes('&', "&dUsage: /pg exempt <player>"));
                    return true;
                }
               Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    sender.sendMessage(ChatColor.RED + "Player not found.");
                    return true;
                }
                if (exempt.remove(target.getUniqueId())) {
                    sender.sendMessage(ChatColor.translateAlternateColorCodes('&', "&8[&dPhantomGuard&8] &7" + target.getName() + " is no longer exempt."));
                } else {
                    exempt.add(target.getUniqueId());
                    sender.sendMessage(ChatColor.translateAlternateColorCodes('&', "&8[&dPhantomGuard&8] &a" + target.getName() + " is now exempt."));
                }
                return true;
            }
            default -> {
                sender.sendMessage(ChatColor.RED + "Unknown subcommand. Use /pg.");
                return true;
            }
        }
    }
}
