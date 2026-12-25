package me.domain;

import java.io.File;
import java.io.IOException;
import java.util.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class DomainPlugin extends JavaPlugin implements Listener {

    private static final class Duel {
        UUID a, b;
        Location center;
        BukkitTask task;
        int ticks;
        boolean has(UUID id) { return a.equals(id) || b.equals(id); }
    }

    private final List<Duel> duels = new ArrayList<>();
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private NamespacedKey key;
    private double radius;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        radius = getConfig().getDouble("radius", 15);
        key = new NamespacedKey(this, "domain_item");
        getServer().getPluginManager().registerEvents(this, this);
        for (Player p : Bukkit.getOnlinePlayers()) restore(p);
    }

    @Override
    public void onDisable() {
        for (Duel d : new ArrayList<>(duels)) {
            duels.remove(d);
            d.task.cancel();
            restoreIfOnline(d.a);
            restoreIfOnline(d.b);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (args.length == 0) return false;
        switch (args[0].toLowerCase()) {
            case "give" -> {
                Player t = args.length > 1 ? Bukkit.getPlayerExact(args[1])
                        : sender instanceof Player p ? p : null;
                if (t == null) { sender.sendMessage("Player not found."); return true; }
                ItemStack item = new ItemStack(Material.NETHER_STAR);
                ItemMeta meta = item.getItemMeta();
                meta.displayName(Component.text("Domain Expansion", NamedTextColor.DARK_PURPLE));
                meta.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
                item.setItemMeta(meta);
                t.getInventory().addItem(item);
            }
            case "setkit" -> {
                if (!(sender instanceof Player p) || duelOf(p.getUniqueId()) != null) return true;
                YamlConfiguration y = new YamlConfiguration();
                y.set("items", encode(p.getInventory().getContents()));
                save(y, new File(getDataFolder(), "kit.yml"));
                sender.sendMessage("Kit saved from your current inventory.");
            }
            case "end" -> {
                for (Duel d : new ArrayList<>(duels)) end(d, "Domain closed by an admin.");
            }
            default -> { return false; }
        }
        return true;
    }

    // ---------- start / end ----------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTag(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player user) || !(e.getEntity() instanceof Player target)) return;
        ItemStack hand = user.getInventory().getItemInMainHand();
        if (!hand.hasItemMeta() || !hand.getItemMeta().getPersistentDataContainer().has(key)) return;
        e.setCancelled(true);
        if (!user.hasPermission("domain.use")) return;
        long now = System.currentTimeMillis();
        if (cooldowns.getOrDefault(user.getUniqueId(), 0L) > now) {
            user.sendMessage("Your domain is on cooldown.");
            return;
        }
        if (!canDuel(user) || !canDuel(target)) return;
        for (Duel d : duels) {
            if (d.center.getWorld().equals(user.getWorld())
                    && d.center.distance(user.getLocation()) < radius * 2 + 2) {
                user.sendMessage("Too close to another domain.");
                return;
            }
        }
        cooldowns.put(user.getUniqueId(), now + getConfig().getLong("cooldown-seconds") * 1000);
        // Wait one tick so we don't swap inventories in the middle of an attack
        Bukkit.getScheduler().runTask(this, () -> start(user, target));
    }

    private boolean canDuel(Player p) {
        return p.isOnline() && !p.isDead() && duelOf(p.getUniqueId()) == null
                && !file(p.getUniqueId()).exists()
                && (p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE);
    }

    private void start(Player a, Player b) {
        if (!canDuel(a) || !canDuel(b) || !a.getWorld().equals(b.getWorld())) return;
        Duel d = new Duel();
        d.a = a.getUniqueId();
        d.b = b.getUniqueId();
        d.center = a.getLocation();
        if (!stash(a)) return;
        if (!stash(b)) { restore(a); return; }
        duels.add(d);
        ItemStack[] kit = kit();
        for (Player p : List.of(a, b)) {
            p.leaveVehicle();
            p.getInventory().setContents(Arrays.stream(kit)
                    .map(i -> i == null ? null : i.clone()).toArray(ItemStack[]::new));
            p.setFoodLevel(20);
            p.sendMessage(Component.text("DOMAIN EXPANSION!", NamedTextColor.DARK_PURPLE));
            p.playSound(p.getLocation(), Sound.ENTITY_WITHER_SPAWN, 1f, 0.7f);
        }
        d.task = Bukkit.getScheduler().runTaskTimer(this, () -> tick(d), 1L, 2L);
    }

    private void end(Duel d, String message) {
        if (!duels.remove(d)) return;
        d.task.cancel();
        for (UUID id : List.of(d.a, d.b)) {
            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;
            p.sendMessage(message);
            restore(p);
        }
    }

    // ---------- saving inventories ----------

    private File file(UUID id) { return new File(getDataFolder(), "saves/" + id + ".yml"); }

    private String encode(ItemStack[] items) {
        return Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(items));
    }

    private ItemStack[] decode(String s) {
        if (s == null) return new ItemStack[0];
        return ItemStack.deserializeItemsFromBytes(Base64.getDecoder().decode(s));
    }

    private boolean save(YamlConfiguration y, File f) {
        try { y.save(f); return true; }
        catch (IOException ex) { getLogger().severe("Could not save " + f + ": " + ex); return false; }
    }

    /** Opens the Ranked SMP extra inventory, or returns null if the player has none. */
    private Inventory openExtra(Player p) {
        String cmd = getConfig().getString("extra-inventory-command", "");
        if (cmd.isBlank()) return null;
        p.closeInventory();
        p.performCommand(cmd);
        InventoryType type = p.getOpenInventory().getTopInventory().getType();
        if (type == InventoryType.CRAFTING || type == InventoryType.CREATIVE) return null;
        return p.getOpenInventory().getTopInventory();
    }

    /** Writes everything to disk FIRST, then empties the extra inventory and main inventory. */
    private boolean stash(Player p) {
        p.closeInventory();
        Inventory extra = openExtra(p);
        ItemStack[] extraItems = new ItemStack[extra == null ? 0 : extra.getSize()];
        List<String> ignore = getConfig().getStringList("extra-inventory-ignore");
        for (int i = 0; i < extraItems.length; i++) {
            ItemStack item = extra.getItem(i);
            if (item != null && !item.isEmpty() && !ignore.contains(item.getType().name()))
                extraItems[i] = item.clone();
        }
        YamlConfiguration y = new YamlConfiguration();
        y.set("main", encode(p.getInventory().getContents()));
        if (extra != null) y.set("extra", encode(extraItems));
        if (!save(y, file(p.getUniqueId()))) { p.closeInventory(); return false; }
        for (int i = 0; i < extraItems.length; i++)
            if (extraItems[i] != null) extra.setItem(i, null);
        p.closeInventory(); // closing makes Ranked SMP save the now-empty menu
        p.getInventory().clear();
        return true;
    }

    private void restoreIfOnline(UUID id) {
        Player p = Bukkit.getPlayer(id);
        if (p != null) restore(p);
    }

    private void restore(Player p) {
        File f = file(p.getUniqueId());
        if (!f.exists() || p.isDead()) return; // dead players get it on respawn
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
        p.setItemOnCursor(null);
        p.closeInventory();
        p.getInventory().setContents(decode(y.getString("main")));
        List<ItemStack> leftover = new ArrayList<>();
        ItemStack[] saved = decode(y.getString("extra"));
        if (saved.length > 0) {
            Inventory extra = openExtra(p);
            for (int i = 0; i < saved.length; i++) {
                if (saved[i] == null || saved[i].isEmpty()) continue;
                if (extra != null && i < extra.getSize()
                        && (extra.getItem(i) == null || extra.getItem(i).isEmpty())) extra.setItem(i, saved[i]);
                else leftover.add(saved[i]);
            }
            p.closeInventory();
        }
        // If their rank changed and the menu shrank, give or drop the rest
        for (ItemStack item : leftover)
            p.getInventory().addItem(item).values()
                    .forEach(rest -> p.getWorld().dropItemNaturally(p.getLocation(), rest));
        f.delete();
    }

    private List<ItemStack> originals(UUID id) {
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file(id));
        List<ItemStack> all = new ArrayList<>();
        for (String part : List.of("main", "extra"))
            for (ItemStack i : decode(y.getString(part)))
                if (i != null && !i.isEmpty()
                        && i.getEnchantmentLevel(Enchantment.VANISHING_CURSE) == 0) all.add(i);
        return all;
    }

    private ItemStack[] kit() {
        File f = new File(getDataFolder(), "kit.yml");
        if (f.exists()) return decode(YamlConfiguration.loadConfiguration(f).getString("items"));
        ItemStack[] k = new ItemStack[41];
        ItemStack sword = new ItemStack(Material.DIAMOND_SWORD);
        sword.addEnchantment(Enchantment.SHARPNESS, 3);
        k[0] = sword;
        k[1] = new ItemStack(Material.BOW);
        k[2] = new ItemStack(Material.GOLDEN_APPLE, 6);
        k[3] = new ItemStack(Material.COOKED_BEEF, 32);
        k[9] = new ItemStack(Material.ARROW, 32);
        k[36] = new ItemStack(Material.DIAMOND_BOOTS);
        k[37] = new ItemStack(Material.DIAMOND_LEGGINGS);
        k[38] = new ItemStack(Material.DIAMOND_CHESTPLATE);
        k[39] = new ItemStack(Material.DIAMOND_HELMET);
        k[40] = new ItemStack(Material.SHIELD);
        return k;
    }

    // ---------- the domain ----------

    private Duel duelOf(UUID id) {
        return duels.stream().filter(d -> d.has(id)).findFirst().orElse(null);
    }

    private boolean inside(Duel d, Location l) {
        return l.getWorld().equals(d.center.getWorld()) && l.distanceSquared(d.center) <= radius * radius;
    }

    private Duel duelAt(Location l) {
        return duels.stream().filter(d -> inside(d, l)).findFirst().orElse(null);
    }

    private Location safe(Location l) {
        Location s = l.clone();
        while (s.getY() < s.getWorld().getMaxHeight()
                && (!s.getBlock().isPassable() || !s.clone().add(0, 1, 0).getBlock().isPassable()))
            s.add(0, 1, 0);
        return s;
    }

    private void tick(Duel d) {
        d.ticks += 2;
        if (d.ticks >= getConfig().getInt("time-limit-seconds", 300) * 20) {
            end(d, "Time's up. Draw!");
            return;
        }
        for (UUID id : List.of(d.a, d.b)) {
            Player p = Bukkit.getPlayer(id);
            if (p == null || p.isDead() || inside(d, p.getLocation())) continue;
            Location back = d.center.clone();
            if (p.getWorld().equals(d.center.getWorld()))
                back.add(p.getLocation().toVector().subtract(d.center.toVector())
                        .normalize().multiply(radius - 1.5));
            back.setDirection(p.getLocation().getDirection());
            p.teleport(safe(back));
        }
        for (Entity en : d.center.getWorld().getNearbyEntities(d.center, radius, radius, radius)) {
            if (!inside(d, en.getLocation()) || d.has(en.getUniqueId())) continue;
            if (en instanceof Projectile pr) {
                if (!(pr.getShooter() instanceof Player s && d.has(s.getUniqueId()))) pr.remove();
            } else if (en instanceof AreaEffectCloud || en instanceof TNTPrimed) {
                en.remove();
            } else if (en instanceof LivingEntity && !(en instanceof ArmorStand) || en instanceof Vehicle) {
                org.bukkit.util.Vector dir = en.getLocation().toVector().subtract(d.center.toVector()).setY(0);
                if (dir.lengthSquared() < 0.01) dir.setX(1);
                Location out = d.center.clone().add(dir.normalize().multiply(radius + 2));
                out.setY(en.getLocation().getY());
                en.leaveVehicle();
                en.eject();
                en.teleport(safe(out));
            }
        }
        if (d.ticks % 10 == 0) {
            for (int i = 0; i < 200; i++) {
                double y = 1 - 2 * (i + 0.5) / 200, r = Math.sqrt(1 - y * y), t = i * 2.39996;
                d.center.getWorld().spawnParticle(Particle.WITCH, d.center.clone()
                        .add(Math.cos(t) * r * radius, y * radius, Math.sin(t) * r * radius), 1);
            }
        }
    }

    // ---------- death / quit ----------

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent e) {
        Player loser = e.getPlayer();
        Duel d = duelOf(loser.getUniqueId());
        if (d == null) {
            // died before their own items were handed back: never drop kit items
            if (file(loser.getUniqueId()).exists()) e.getDrops().clear();
            return;
        }
        duels.remove(d);
        d.task.cancel();
        e.setKeepInventory(false);
        e.getDrops().clear(); // kit vanishes
        e.getDrops().addAll(originals(loser.getUniqueId()));
        file(loser.getUniqueId()).delete();
        UUID winner = d.a.equals(loser.getUniqueId()) ? d.b : d.a;
        // next tick, so a Ranked SMP rank swap happens first
        Bukkit.getScheduler().runTask(this, () -> restoreIfOnline(winner));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        Duel d = duelOf(p.getUniqueId());
        if (d == null || Bukkit.isStopping()) return;
        // Logging out = losing: original items drop, kit is deleted
        originals(p.getUniqueId()).forEach(i -> p.getWorld().dropItemNaturally(p.getLocation(), i));
        p.getInventory().clear();
        p.setItemOnCursor(null);
        file(p.getUniqueId()).delete();
        duels.remove(d);
        d.task.cancel();
        restoreIfOnline(d.a.equals(p.getUniqueId()) ? d.b : d.a);
    }

    // crash recovery
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline() && duelOf(p.getUniqueId()) == null) restore(p);
        }, 40L);
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Bukkit.getScheduler().runTask(this, () -> {
            if (duelOf(e.getPlayer().getUniqueId()) == null) restore(e.getPlayer());
        });
    }

    // ---------- protection / anti-dupe ----------

    private boolean fighting(Entity en) { return duelOf(en.getUniqueId()) != null; }

    @EventHandler(ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        Entity source = e.getDamageSource().getCausingEntity();
        if (source == null) return;
        Duel victim = duelOf(e.getEntity().getUniqueId());
        Duel attacker = duelOf(source.getUniqueId());
        if (victim != attacker) e.setCancelled(true);
    }

    @EventHandler public void onCommandUse(PlayerCommandPreprocessEvent e) {
        if (fighting(e.getPlayer()) && !e.getPlayer().hasPermission("domain.admin")) {
            e.setCancelled(true);
            e.getPlayer().sendMessage("No commands inside a domain.");
        } else if (fighting(e.getPlayer()) && !e.getMessage().startsWith("/domain")) {
            e.setCancelled(true); // admins too: stops /ei and /ec during a duel
        }
    }

    @EventHandler public void onDrop(PlayerDropItemEvent e) {
        if (fighting(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler public void onPickup(EntityPickupItemEvent e) {
        if (fighting(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler public void onUse(PlayerInteractEvent e) {
        if (fighting(e.getPlayer())) e.setUseInteractedBlock(Event.Result.DENY);
    }

    @EventHandler public void onUseEntity(PlayerInteractEntityEvent e) {
        if (fighting(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler public void onUseStand(PlayerArmorStandManipulateEvent e) {
        if (fighting(e.getPlayer())) e.setCancelled(true);
    }

    @EventHandler public void onTeleport(PlayerTeleportEvent e) {
        Duel own = duelOf(e.getPlayer().getUniqueId());
        if (own != null ? !inside(own, e.getTo()) : duelAt(e.getTo()) != null) e.setCancelled(true);
    }

    @EventHandler public void onBreak(BlockBreakEvent e) {
        if (fighting(e.getPlayer()) || duelAt(e.getBlock().getLocation()) != null) e.setCancelled(true);
    }

    @EventHandler public void onPlace(BlockPlaceEvent e) {
        if (fighting(e.getPlayer()) || duelAt(e.getBlock().getLocation()) != null) e.setCancelled(true);
    }

    @EventHandler public void onBucket(PlayerBucketEmptyEvent e) {
        if (fighting(e.getPlayer()) || duelAt(e.getBlock().getLocation()) != null) e.setCancelled(true);
    }

    @EventHandler public void onPlaceEntity(org.bukkit.event.entity.EntityPlaceEvent e) {
        if (duelAt(e.getEntity().getLocation()) != null) e.setCancelled(true);
    }

    @EventHandler public void onSpawn(CreatureSpawnEvent e) {
        if (duelAt(e.getLocation()) != null) e.setCancelled(true);
    }

    @EventHandler public void onExplode(EntityExplodeEvent e) {
        e.blockList().removeIf(b -> duelAt(b.getLocation()) != null);
    }

    @EventHandler public void onBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(b -> duelAt(b.getLocation()) != null);
    }
}
