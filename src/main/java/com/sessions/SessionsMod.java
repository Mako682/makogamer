package com.sessions;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.command.CommandSource;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.mojang.brigadier.arguments.IntegerArgumentType.getInteger;
import static com.mojang.brigadier.arguments.IntegerArgumentType.integer;
import static com.mojang.brigadier.arguments.StringArgumentType.getString;
import static com.mojang.brigadier.arguments.StringArgumentType.greedyString;
import static com.mojang.brigadier.arguments.StringArgumentType.word;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal;

/**
 * Pay Sessions
 * ------------
 * Sessions are named tallies. When someone /pays you, the active session goes UP.
 * When you /pay someone, the active session goes DOWN.
 * Everything is editable in-game with /sessions (or /ses).
 *
 * The chat patterns below are the part most likely to need tweaking for a server.
 * You can change them in-game with /sessions pattern, no recompiling needed.
 */
public class SessionsMod implements ClientModInitializer {

    // ---- Default chat patterns (named groups "player" and "amount" are required) ----
    static final String AMOUNT = "(?<amount>[\\d,]+(?:\\.\\d+)?[kmbt]?)(?![a-z])";
    // DonutSMP writes "Name paid you $ 10K" (space after the $, names can start with a dot).
    static final String DEF_RECEIVED = "(?i)(?<player>\\.?\\w{1,16}) (?:has )?(?:paid|sent) you \\$?\\s*" + AMOUNT;
    static final String DEF_SENT = "(?i)you (?:have )?(?:paid|sent) (?<player>\\.?\\w{1,16}) \\$?\\s*" + AMOUNT;
    static final int PATTERN_VERSION = 2; // bump to force-reset saved patterns to the defaults

    // Built-in extra wordings, always tried too, so it works without any setup.
    static final Pattern[] ALT_RECEIVED = {
            Pattern.compile("(?i)you (?:have )?received \\$?\\s*" + AMOUNT + " from (?<player>\\.?\\w{1,16})"),
            Pattern.compile("(?i)(?<player>\\.?\\w{1,16}) (?:has )?(?:gave|given|gifted) you \\$?\\s*" + AMOUNT),
    };
    static final Pattern[] ALT_SENT = {
            Pattern.compile("(?i)you (?:have )?(?:paid|sent|gave) \\$?\\s*" + AMOUNT + " to (?<player>\\.?\\w{1,16})"),
    };

    // Fallback for payments you send: we watch your own /pay command and confirm it from the server's reply.
    static final Pattern PAY_CMD = Pattern.compile("(?i)^pay\\s+(\\w{1,16})\\s+(\\S+)");
    static final Pattern REPLY_OK = Pattern.compile("(?i)paid|sent|payment|success|transfer");
    static final Pattern REPLY_FAIL = Pattern.compile(
            "(?i)not enough|insufficient|don't have|do not have|can't|cannot|invalid|unknown|not online|offline|no player|usage|cooldown|failed|error");

    static class Pending {
        String player;
        long amount;
        long time = System.currentTimeMillis();
        boolean seen, failed;
    }

    static final List<Pending> pending = new ArrayList<>();

    static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("paysessions.json");

    // ---- Data ----
    public static class Entry {
        String player;
        long amount; // signed: + means you received, - means you paid
        long time;
        String note;
    }

    public static class Session {
        String name;
        long total;
        String filter; // optional: only count payments with this player
        List<Entry> history = new ArrayList<>();
    }

    public static class Config {
        List<Session> sessions = new ArrayList<>();
        String active;
        String received = DEF_RECEIVED;
        String sent = DEF_SENT;
        int patternVersion; // 0 in old config files, so they get migrated in load()
        boolean hud = true;
        int hudX = 6;
        int hudY = 6;
        boolean debug = false;
    }

    static Config cfg = new Config();

