package dev.vbc;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.lang.reflect.Method;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * VexBot Control - a menu + keybind layer for the VexBot Paper plugin.
 * It never touches VexBot internals: every action is a real /vexbot command
 * that is dispatched exactly as if you typed it.
 */
public final class VBC extends JavaPlugin implements Listener, TabExecutor {

    static VBC I;
    final Map<String, Act> acts = new LinkedHashMap<>();
    final Map<UUID, Consumer<String>> prompts = new HashMap<>();
    final Set<UUID> keysOff = new HashSet<>();
    final Map<UUID, Long> lastSneak = new HashMap<>();
    final Map<String, Boolean> toggleState = new HashMap<>();
    Store store;

    // ------------------------------------------------------------------ model

    record Act(String id, String name, String category, String description,
               String on, String off, boolean verified, List<String> params) {
        static final Pattern P = Pattern.compile("\\{(\\w+)}");

        static Act of(String id, String name, String cat, String desc, String on, String off, boolean ver) {
            LinkedHashSet<String> ps = new LinkedHashSet<>();
            for (String t : new String[]{on, off}) {
                if (t == null) continue;
                Matcher m = P.matcher(t);
                while (m.find()) ps.add(m.group(1));
            }
            return new Act(id, name, cat, desc, on, off, ver, List.copyOf(ps));
        }

        boolean toggleable() { return off != null && !off.isBlank(); }

        String render(String tpl, Map<String, String> args) {
            Matcher m = P.matcher(tpl);
            StringBuilder sb = new StringBuilder();
            while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(args.getOrDefault(m.group(1), "")));
            m.appendTail(sb);
            return sb.toString().trim().replaceAll("\\s+", " ");
        }
    }

    enum Trig {
        F("Swap hand (F)"), SHIFT_F("Shift + F"), Q("Drop (Q)"), SHIFT_Q("Shift + Q"), DOUBLE_SNEAK("Double-tap Sneak");
        final String label;
        Trig(String l) { label = l; }
    }

    static final class Binding {
        String id = UUID.randomUUID().toString().substring(0, 8);
        Trig trigger = Trig.F;
        String act = "";
        Map<String, String> args = new LinkedHashMap<>();
        boolean toggle;
        boolean enabled = true;

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id); m.put("trigger", trigger.name()); m.put("act", act);
            m.put("args", new LinkedHashMap<>(args)); m.put("toggle", toggle); m.put("enabled", enabled);
            return m;
        }

        static Binding from(Map<?, ?> m) {
            Binding b = new Binding();
            b.id = String.valueOf(m.get("id"));
            try { b.trigger = Trig.valueOf(String.valueOf(m.get("trigger"))); } catch (Exception e) { b.trigger = Trig.F; }
            b.act = String.valueOf(m.get("act"));
            Object ar = m.get("args");
            if (ar instanceof Map<?, ?> am) for (Map.Entry<?, ?> en : am.entrySet())
                b.args.put(String.valueOf(en.getKey()), String.valueOf(en.getValue()));
            b.toggle = Boolean.parseBoolean(String.valueOf(m.get("toggle")));
            b.enabled = !"false".equals(String.valueOf(m.get("enabled")));
            return b;
        }

        Binding copy() { return from(toMap()); }
    }

    static final class Store {
        final File f;
        final YamlConfiguration y;

        Store(File f) { this.f = f; this.y = YamlConfiguration.loadConfiguration(f); }

        void save() {
            try { y.save(f); } catch (Exception e) { I.getLogger().warning("Could not save data.yml: " + e.getMessage()); }
        }

        List<String> list(String path) { return new ArrayList<>(y.getStringList(path)); }

        void setList(String path, List<String> l) { y.set(path, l); save(); }

        boolean runAsConsole() { return y.getBoolean("runAsConsole", false); }

        List<Binding> bindings(UUID u) {
            List<Binding> out = new ArrayList<>();
            for (Map<?, ?> m : y.getMapList("players." + u + ".bindings")) out.add(Binding.from(m));
            return out;
        }

        void setBindings(UUID u, List<Binding> l) {
            y.set("players." + u + ".bindings", l.stream().map(Binding::toMap).toList());
            save();
        }

        Set<String> profiles(UUID u) {
            ConfigurationSection s = y.getConfigurationSection("players." + u + ".profiles");
            return s == null ? new TreeSet<>() : new TreeSet<>(s.getKeys(false));
        }

        void saveProfile(UUID u, String name, List<Binding> l) {
            y.set("players." + u + ".profiles." + name, l.stream().map(Binding::toMap).toList());
            save();
        }

        List<Binding> loadProfile(UUID u, String name) {
            List<Binding> out = new ArrayList<>();
            for (Map<?, ?> m : y.getMapList("players." + u + ".profiles." + name)) out.add(Binding.from(m));
            return out;
        }

        void deleteProfile(UUID u, String name) { y.set("players." + u + ".profiles." + name, null); save(); }
    }

    // ----------------------------------------------------------------- plugin

    @Override
    public void onEnable() {
        I = this;
        getDataFolder().mkdirs();
        if (!new File(getDataFolder(), "actions.yml").exists()) saveResource("actions.yml", false);
        loadActs();
        store = new Store(new File(getDataFolder(), "data.yml"));
        getServer().getPluginManager().registerEvents(this, this);
        var cmd = getCommand("vbc");
        if (cmd != null) { cmd.setExecutor(this); cmd.setTabCompleter(this); }
        if (getServer().getPluginManager().getPlugin("VexBot") == null)
            getLogger().warning("VexBot plugin not found - menus will open but commands will not work.");
        getLogger().info("Loaded " + acts.size() + " actions.");
    }

    void loadActs() {
        acts.clear();
        YamlConfiguration y = YamlConfiguration.loadConfiguration(new File(getDataFolder(), "actions.yml"));
        ConfigurationSection s = y.getConfigurationSection("actions");
        if (s == null) return;
        for (String id : s.getKeys(false)) {
            ConfigurationSection c = s.getConfigurationSection(id);
            if (c == null) continue;
            String on = c.getString("on");
            if (on == null || on.isBlank()) continue;
            acts.put(id, Act.of(id, c.getString("name", id), c.getString("category", "Other"),
                    c.getString("description", ""), on, c.getString("off"), c.getBoolean("verified", false)));
        }
    }

    // --------------------------------------------------------------- commands

    @Override
    public boolean onCommand(CommandSender s, Command c, String l, String[] a) {
        if (a.length == 0) {
            if (s instanceof Player p) home(p); else s.sendMessage("VexBot Control menus are for players.");
            return true;
        }
        switch (a[0].toLowerCase()) {
            case "reload" -> { loadActs(); s.sendMessage("[VBC] Reloaded " + acts.size() + " actions."); }
            case "keys" -> {
                if (!(s instanceof Player p)) return true;
                boolean off = a.length > 1 ? a[1].equalsIgnoreCase("off") : !keysOff.contains(p.getUniqueId());
                if (off) keysOff.add(p.getUniqueId()); else keysOff.remove(p.getUniqueId());
                p.sendMessage("[VBC] Keybinds " + (off ? "disabled" : "enabled") + " for you.");
            }
            case "runas" -> {
                if (a.length < 2) { s.sendMessage("[VBC] Usage: /vbc runas <player|console>"); return true; }
                store.y.set("runAsConsole", a[1].equalsIgnoreCase("console"));
                store.save();
                s.sendMessage("[VBC] Commands now run as " + (store.runAsConsole() ? "console" : "the clicking player") + ".");
            }
            case "run" -> {
                if (!(s instanceof Player p)) return true;
                Act ac = a.length > 1 ? acts.get(a[1]) : null;
                if (ac == null) { s.sendMessage("[VBC] Usage: /vbc run <actionId> [args...]  (ids are in actions.yml)"); return true; }
                Map<String, String> args = new HashMap<>();
                for (int i = 0; i < ac.params().size(); i++)
                    if (a.length > 2 + i) args.put(ac.params().get(i), clean(a[2 + i]));
                if (args.size() < ac.params().size()) { s.sendMessage("[VBC] Needs: " + String.join(" ", ac.params())); return true; }
                exec(p, ac, args, true);
            }
            default -> s.sendMessage("[VBC] /vbc | keys [on|off] | run <id> [args] | runas <player|console> | reload");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        if (a.length == 1) return List.of("keys", "run", "runas", "reload");
        if (a.length == 2 && a[0].equalsIgnoreCase("run")) return new ArrayList<>(acts.keySet());
        if (a.length == 2 && a[0].equalsIgnoreCase("runas")) return List.of("player", "console");
        return List.of();
    }

    // ---------------------------------------------------------------- running

    static String clean(String v) {
        String t = v.replaceAll("[\\r\\n\\t]", " ").trim();
        while (t.startsWith("/")) t = t.substring(1);
        return t.length() > 64 ? t.substring(0, 64) : t;
    }

    void exec(Player p, Act a, Map<String, String> args, boolean on) {
        String tpl = on ? a.on() : a.off();
        if (tpl == null || tpl.isBlank()) { p.sendMessage(Component.text("[VBC] That action has no OFF command.", NamedTextColor.RED)); return; }
        runCmd(p, a.render(tpl, args).replace("@me", p.getName()));
        if (a.toggleable()) { store.y.set("state." + a.id(), on); store.save(); }
    }

    void runCmd(Player p, String cmd) {
        if (cmd.startsWith("/")) cmd = cmd.substring(1);
        boolean ok = store.runAsConsole() ? Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd) : Bukkit.dispatchCommand(p, cmd);
        p.sendMessage(Component.text("[VBC] /" + cmd + (ok ? "" : "   (not recognised, or you lack permission)"),
                ok ? NamedTextColor.GRAY : NamedTextColor.RED));
    }

    @SuppressWarnings("unchecked")
    List<String> liveBots() {
        try {
            Plugin vb = Bukkit.getPluginManager().getPlugin("VexBot");
            if (vb == null) return List.of();
            Class<?> api = Class.forName("vexbot.api.VexBotApi", true, vb.getClass().getClassLoader());
            Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
            for (Method m : api.getMethods()) {
                if (m.getName().equals("listBots") && m.getParameterCount() == 1) {
                    Object r = m.invoke(null, server);
                    if (r instanceof Collection<?> col) {
                        List<String> out = new ArrayList<>();
                        for (Object o : col) if (o instanceof String str) out.add(str);
                        return out;
                    }
                }
            }
        } catch (Throwable ignored) { }
        return List.of();
    }

    List<String> knownBots() {
        TreeSet<String> s = new TreeSet<>(liveBots());
        s.addAll(store.list("bots"));
        return new ArrayList<>(s);
    }

    List<String> knownTeams() { return new ArrayList<>(new TreeSet<>(store.list("teams"))); }

    // ------------------------------------------------------------- chat input

    void later(Runnable r) { Bukkit.getScheduler().runTask(this, r); }

    void ask(Player p, String msg, Consumer<String> cb) {
        later(() -> {
            p.closeInventory();
            p.sendMessage(Component.text("[VBC] " + msg + "  (type cancel to abort)", NamedTextColor.LIGHT_PURPLE));
            prompts.put(p.getUniqueId(), cb);
        });
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncChatEvent e) {
        Consumer<String> cb = prompts.remove(e.getPlayer().getUniqueId());
        if (cb == null) return;
        e.setCancelled(true);
        String t = PlainTextComponentSerializer.plainText().serialize(e.message()).trim();
        Player p = e.getPlayer();
        later(() -> {
            if (t.isEmpty() || t.equalsIgnoreCase("cancel")) p.sendMessage(Component.text("[VBC] Cancelled.", NamedTextColor.GRAY));
            else cb.accept(t);
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) { prompts.remove(e.getPlayer().getUniqueId()); lastSneak.remove(e.getPlayer().getUniqueId()); }

    String hint(String param) {
        return switch (param) {
            case "team" -> knownTeams().isEmpty() ? "" : " (known: " + String.join(", ", knownTeams()) + ")";
            case "bot" -> knownBots().isEmpty() ? "" : " (known: " + String.join(", ", knownBots()) + ")";
            case "player" -> " (@me = yourself)";
            case "pos" -> " (x y z, for example 100 64 -20, or ~ ~ ~)";
            case "formation" -> " (NONE COLUMN LINE ROWS TRIANGLE GRID SQUARE CIRCLE HEXAGON WALL)";
            default -> "";
        };
    }

    void collect(Player p, Act a, Map<String, String> pre, Consumer<Map<String, String>> done) {
        Map<String, String> args = new LinkedHashMap<>(pre);
        Iterator<String> it = a.params().iterator();
        new Object() {
            void next() {
                while (it.hasNext()) {
                    String k = it.next();
                    if (args.containsKey(k)) continue;
                    ask(p, "Enter " + k + hint(k) + " for \"" + a.name() + "\"", v -> { args.put(k, clean(v)); next(); });
                    return;
                }
                done.accept(args);
            }
        }.next();
    }

    // -------------------------------------------------------------- GUI engine

    static ItemStack item(Material m, String name, NamedTextColor c, String... lore) {
        ItemStack s = new ItemStack(m);
        ItemMeta im = s.getItemMeta();
        im.displayName(Component.text(name, c).decoration(TextDecoration.ITALIC, false));
        List<Component> l = new ArrayList<>();
        for (String x : lore) l.add(Component.text(x, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
        im.lore(l);
        s.setItemMeta(im);
        return s;
    }

    abstract static class Menu implements InventoryHolder {
        final Inventory inv;
        final Map<Integer, Consumer<InventoryClickEvent>> handlers = new HashMap<>();

        Menu(int rows, String title) { inv = Bukkit.createInventory(this, rows * 9, Component.text(title)); }

        @Override public Inventory getInventory() { return inv; }

        void set(int slot, ItemStack it, Consumer<InventoryClickEvent> c) {
            inv.setItem(slot, it);
            if (c != null) handlers.put(slot, c); else handlers.remove(slot);
        }

        abstract void build(Player p);

        void refresh(Player p) { inv.clear(); handlers.clear(); build(p); }

        void open(Player p) { later0(() -> { refresh(p); p.openInventory(inv); }); }

        static void later0(Runnable r) { Bukkit.getScheduler().runTask(I, r); }
    }

    record E(ItemStack item, Consumer<InventoryClickEvent> click) { }

    static final class ListMenu extends Menu {
        final Supplier<List<E>> src;
        final Runnable back;
        final List<E> tools;
        int page;

        ListMenu(String title, Supplier<List<E>> src, Runnable back, List<E> tools) {
            super(6, title);
            this.src = src; this.back = back; this.tools = tools;
        }

        @Override
        void build(Player p) {
            List<E> all = src.get();
            int pages = Math.max(1, (all.size() + 44) / 45);
            if (page >= pages) page = pages - 1;
            for (int i = 0; i < 45; i++) {
                int idx = page * 45 + i;
                if (idx < all.size()) set(i, all.get(idx).item(), all.get(idx).click());
            }
            if (page > 0) set(45, item(Material.ARROW, "Previous page", NamedTextColor.WHITE), e -> { page--; refresh(p); });
            if (page < pages - 1) set(53, item(Material.ARROW, "Next page", NamedTextColor.WHITE), e -> { page++; refresh(p); });
            set(49, item(Material.BARRIER, back != null ? "Back" : "Close", NamedTextColor.RED),
                    e -> { if (back != null) Menu.later0(back); else p.closeInventory(); });
            int[] slots = {46, 47, 48, 50, 51, 52};
            for (int i = 0; i < tools.size() && i < slots.length; i++) set(slots[i], tools.get(i).item(), tools.get(i).click());
            if (all.isEmpty()) set(22, item(Material.GRAY_STAINED_GLASS_PANE, "Nothing here yet", NamedTextColor.GRAY), null);
        }
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu m) {
            e.setCancelled(true);
            if (e.getRawSlot() >= 0 && e.getRawSlot() < m.inv.getSize()) {
                Consumer<InventoryClickEvent> c = m.handlers.get(e.getRawSlot());
                if (c != null) c.accept(e);
            }
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    // ------------------------------------------------------------------ menus

    static Material catIcon(String c) {
        return switch (c.toLowerCase()) {
            case "bots" -> Material.ZOMBIE_HEAD;
            case "teams" -> Material.WHITE_BANNER;
            case "movement" -> Material.LEATHER_BOOTS;
            case "behaviour" -> Material.IRON_SWORD;
            case "settings" -> Material.COMPARATOR;
            case "kits" -> Material.CHEST;
            case "tools" -> Material.RECOVERY_COMPASS;
            case "panels" -> Material.NETHER_STAR;
            case "extensions" -> Material.AMETHYST_SHARD;
            default -> Material.PAPER;
        };
    }

    void home(Player p) {
        new Menu(6, "VexBot Control") {
            @Override void build(Player pl) {
                Plugin vb = Bukkit.getPluginManager().getPlugin("VexBot");
                set(4, item(vb != null ? Material.BEACON : Material.REDSTONE_BLOCK,
                        vb != null ? "VexBot detected" : "VexBot NOT found",
                        vb != null ? NamedTextColor.GREEN : NamedTextColor.RED,
                        vb != null ? "Version " + vb.getPluginMeta().getVersion() : "Install VexBot on this server",
                        "Commands run as: " + (store.runAsConsole() ? "console" : "you"),
                        "Live bots: " + liveBots().size()), null);
                set(19, item(Material.ZOMBIE_HEAD, "Bot list", NamedTextColor.AQUA, "Pick a bot, then run actions on it"), e -> botsMenu(pl));
                set(20, item(Material.WHITE_BANNER, "Team list", NamedTextColor.AQUA, "Pick a team, then run actions on it"), e -> teamsMenu(pl));
                set(21, item(Material.TRIPWIRE_HOOK, "Keybinds", NamedTextColor.LIGHT_PURPLE, "Bind any action to F, Q, Shift+F/Q, double-sneak"), e -> keybindsMenu(pl));
                set(22, item(Material.BOOK, "Command reference", NamedTextColor.YELLOW, "Commands found in your VexBot jar"), e -> referenceMenu(pl));
                int slot = 28;
                for (String cat : acts.values().stream().map(Act::category).distinct().toList()) {
                    if (slot > 43) break;
                    long n = acts.values().stream().filter(a -> a.category().equals(cat)).count();
                    set(slot++, item(catIcon(cat), cat, NamedTextColor.WHITE, n + " actions"), e -> catMenu(pl, cat));
                }
            }
        }.open(p);
    }

    List<E> actionEntries(Predicate<Act> filter, BiConsumer<Act, InventoryClickEvent> click) {
        List<E> out = new ArrayList<>();
        for (Act a : acts.values()) {
            if (!filter.test(a)) continue;
            List<String> lore = new ArrayList<>();
            if (!a.description().isBlank()) lore.add(a.description());
            lore.add("/" + a.on());
            if (a.toggleable()) {
                lore.add("OFF: /" + a.off());
                if (store.y.contains("state." + a.id()))
                    lore.add("Last set from VBC: " + (store.y.getBoolean("state." + a.id()) ? "ON" : "OFF"));
            }
            lore.add(a.verified() ? "Syntax matches the VexBot 3.2.34 command tree" : "UNVERIFIED syntax - test in game");
            Material m = a.verified() ? catIcon(a.category()) : Material.YELLOW_DYE;
            out.add(new E(item(m, a.name(), a.verified() ? NamedTextColor.WHITE : NamedTextColor.GOLD, lore.toArray(new String[0])),
                    e -> click.accept(a, e)));
        }
        return out;
    }

    void runClick(Player p, Act a, Map<String, String> pre, InventoryClickEvent e) {
        if (e.getClick() == ClickType.SHIFT_LEFT) { bindWizard(p, a); return; }
        boolean on = !(e.getClick() == ClickType.RIGHT && a.toggleable());
        collect(p, a, pre, args -> exec(p, a, args, on));
    }

    void catMenu(Player p, String cat) {
        new ListMenu(cat, () -> actionEntries(a -> a.category().equals(cat), (a, e) -> runClick(p, a, Map.of(), e)),
                () -> home(p), List.of(new E(item(Material.OAK_SIGN, "How to use", NamedTextColor.YELLOW,
                "Left-click: run (ON)", "Right-click: run OFF (toggles)", "Shift-click: make a keybind"), null))).open(p);
    }

    void targetMenu(Player p, String param, String value, Runnable back) {
        new ListMenu(param + ": " + value, () -> actionEntries(a -> a.params().contains(param),
                (a, e) -> runClick(p, a, Map.of(param, value), e)), back, List.of()).open(p);
    }

    void botsMenu(Player p) {
        new ListMenu("Bots", () -> {
            List<E> out = new ArrayList<>();
            Set<String> live = new HashSet<>(liveBots());
            for (String b : knownBots())
                out.add(new E(item(live.contains(b) ? Material.ZOMBIE_HEAD : Material.SKELETON_SKULL, b,
                        live.contains(b) ? NamedTextColor.GREEN : NamedTextColor.GRAY,
                        live.contains(b) ? "Online" : "Saved name (not detected online)", "Click: actions for this bot",
                        "Shift-right-click: forget saved name"),
                        e -> {
                            if (e.getClick() == ClickType.SHIFT_RIGHT) {
                                List<String> l = store.list("bots"); l.remove(b); store.setList("bots", l); botsMenu(p);
                            } else targetMenu(p, "bot", b, () -> botsMenu(p));
                        }));
            return out;
        }, () -> home(p), List.of(
                new E(item(Material.LIME_DYE, "Add bot name", NamedTextColor.GREEN, "Remember a bot name"),
                        e -> ask(p, "Bot name to remember", v -> {
                            List<String> l = store.list("bots"); if (!l.contains(clean(v))) l.add(clean(v)); store.setList("bots", l); botsMenu(p);
                        })))).open(p);
    }

    void teamsMenu(Player p) {
        new ListMenu("Teams", () -> {
            List<E> out = new ArrayList<>();
            for (String t : knownTeams())
                out.add(new E(item(Material.WHITE_BANNER, t, NamedTextColor.AQUA, "Click: actions for this team",
                        "Shift-right-click: forget saved name"),
                        e -> {
                            if (e.getClick() == ClickType.SHIFT_RIGHT) {
                                List<String> l = store.list("teams"); l.remove(t); store.setList("teams", l); teamsMenu(p);
                            } else targetMenu(p, "team", t, () -> teamsMenu(p));
                        }));
            return out;
        }, () -> home(p), List.of(
                new E(item(Material.LIME_DYE, "Create team", NamedTextColor.GREEN, "Runs /vexbot team create <name>"),
                        e -> ask(p, "New team name", v -> {
                            String n = clean(v); runCmd(p, "vexbot team create " + n);
                            List<String> l = store.list("teams"); if (!l.contains(n)) l.add(n); store.setList("teams", l); teamsMenu(p);
                        })),
                new E(item(Material.NAME_TAG, "Remember existing team", NamedTextColor.YELLOW, "VexBot has no team-list command",
                        "so add names of teams you made earlier"),
                        e -> ask(p, "Existing team name", v -> {
                            List<String> l = store.list("teams"); if (!l.contains(clean(v))) l.add(clean(v)); store.setList("teams", l); teamsMenu(p);
                        })))).open(p);
    }

    static final String[] REFERENCE = {
            "/vexbot spawn <name> [<pos> <kit>]", "/vexbot kill", "/vexbot hide <bot> [stop]", "/vexbot wander <bot> <radius|stop>",
            "/vexbot team create <name>", "/vexbot team deleteall confirm", "/vexbot team <team> members", "/vexbot team <team> names",
            "/vexbot team <team> massspawn <amount> <kit|randomgear>", "/vexbot team <team> settings <setting> <value>",
            "/vexbot team <team> spread-out true|false", "/vexbot team join", "/vexbot team leave <player/@a/@b>",
            "/vexbot settings", "/vexbot settings list", "/vexbot settings <setting> <value>", "/vexbot settings advancedspawn true",
            "/vexbot settings botdontleave on", "/vexbot settings botleaveondeath false", "/vexbot settings enderchestregear false",
            "/vexbot settings lagminimizer on", "/vexbot settings retreat on", "/vexbot settings stats off", "/vexbot settings targetbots off",
            "/vexbot settings vexnav false", "/vexbot settings voicelines on", "/vexbot settings voicelinedistance <blocks>",
            "/vexbot settings voicelinevolume <percent>", "/vexbot settings nametagcolour <colour>", "/vexbot techniques list",
            "/vexbot techniques <name> on|off", "/vexbot difficulty list", "/vexbot difficulty <knob> <value>",
            "/vexbot givekit list", "/vexbot givekit <kit> <player>", "/vexbot givekitall <kit>", "/vexbot getkitid <kit>",
            "/vexbot createkit <name>", "/vexbot deletekit <kit>", "/vexbot randomchestloot <player/@a>",
            "/vexbot randomplaystylechances <style> <weight>", "/vexbot restock set <item> <count>", "/vexbot restock defaults",
            "/vexbot namepool (import)", "/vexbot language <en|es|pt|fr|de|ru|zh|hi|auto>", "/vexbot spawnarea here <radius>",
            "/vexbot spawnarea set <x y z> <x y z>", "/vexbot path create <name>", "/vexbot tag on|off", "/vexbot movement unfreeze",
            "/vexbot record stop", "/vexbot recordpovstop", "/vexbot extensions list", "/vexbot extensions pull <id>",
            "/vexbot voicelines reload", "/vexbot ffa start", "/vexbot control", "/vexbot view inventory <name>",
            "/vexbot when <event> [who] then <command>", "/vexbot when list | remove <id> | clear",
            "/vexbot null config <jointeam|team|breakportal|skin|leader> <value>", "/vexbot null grief <seconds> <tnt> <setfire>"
    };

    void referenceMenu(Player p) {
        new ListMenu("Command reference", () -> {
            List<E> out = new ArrayList<>();
            for (String r : REFERENCE)
                out.add(new E(item(Material.PAPER, r, NamedTextColor.WHITE, "Found in the VexBot 3.2.34 jar",
                        "Click: copy-run hint in chat (nothing is executed)"),
                        e -> p.sendMessage(Component.text("[VBC] " + r, NamedTextColor.YELLOW))));
            return out;
        }, () -> home(p), List.of()).open(p);
    }

    // --------------------------------------------------------------- keybinds

    Set<String> conflictIds(List<Binding> l) {
        Map<Trig, Binding> first = new HashMap<>();
        Set<String> bad = new HashSet<>();
        for (Binding b : l) {
            if (!b.enabled) continue;
            if (first.containsKey(b.trigger)) { bad.add(b.id); bad.add(first.get(b.trigger).id); }
            else first.put(b.trigger, b);
        }
        return bad;
    }

    void keybindsMenu(Player p) {
        UUID u = p.getUniqueId();
        new ListMenu("Keybinds", () -> {
            List<Binding> all = store.bindings(u);
            Set<String> bad = conflictIds(all);
            List<E> out = new ArrayList<>();
            for (Binding b : all) {
                Act a = acts.get(b.act);
                boolean conflict = bad.contains(b.id);
                out.add(new E(item(b.enabled ? Material.TRIPWIRE_HOOK : Material.STRING,
                        b.trigger.label + "  ->  " + (a != null ? a.name() : b.act),
                        conflict ? NamedTextColor.RED : (b.enabled ? NamedTextColor.GREEN : NamedTextColor.GRAY),
                        "Target: " + (b.args.isEmpty() ? "-" : b.args.toString()),
                        "Mode: " + (b.toggle ? "Toggle" : "Press"),
                        "Status: " + (b.enabled ? "Enabled" : "Disabled"),
                        conflict ? "CONFLICT: another enabled bind uses this key; only the first fires" : "No conflict",
                        "Left-click: enable/disable", "Shift-click: switch Press/Toggle", "Right-click: delete"),
                        e -> {
                            List<Binding> l = store.bindings(u);
                            for (Iterator<Binding> it = l.iterator(); it.hasNext(); ) {
                                Binding x = it.next();
                                if (!x.id.equals(b.id)) continue;
                                if (e.getClick() == ClickType.RIGHT) it.remove();
                                else if (e.getClick() == ClickType.SHIFT_LEFT) { Act ac = acts.get(x.act); x.toggle = !x.toggle && ac != null && ac.toggleable(); }
                                else x.enabled = !x.enabled;
                            }
                            store.setBindings(u, l);
                            keybindsMenu(p);
                        }));
            }
            return out;
        }, () -> home(p), List.of(
                new E(item(Material.LIME_DYE, "New keybind", NamedTextColor.GREEN, "Pick a key, an action and a target"), e -> bindWizard(p, null)),
                new E(item(Material.WRITABLE_BOOK, "Save profile", NamedTextColor.AQUA, "Store your current binds under a name"),
                        e -> ask(p, "Profile name (letters, numbers, - _)", v -> {
                            String n = v.replaceAll("[^A-Za-z0-9_-]", "");
                            if (n.isEmpty()) { p.sendMessage("[VBC] Invalid name."); return; }
                            store.saveProfile(u, n, store.bindings(u)); keybindsMenu(p);
                        })),
                new E(item(Material.BOOKSHELF, "Load profile", NamedTextColor.AQUA, "Replace your binds with a saved profile"), e -> profilesMenu(p)),
                new E(item(Material.TNT, "Reset all", NamedTextColor.RED, "Delete every keybind (click twice not needed - be sure)"),
                        e -> { store.setBindings(u, new ArrayList<>()); keybindsMenu(p); }),
                new E(item(Material.OAK_SIGN, "Keys available", NamedTextColor.YELLOW, "A Paper plugin can only see:", "F, Q, Shift+F, Shift+Q, double-sneak",
                        "(it cannot see U, K, J etc. - that needs a client mod)"), null)))
                .open(p);
    }

    void profilesMenu(Player p) {
        UUID u = p.getUniqueId();
        new ListMenu("Keybind profiles", () -> {
            List<E> out = new ArrayList<>();
            for (String n : store.profiles(u))
                out.add(new E(item(Material.BOOK, n, NamedTextColor.WHITE, "Left-click: load", "Shift-right-click: delete"), e -> {
                    if (e.getClick() == ClickType.SHIFT_RIGHT) { store.deleteProfile(u, n); profilesMenu(p); }
                    else { List<Binding> l = store.loadProfile(u, n); store.setBindings(u, l); keybindsMenu(p); }
                }));
            return out;
        }, () -> keybindsMenu(p), List.of()).open(p);
    }

    void pickTrigger(Player p, Consumer<Trig> cb) {
        new Menu(3, "Choose a key") {
            @Override void build(Player pl) {
                int slot = 9;
                for (Trig t : Trig.values()) { Trig tt = t; set(slot++, item(Material.TRIPWIRE_HOOK, t.label, NamedTextColor.LIGHT_PURPLE), e -> { cb.accept(tt); }); }
                set(22, item(Material.BARRIER, "Cancel", NamedTextColor.RED), e -> keybindsMenu(pl));
            }
        }.open(p);
    }

    void pickMode(Player p, Consumer<Boolean> cb) {
        new Menu(3, "Press or Toggle?") {
            @Override void build(Player pl) {
                set(11, item(Material.STONE_BUTTON, "Press", NamedTextColor.GREEN, "Every press runs the ON command"), e -> cb.accept(false));
                set(15, item(Material.LEVER, "Toggle", NamedTextColor.GREEN, "1st press ON, 2nd press OFF, and so on"), e -> cb.accept(true));
            }
        }.open(p);
    }

    void bindWizard(Player p, Act preset) {
        pickTrigger(p, trig -> {
            if (preset != null) afterAct(p, trig, preset);
            else new ListMenu("Pick the action", () -> actionEntries(a -> true, (a, e) -> afterAct(p, trig, a)),
                    () -> keybindsMenu(p), List.of()).open(p);
        });
    }

    void afterAct(Player p, Trig trig, Act a) {
        collect(p, a, Map.of(), args -> {
            Consumer<Boolean> save = tog -> {
                Binding b = new Binding();
                b.trigger = trig; b.act = a.id(); b.args = new LinkedHashMap<>(args); b.toggle = tog;
                List<Binding> l = store.bindings(p.getUniqueId());
                l.add(b);
                store.setBindings(p.getUniqueId(), l);
                keybindsMenu(p);
            };
            if (a.toggleable()) pickMode(p, save); else save.accept(false);
        });
    }

    // ----------------------------------------------------------- key triggers

    boolean fire(Player p, Trig t) {
        if (!p.hasPermission("vbc.use") || keysOff.contains(p.getUniqueId())) return false;
        Binding b = null;
        for (Binding x : store.bindings(p.getUniqueId())) if (x.enabled && x.trigger == t) { b = x; break; }
        if (b == null) return false;
        Act a = acts.get(b.act);
        if (a == null) { p.sendMessage(Component.text("[VBC] Bound action no longer exists: " + b.act, NamedTextColor.RED)); return true; }
        boolean on = true;
        if (b.toggle && a.toggleable()) {
            String key = p.getUniqueId() + ":" + b.id;
            on = !toggleState.getOrDefault(key, false);
            toggleState.put(key, on);
        }
        exec(p, a, b.args, on);
        return true;
    }

    @EventHandler
    public void onSwap(PlayerSwapHandItemsEvent e) {
        Player p = e.getPlayer();
        if (fire(p, p.isSneaking() ? Trig.SHIFT_F : Trig.F)) e.setCancelled(true);
    }

    @EventHandler
    public void onDrop(PlayerDropItemEvent e) {
        Player p = e.getPlayer();
        if (fire(p, p.isSneaking() ? Trig.SHIFT_Q : Trig.Q)) e.setCancelled(true);
    }

    @EventHandler
    public void onSneak(PlayerToggleSneakEvent e) {
        if (!e.isSneaking()) return;
        Player p = e.getPlayer();
        long now = System.currentTimeMillis();
        Long last = lastSneak.put(p.getUniqueId(), now);
        if (last != null && now - last < 350) { lastSneak.remove(p.getUniqueId()); fire(p, Trig.DOUBLE_SNEAK); }
    }
}
