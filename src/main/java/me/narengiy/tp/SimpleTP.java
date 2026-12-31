package me.narengiy.tp;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public class SimpleTP extends JavaPlugin implements Listener {

    private static final long EXPIRE_MILLIS = 60_000;
    private static final long RTP_COOLDOWN = 30_000;
    private static final int RTP_MIN = 150, RTP_MAX = 1000, RTP_TRIES = 30;
    private static final Set<String> COMMANDS =
            Set.of("tpa", "tpahere", "tpaccept", "tpacancel", "tpadeny", "rtp", "rtpq");

    private record Request(UUID from, UUID to, boolean here, long created) {}

    // incoming requests: target -> (sender -> request), newest last
    private final Map<UUID, LinkedHashMap<UUID, Request>> incoming = new HashMap<>();
    private final Map<UUID, Long> rtpUsed = new HashMap<>();
    private final Set<UUID> searching = new HashSet<>();

    private static final class Menu implements InventoryHolder {
        private final Request request;
        private final boolean confirm; // true: the sender's menu
        private Inventory inventory;
        Menu(Request request, boolean confirm) { this.request = request; this.confirm = confirm; }
        @Override public Inventory getInventory() { return inventory; }
    }

    @Override
    public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
    }

    // make sure /tpa etc. run this plugin and not Essentials or other RTP plugins
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPreprocess(PlayerCommandPreprocessEvent e) {
        String message = e.getMessage().substring(1);
        String name = message.split(" ")[0];
        if (COMMANDS.contains(name.toLowerCase(Locale.ROOT))) {
            e.setMessage("/simpletp:" + name.toLowerCase(Locale.ROOT) + message.substring(name.length()));
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) return true;
        switch (command.getName()) {
            case "tpa" -> ask(p, args, false);
            case "tpahere" -> ask(p, args, true);
            case "tpaccept" -> answer(p, args);
            case "tpadeny" -> deny(p, args);
            case "tpacancel" -> cancel(p);
            case "rtp" -> openRtp(p);
            case "rtpq" -> queue(p);
            default -> { }
        }
        return true;
    }

    // ---------- tpa ----------

    private void ask(Player p, String[] args, boolean here) {
        if (args.length != 1) {
            msg(p, here ? "/tpahere <player>" : "/tpa <player>", NamedTextColor.RED);
            return;
        }
        Player target = getServer().getPlayerExact(args[0]);
        if (target == null || !p.canSee(target)) {
            msg(p, "Player not found.", NamedTextColor.RED);
            return;
        }
        if (target.equals(p)) {
            msg(p, "You can't teleport to yourself.", NamedTextColor.RED);
            return;
        }
        open(p, new Request(p.getUniqueId(), target.getUniqueId(), here, 0), true);
    }

    // newest request, or the one from the given player
    private Request find(Player p, String[] args) {
        Map<UUID, Request> map = incoming.get(p.getUniqueId());
        if (map == null) return null;
        map.values().removeIf(r -> System.currentTimeMillis() - r.created() > EXPIRE_MILLIS);
        Request found = null;
        for (Request r : map.values()) {
            Player from = getServer().getPlayer(r.from());
            if (from != null && (args.length == 0 || from.getName().equalsIgnoreCase(args[0]))) found = r;
        }
        return found;
    }

    private void answer(Player p, String[] args) {
        Request r = find(p, args);
        if (r == null) msg(p, "You have no teleport request.", NamedTextColor.RED);
        else open(p, r, false);
    }

    private void deny(Player p, String[] args) {
        Request r = find(p, args);
        if (r == null) {
            msg(p, "You have no teleport request.", NamedTextColor.RED);
            return;
        }
        incoming.get(p.getUniqueId()).remove(r.from());
        msg(p, "Request declined.", NamedTextColor.RED);
        Player from = getServer().getPlayer(r.from());
        if (from != null) msg(from, p.getName() + " declined your request.", NamedTextColor.RED);
    }

    private void cancel(Player p) {
        boolean removed = false;
        for (var map : incoming.values()) removed |= map.remove(p.getUniqueId()) != null;
        msg(p, removed ? "Request cancelled." : "You have no pending request.", NamedTextColor.RED);
    }

    private void send(Player from, Request draft) {
        Player to = getServer().getPlayer(draft.to());
        if (to == null) {
            msg(from, "Player is offline.", NamedTextColor.RED);
            return;
        }
        var map = incoming.computeIfAbsent(to.getUniqueId(), k -> new LinkedHashMap<>());
        Request old = map.get(from.getUniqueId());
        if (old != null && System.currentTimeMillis() - old.created() < 5000) {
            msg(from, "Please wait a few seconds.", NamedTextColor.RED);
            return;
        }
        map.remove(from.getUniqueId());
        map.put(from.getUniqueId(), new Request(from.getUniqueId(), to.getUniqueId(), draft.here(), System.currentTimeMillis()));
        msg(from, "Request sent to " + to.getName() + ".", NamedTextColor.GREEN);
        String what = draft.here() ? " wants you to teleport to them. " : " wants to teleport to you. ";
        to.sendMessage(Component.text(from.getName(), NamedTextColor.AQUA)
                .append(Component.text(what, NamedTextColor.GRAY))
                .append(Component.text("[ᴄʟɪᴄᴋ]", NamedTextColor.GREEN)
                        .clickEvent(ClickEvent.runCommand("/tpaccept " + from.getName()))));
        to.playSound(to.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1.5f);
    }

    private void accept(Player p, Request r) {
        var map = incoming.get(p.getUniqueId());
        Player from = getServer().getPlayer(r.from());
        if (from == null || map == null || map.get(r.from()) != r
                || System.currentTimeMillis() - r.created() > EXPIRE_MILLIS) {
            msg(p, "This request is no longer valid.", NamedTextColor.RED);
            return;
        }
        map.remove(r.from());
        Player mover = r.here() ? p : from;
        Player destination = r.here() ? from : p;
        if (destination.isDead() || mover.isDead()) return;
        mover.leaveVehicle();
        mover.teleportAsync(destination.getLocation()).thenAccept(ok -> {
            msg(mover, ok ? "Teleported." : "Teleport failed.", ok ? NamedTextColor.GREEN : NamedTextColor.RED);
        });
    }

    // ---------- menu ----------

    private void open(Player viewer, Request r, boolean confirm) {
        Player other = getServer().getPlayer(confirm ? r.to() : r.from());
        if (other == null) return;
        Menu menu = new Menu(r, confirm);
        menu.inventory = Bukkit.createInventory(menu, 27,
                Component.text(confirm ? "ᴄᴏɴꜰɪʀᴍ ʀᴇǫᴜᴇꜱᴛ" : "ᴀᴄᴄᴇᴘᴛ ʀᴇǫᴜᴇꜱᴛ"));
        // does the viewer move, or the other player?
        boolean viewerMoves = confirm != r.here();
        String direction = viewerMoves ? "You to " + other.getName() : other.getName() + " to you";

        menu.inventory.setItem(10, item(Material.RED_STAINED_GLASS_PANE,
                confirm ? "ᴄᴀɴᴄᴇʟ" : "ᴅᴇᴄʟɪɴᴇ", NamedTextColor.RED));
        menu.inventory.setItem(12, item(Material.GRASS_BLOCK, direction, NamedTextColor.WHITE));
        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) head.getItemMeta();
        meta.setOwningPlayer(other);
        meta.displayName(text(other.getName(), NamedTextColor.AQUA));
        head.setItemMeta(meta);
        menu.inventory.setItem(13, head);
        menu.inventory.setItem(14, item(Material.FEATHER, r.here() ? "ᴛᴘᴀʜᴇʀᴇ" : "ᴛᴘᴀ", NamedTextColor.WHITE));
        menu.inventory.setItem(16, item(Material.LIME_STAINED_GLASS_PANE, "ᴀᴄᴄᴇᴘᴛ", NamedTextColor.GREEN));
        viewer.openInventory(menu.inventory);
    }

    private ItemStack item(Material material, String name, NamedTextColor color) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(text(name, color));
        stack.setItemMeta(meta);
        return stack;
    }

    private Component text(String value, NamedTextColor color) {
        return Component.text(value, color).decoration(TextDecoration.ITALIC, false);
    }

    private void msg(Player p, String value, NamedTextColor color) {
        p.sendMessage(Component.text(value, color));
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClickedInventory() != e.getView().getTopInventory()) return;
        if (!e.isLeftClick() && !e.isRightClick()) return;
        int slot = e.getSlot();
        if (slot != 10 && slot != 16) return;
        if (e.getCurrentItem() == null) return;
        menu.inventory.clear(); // blocks a second click
        getServer().getScheduler().runTask(this, () -> {
            p.closeInventory();
            if (slot == 16) {
                if (menu.confirm) send(p, menu.request);
                else accept(p, menu.request);
            } else if (!menu.confirm) {
                Player from = getServer().getPlayer(menu.request.from());
                if (from != null) deny(p, new String[]{from.getName()});
            }
        });
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        incoming.remove(id);
        incoming.values().forEach(map -> map.remove(id));
        searching.remove(id);
        queue.remove(id);
    }

    // ---------- rtp ----------

    private static final class RtpMenu implements InventoryHolder {
        private Inventory inventory;
        @Override public Inventory getInventory() { return inventory; }
    }

    private final Set<UUID> queue = new LinkedHashSet<>();

    private void openRtp(Player p) {
        RtpMenu menu = new RtpMenu();
        menu.inventory = Bukkit.createInventory(menu, 27, Component.text("RTP"));
        menu.inventory.setItem(11, item(Material.GRASS_BLOCK, "Overworld", NamedTextColor.GREEN));
        menu.inventory.setItem(13, item(Material.NETHERRACK, "Nether", NamedTextColor.RED));
        menu.inventory.setItem(15, item(Material.END_STONE, "End", NamedTextColor.BLACK));
        p.openInventory(menu.inventory);
    }

    @EventHandler
    public void onRtpClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof RtpMenu)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClickedInventory() != e.getView().getTopInventory()) return;
        World.Environment env = switch (e.getSlot()) {
            case 11 -> World.Environment.NORMAL;
            case 13 -> World.Environment.NETHER;
            case 15 -> World.Environment.THE_END;
            default -> null;
        };
        if (env == null) return;
        getServer().getScheduler().runTask(this, () -> {
            p.closeInventory();
            rtp(p, env);
        });
    }

    @EventHandler
    public void onRtpDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof RtpMenu) e.setCancelled(true);
    }

    private World world(World.Environment env) {
        return getServer().getWorlds().stream().filter(w -> w.getEnvironment() == env).findFirst().orElse(null);
    }

    private boolean cooling(Player p) {
        long left = rtpUsed.getOrDefault(p.getUniqueId(), 0L) + RTP_COOLDOWN - System.currentTimeMillis();
        if (left > 0) msg(p, "Wait " + (left / 1000 + 1) + " seconds.", NamedTextColor.RED);
        return left > 0;
    }

    private void rtp(Player p, World.Environment env) {
        World world = world(env);
        if (world == null) {
            msg(p, "That world is not available.", NamedTextColor.RED);
            return;
        }
        if (cooling(p) || !searching.add(p.getUniqueId())) return;
        queue.remove(p.getUniqueId());
        msg(p, "Searching for a safe place...", NamedTextColor.GRAY);

        Location center = p.getWorld() == world ? p.getLocation() : world.getSpawnLocation();
        int min = RTP_MIN, max = RTP_MAX;
        if (env == World.Environment.THE_END) {
            // 150-1000 around the main island is only void, outer islands start further out
            center = new Location(world, 0, 0, 0);
            min = 1000;
            max = 2000;
        }
        findSpot(world, center.getX(), center.getZ(), min, max, 0, spot -> {
            searching.remove(p.getUniqueId());
            if (!p.isOnline() || p.isDead()) return;
            if (spot == null) msg(p, "No safe place found, try again.", NamedTextColor.RED);
            else move(p, spot);
        });
    }

    private void move(Player p, Location spot) {
        p.leaveVehicle();
        p.setFallDistance(0);
        p.teleportAsync(spot).thenAccept(ok -> {
            if (!ok) return;
            rtpUsed.put(p.getUniqueId(), System.currentTimeMillis());
            msg(p, "Teleported to " + spot.getBlockX() + ", " + spot.getBlockY() + ", " + spot.getBlockZ(),
                    NamedTextColor.GREEN);
        });
    }

    // looks for a safe place between min and max blocks from the center
    private void findSpot(World world, double cx, double cz, int min, int max, int tries,
                          java.util.function.Consumer<Location> done) {
        if (tries >= RTP_TRIES) {
            done.accept(null);
            return;
        }
        ThreadLocalRandom random = ThreadLocalRandom.current();
        double angle = random.nextDouble(Math.PI * 2);
        double distance = Math.sqrt(random.nextDouble((double) min * min, (double) max * max));
        int x = (int) Math.floor(cx + Math.cos(angle) * distance);
        int z = (int) Math.floor(cz + Math.sin(angle) * distance);

        world.getChunkAtAsync(x >> 4, z >> 4).thenAccept(chunk ->
                getServer().getScheduler().runTask(this, () -> {
                    Block ground = ground(world, x, z);
                    if (ground == null || !world.getWorldBorder().isInside(ground.getLocation())) {
                        findSpot(world, cx, cz, min, max, tries + 1, done);
                    } else {
                        done.accept(ground.getLocation().add(0.5, 1, 0.5));
                    }
                }));
    }

    private Block ground(World world, int x, int z) {
        if (world.getEnvironment() != World.Environment.NETHER) {
            Block top = world.getHighestBlockAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
            return safe(top) ? top : null;
        }
        for (int y = 100; y > 31; y--) { // below the bedrock roof, above the lava sea
            Block block = world.getBlockAt(x, y, z);
            if (safe(block)) return block;
        }
        return null;
    }

    // ---------- rtp queue ----------

    private void queue(Player p) {
        UUID id = p.getUniqueId();
        if (queue.remove(id)) {
            msg(p, "You left the RTP queue.", NamedTextColor.RED);
            return;
        }
        if (cooling(p) || searching.contains(id)) return;
        queue.add(id);
        if (queue.size() < 2) {
            msg(p, "Waiting for another player... /rtpq to leave.", NamedTextColor.GREEN);
            getServer().broadcast(Component.text(p.getName() + " is waiting in the RTP queue. /rtpq to fight!",
                    NamedTextColor.YELLOW));
            return;
        }
        Iterator<UUID> it = queue.iterator();
        Player first = getServer().getPlayer(it.next());
        Player second = getServer().getPlayer(it.next());
        queue.clear();
        World world = world(World.Environment.NORMAL);
        if (first == null || second == null || world == null) return;
        searching.add(first.getUniqueId());
        searching.add(second.getUniqueId());
        msg(first, "Opponent found: " + second.getName(), NamedTextColor.GOLD);
        msg(second, "Opponent found: " + first.getName(), NamedTextColor.GOLD);

        Location center = world.getSpawnLocation();
        Runnable fail = () -> {
            searching.remove(first.getUniqueId());
            searching.remove(second.getUniqueId());
            for (Player player : List.of(first, second)) {
                if (player.isOnline()) msg(player, "Match cancelled, try /rtpq again.", NamedTextColor.RED);
            }
        };
        findSpot(world, center.getX(), center.getZ(), RTP_MIN, RTP_MAX, 0, a -> {
            if (a == null) {
                fail.run();
                return;
            }
            findSpot(world, a.getX(), a.getZ(), 10, 25, 0, b -> {
                if (b == null || !first.isOnline() || !second.isOnline() || first.isDead() || second.isDead()) {
                    fail.run();
                    return;
                }
                searching.remove(first.getUniqueId());
                searching.remove(second.getUniqueId());
                move(first, a);
                move(second, b);
            });
        });
    }

    private boolean safe(Block ground) {
        Material type = ground.getType();
        if (!type.isSolid() || type == Material.MAGMA_BLOCK || type == Material.CACTUS
                || type == Material.CAMPFIRE || type == Material.SOUL_CAMPFIRE
                || type == Material.POINTED_DRIPSTONE) return false;
        for (int up = 1; up <= 2; up++) {
            Block above = ground.getRelative(0, up, 0);
            if (!above.isPassable() || above.isLiquid() || above.getType() == Material.POWDER_SNOW
                    || above.getType() == Material.FIRE || above.getType() == Material.SWEET_BERRY_BUSH) return false;
        }
        return true;
    }
}