    // ---- Setup ----
    @Override
    public void onInitializeClient() {
        load();

        // Only system/game messages count, so other players can't fake payments by typing in chat.
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay) onMessage(message.getString());
        });

        // Remember /pay commands you type; confirmed or dropped a few seconds later.
        ClientSendMessageEvents.COMMAND.register(command -> {
            Matcher m = PAY_CMD.matcher(command.trim());
            if (!m.find()) return;
            long amt = parseAmount(m.group(2));
            if (amt <= 0) return;
            Pending p = new Pending();
            p.player = m.group(1);
            p.amount = amt;
            pending.add(p);
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (pending.isEmpty()) return;
            long now = System.currentTimeMillis();
            for (Iterator<Pending> it = pending.iterator(); it.hasNext(); ) {
                Pending p = it.next();
                if (now - p.time < 3000) continue;
                it.remove();
                if (p.seen && !p.failed) applyPayment(p.player, -p.amount);
            }
        });

        HudRenderCallback.EVENT.register((ctx, tick) -> {
            MinecraftClient mc = MinecraftClient.getInstance();
            if (!cfg.hud || mc.options.hudHidden) return;
            Session s = active();
            if (s == null) return;
            var tr = mc.textRenderer;
            var m = ctx.getMatrices();

            String label = (s.filter != null ? s.name + " - " + s.filter : s.name).toUpperCase(Locale.ROOT);
            String amount = shortMoney(s.total);
            float amtScale = 1.5f, lblScale = 0.7f;

            int badgeW = (int) (tr.getWidth("LIVE") * lblScale) + 8;
            int w = Math.max(104, (int) (tr.getWidth(amount) * amtScale) + 14);
            w = Math.max(w, (int) (tr.getWidth(label) * lblScale) + badgeW + 16);
            int h = 38;
            int x = cfg.hudX, y = cfg.hudY;

            // card
            ctx.fill(x, y, x + w, y + h, 0xCC1A1018);
            ctx.drawBorder(x, y, w, h, 0xFF8A2A5A);

            // label (top-left)
            m.push();
            m.translate(x + 5f, y + 6f, 0f);
            m.scale(lblScale, lblScale, 1f);
            ctx.drawText(tr, label, 0, 0, 0xFF9A8A99, false);
            m.pop();

            // LIVE badge (top-right)
            int bx = x + w - badgeW - 4, by = y + 4;
            ctx.fill(bx, by, bx + badgeW, by + 9, 0xFFD7263D);
            m.push();
            m.translate(bx + 4f, by + 1.8f, 0f);
            m.scale(lblScale, lblScale, 1f);
            ctx.drawText(tr, "LIVE", 0, 0, 0xFFFFFFFF, false);
            m.pop();

            // amount: green up, red down, white at zero
            int color = s.total > 0 ? 0xFF3DDC84 : s.total < 0 ? 0xFFFF4D5E : 0xFFFFFFFF;
            m.push();
            m.translate(x + 5f, y + 18f, 0f);
            m.scale(amtScale, amtScale, 1f);
            ctx.drawText(tr, amount, 0, 0, color, true);
            m.pop();
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(root("sessions"));
            dispatcher.register(root("ses"));
        });
    }

    // ---- Persistence ----
    static void load() {
        try {
            if (Files.exists(FILE)) {
                Config c = GSON.fromJson(Files.readString(FILE), Config.class);
                if (c != null) cfg = c;
            }
        } catch (Exception e) {
            System.err.println("[PaySessions] Failed to load config: " + e);
        }
        if (cfg.sessions == null) cfg.sessions = new ArrayList<>();
        for (Session s : cfg.sessions) if (s.history == null) s.history = new ArrayList<>();
        if (cfg.received == null) cfg.received = DEF_RECEIVED;
        if (cfg.sent == null) cfg.sent = DEF_SENT;
        if (cfg.patternVersion < PATTERN_VERSION) {
            cfg.received = DEF_RECEIVED;
            cfg.sent = DEF_SENT;
            cfg.patternVersion = PATTERN_VERSION;
            save();
        }
        if (cfg.sessions.isEmpty()) {
            Session s = new Session();
            s.name = "Main";
            cfg.sessions.add(s);
            cfg.active = "Main";
            save();
        }
        if (find(cfg.active) == null) cfg.active = cfg.sessions.get(0).name;
    }

    static void save() {
        try {
            Files.writeString(FILE, GSON.toJson(cfg));
        } catch (IOException e) {
            System.err.println("[PaySessions] Failed to save config: " + e);
        }
    }

    // ---- Helpers ----
    static Session find(String name) {
        if (name == null) return null;
        for (Session s : cfg.sessions) if (s.name.equalsIgnoreCase(name)) return s;
        return null;
    }

    static Session active() {
        return find(cfg.active);
    }

    static String money(long v) {
        return (v < 0 ? "-$" : "+$") + String.format(Locale.US, "%,d", Math.abs(v));
    }

    /** Short form for the HUD: $0, $950, $1.5K, $250M, -$626.9B */
    static String shortMoney(long v) {
        long a = Math.abs(v);
        String body;
        if (a >= 1_000_000_000_000L) body = trimDec(a / 1e12) + "T";
        else if (a >= 1_000_000_000L) body = trimDec(a / 1e9) + "B";
        else if (a >= 1_000_000L) body = trimDec(a / 1e6) + "M";
        else if (a >= 1_000L) body = trimDec(a / 1e3) + "K";
        else body = String.valueOf(a);
        return (v < 0 ? "-$" : "$") + body;
    }

    static String trimDec(double d) {
        String s = String.format(Locale.US, "%.1f", d);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    /** Parses 1000, 1,000, 5k, 2.5m, 1b, 1t. Returns -1 if invalid. */
    static long parseAmount(String s) {
        if (s == null) return -1;
        s = s.trim().replace("$", "").replace(",", "").toLowerCase(Locale.ROOT);
        Matcher m = Pattern.compile("^(\\d+(?:\\.\\d+)?)([kmbt]?)$").matcher(s);
        if (!m.matches()) return -1;
        double v = Double.parseDouble(m.group(1));
        double mult = switch (m.group(2)) {
            case "k" -> 1_000d;
            case "m" -> 1_000_000d;
            case "b" -> 1_000_000_000d;
            case "t" -> 1_000_000_000_000d;
            default -> 1d;
        };
        return Math.round(v * mult);
    }

    // True while the mod is writing its own chat line, so it never reacts to its own messages.
    static boolean selfSending = false;

    static void chat(String text, Formatting color) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null) return;
        selfSending = true;
        try {
            mc.player.sendMessage(Text.literal("[Sessions] ").formatted(Formatting.GOLD)
                    .append(Text.literal(text).formatted(color)), false);
        } finally {
            selfSending = false;
        }
    }

    static void record(Session s, String player, long delta, String note) {
        s.total += delta;
        Entry e = new Entry();
        e.player = player;
        e.amount = delta;
        e.time = System.currentTimeMillis();
        e.note = note;
        s.history.add(e);
    }

    // ---- Chat detection ----
    static void onMessage(String s) {
        if (selfSending || s.startsWith("[Sessions]")) return; // ignore our own messages
        if (cfg.debug && s.toLowerCase(Locale.ROOT).contains("pay")) chat("[debug] " + s, Formatting.GRAY);
        try {
            List<Pattern> received = new ArrayList<>();
            received.add(Pattern.compile(cfg.received));
            received.addAll(List.of(ALT_RECEIVED));
            for (Pattern p : received) {
                Matcher m = p.matcher(s);
                if (m.find()) {
                    long amt = parseAmount(m.group("amount"));
                    if (amt > 0) applyPayment(m.group("player"), amt);
                    return;
                }
            }

            List<Pattern> sent = new ArrayList<>();
            sent.add(Pattern.compile(cfg.sent));
            sent.addAll(List.of(ALT_SENT));
            for (Pattern p : sent) {
                Matcher m = p.matcher(s);
                if (m.find()) {
                    long amt = parseAmount(m.group("amount"));
                    if (amt > 0) {
                        String player = m.group("player");
                        // confirmed by chat message, so the command fallback must not count it again
                        pending.removeIf(x -> x.player.equalsIgnoreCase(player));
                        applyPayment(player, -amt);
                    }
                    return;
                }
            }

            // Not a payment line: use it to confirm or fail any /pay you just typed.
            for (Pending p : pending) {
                if (REPLY_FAIL.matcher(s).find()) p.failed = true;
                else if (s.toLowerCase(Locale.ROOT).contains(p.player.toLowerCase(Locale.ROOT))
                        || REPLY_OK.matcher(s).find()) p.seen = true;
            }
        } catch (Exception e) {
            chat("Bad pattern (use /sessions pattern reset): " + e.getMessage(), Formatting.RED);
        }
    }

    /**
     * Sessions with a filter matching this player get the payment.
     * If none match, the active session gets it (as long as it has no filter).
     */
    static void applyPayment(String player, long delta) {
        List<Session> targets = cfg.sessions.stream()
                .filter(x -> x.filter != null && x.filter.equalsIgnoreCase(player))
                .toList();
        if (targets.isEmpty()) {
            Session a = active();
            if (a != null && a.filter == null) targets = List.of(a);
        }
        for (Session t : targets) {
            record(t, player, delta, delta > 0 ? "received" : "paid");
            chat((delta > 0 ? money(delta) + " from " : money(delta) + " to ") + player
                    + "  ->  " + t.name + ": " + money(t.total), delta > 0 ? Formatting.GREEN : Formatting.RED);
        }
        if (!targets.isEmpty()) save();
    }

    // ---- Commands ----
    static final SuggestionProvider<FabricClientCommandSource> NAMES =
            (c, b) -> CommandSource.suggestMatching(cfg.sessions.stream().map(x -> x.name), b);

    static LiteralArgumentBuilder<FabricClientCommandSource> root(String name) {
        return literal(name)
                .executes(c -> info())
                .then(literal("help").executes(c -> help()))
                .then(literal("list").executes(c -> list()))
                .then(literal("new").then(argument("name", word())
                        .executes(c -> create(getString(c, "name")))))
                .then(literal("use").then(argument("name", word()).suggests(NAMES)
                        .executes(c -> use(getString(c, "name")))))
                .then(literal("delete").then(argument("name", word()).suggests(NAMES)
                        .executes(c -> delete(getString(c, "name")))))
                .then(literal("rename").then(argument("name", word()).suggests(NAMES)
                        .then(argument("newname", word())
                                .executes(c -> rename(getString(c, "name"), getString(c, "newname"))))))
                .then(literal("set").then(argument("amount", word())
                        .executes(c -> setTotal(getString(c, "amount")))))
                .then(literal("add").then(argument("amount", word())
                        .executes(c -> adjust(getString(c, "amount"), 1))))
                .then(literal("sub").then(argument("amount", word())
                        .executes(c -> adjust(getString(c, "amount"), -1))))
                .then(literal("reset").executes(c -> reset()))
                .then(literal("undo").executes(c -> undo()))
                .then(literal("history").executes(c -> history()))
                .then(literal("filter").then(argument("player", word())
                        .executes(c -> filter(getString(c, "player")))))
                .then(literal("hud")
                        .then(literal("on").executes(c -> hud(true)))
                        .then(literal("off").executes(c -> hud(false)))
                        .then(literal("pos").then(argument("x", integer(0)).then(argument("y", integer(0))
                                .executes(c -> hudPos(getInteger(c, "x"), getInteger(c, "y")))))))
                .then(literal("debug")
                        .then(literal("on").executes(c -> debug(true)))
                        .then(literal("off").executes(c -> debug(false))))
                .then(literal("pattern")
                        .then(literal("show").executes(c -> patternShow()))
                        .then(literal("reset").executes(c -> patternReset()))
                        .then(literal("received").then(argument("regex", greedyString())
                                .executes(c -> patternSet(true, getString(c, "regex")))))
                        .then(literal("sent").then(argument("regex", greedyString())
                                .executes(c -> patternSet(false, getString(c, "regex"))))));
    }

    static int help() {
        chat("/sessions            - show active session", Formatting.YELLOW);
        chat("/sessions list | new <n> | use <n> | delete <n> | rename <n> <new>", Formatting.YELLOW);
        chat("/sessions set|add|sub <amount>   (5k, 2.5m, 1b ok)", Formatting.YELLOW);
        chat("/sessions reset | undo | history", Formatting.YELLOW);
        chat("/sessions filter <player|off>   - only count one player", Formatting.YELLOW);
        chat("/sessions hud on|off|pos <x> <y>", Formatting.YELLOW);
        chat("/sessions debug on|off  - echo pay messages so you can fix patterns", Formatting.YELLOW);
        chat("/sessions pattern show|reset|received <regex>|sent <regex>", Formatting.YELLOW);
        return 1;
    }

    static int info() {
        Session s = active();
        chat("Active: " + s.name + "  " + money(s.total)
                + (s.filter != null ? "  (only " + s.filter + ")" : ""), Formatting.AQUA);
        return 1;
    }

    static int list() {
        for (Session s : cfg.sessions) {
            chat((s == active() ? "> " : "  ") + s.name + "  " + money(s.total)
                    + (s.filter != null ? "  (only " + s.filter + ")" : ""),
                    s == active() ? Formatting.AQUA : Formatting.WHITE);
        }
        return 1;
    }

    static int create(String name) {
        if (find(name) != null) { chat("That session already exists.", Formatting.RED); return 0; }
        Session s = new Session();
        s.name = name;
        cfg.sessions.add(s);
        cfg.active = name;
        save();
        chat("Created and switched to '" + name + "'.", Formatting.GREEN);
        return 1;
    }

    static int use(String name) {
        Session s = find(name);
        if (s == null) { chat("No session called '" + name + "'.", Formatting.RED); return 0; }
        cfg.active = s.name;
        save();
        return info();
    }

    static int delete(String name) {
        Session s = find(name);
        if (s == null) { chat("No session called '" + name + "'.", Formatting.RED); return 0; }
        if (cfg.sessions.size() == 1) { chat("You need at least one session.", Formatting.RED); return 0; }
        cfg.sessions.remove(s);
        if (s.name.equals(cfg.active)) cfg.active = cfg.sessions.get(0).name;
        save();
        chat("Deleted '" + s.name + "'. Active: " + cfg.active, Formatting.YELLOW);
        return 1;
    }

    static int rename(String name, String newName) {
        Session s = find(name);
        if (s == null) { chat("No session called '" + name + "'.", Formatting.RED); return 0; }
        if (find(newName) != null) { chat("'" + newName + "' already exists.", Formatting.RED); return 0; }
        boolean wasActive = s.name.equals(cfg.active);
        s.name = newName;
        if (wasActive) cfg.active = newName;
        save();
        chat("Renamed to '" + newName + "'.", Formatting.GREEN);
        return 1;
    }

    static int setTotal(String raw) {
        boolean neg = raw.startsWith("-");
        long v = parseAmount(neg ? raw.substring(1) : raw);
        if (v < 0) { chat("Invalid amount: " + raw, Formatting.RED); return 0; }
        Session s = active();
        record(s, "manual", (neg ? -v : v) - s.total, "set");
        save();
        return info();
    }

    static int adjust(String raw, int sign) {
        long v = parseAmount(raw);
        if (v < 0) { chat("Invalid amount: " + raw, Formatting.RED); return 0; }
        Session s = active();
        record(s, "manual", sign * v, sign > 0 ? "add" : "sub");
        save();
        return info();
    }

    static int reset() {
        Session s = active();
        s.total = 0;
        s.history.clear();
        save();
        return info();
    }

    static int undo() {
        Session s = active();
        if (s.history.isEmpty()) { chat("Nothing to undo.", Formatting.RED); return 0; }
        Entry e = s.history.remove(s.history.size() - 1);
        s.total -= e.amount;
        save();
        chat("Undid " + money(e.amount) + " (" + e.player + ").", Formatting.YELLOW);
        return info();
    }

    static int history() {
        Session s = active();
        if (s.history.isEmpty()) { chat("No history yet.", Formatting.GRAY); return 1; }
        int start = Math.max(0, s.history.size() - 10);
        for (int i = start; i < s.history.size(); i++) {
            Entry e = s.history.get(i);
            chat(money(e.amount) + "  " + e.player + "  [" + e.note + "]",
                    e.amount >= 0 ? Formatting.GREEN : Formatting.RED);
        }
        return 1;
    }

    static int filter(String player) {
        Session s = active();
        s.filter = player.equalsIgnoreCase("off") ? null : player;
        save();
        return info();
    }

    static int hud(boolean on) {
        cfg.hud = on;
        save();
        chat("HUD " + (on ? "on" : "off"), Formatting.YELLOW);
        return 1;
    }

    static int hudPos(int x, int y) {
        cfg.hudX = x;
        cfg.hudY = y;
        save();
        return 1;
    }

    static int debug(boolean on) {
        cfg.debug = on;
        save();
        chat("Debug " + (on ? "on - pay messages will be echoed in gray" : "off"), Formatting.YELLOW);
        return 1;
    }

    static int patternShow() {
        chat("received: " + cfg.received, Formatting.GRAY);
        chat("sent: " + cfg.sent, Formatting.GRAY);
        return 1;
    }

    static int patternReset() {
        cfg.received = DEF_RECEIVED;
        cfg.sent = DEF_SENT;
        save();
        chat("Patterns reset.", Formatting.YELLOW);
        return 1;
    }

    static int patternSet(boolean received, String regex) {
        try {
            Pattern p = Pattern.compile(regex);
            if (!regex.contains("(?<player>") || !regex.contains("(?<amount>")) {
                chat("Pattern needs (?<player>...) and (?<amount>...) groups.", Formatting.RED);
                return 0;
            }
            if (received) cfg.received = p.pattern(); else cfg.sent = p.pattern();
            save();
            chat((received ? "received" : "sent") + " pattern updated.", Formatting.GREEN);
            return 1;
        } catch (Exception e) {
            chat("Invalid regex: " + e.getMessage(), Formatting.RED);
            return 0;
        }
    }
}
