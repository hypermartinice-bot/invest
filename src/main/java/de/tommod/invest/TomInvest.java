package de.tommod.invest;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TomInvest: schaut alle X Minuten in /ah und /order, liest die Preise der Items
 * von der Website-Watchlist und laedt sie in Supabase hoch. Nur fuer MrTom787, nur auf hugosmp.net.
 * Die Mod klickt NIE auf etwas. Sie oeffnet nur Menues, liest Tooltips und schliesst wieder.
 */
public class TomInvest implements ClientModInitializer {
    static final String OWNER = "MrTom787";
    static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    static final Pattern AH_PRICE = Pattern.compile("Preis:\\s*\\$\\s*([\\d.,]+)\\s*([kKmMbBtT])?");
    static final Pattern ORDER_PRICE = Pattern.compile("Preis pro St\\S*ck:\\s*\\$\\s*([\\d.,]+)\\s*([kKmMbBtT])?");
    static final Pattern DELIVERED = Pattern.compile("(\\d+)\\s*/\\s*(\\d+)\\s*Geliefert");

    enum State { OFF, WAIT, FETCH, NEXT, OPEN, READ, GAP }

    record Job(String itemId, String source) {}
    record Row(String itemId, String source, double price) {}

    static class Config {
        String supabaseUrl = "https://whivtgipecorycbnqncq.supabase.co";
        String publishableKey = "sb_publishable_rLlQrTznKbhff74aPUEz-A_UQ4aoyy4";
        String email = "HIER_DEINE_SUPABASE_EMAIL";
        String password = "HIER_DEIN_SUPABASE_PASSWORT";
        int intervalMinutes = 15;
        String ahCommand = "ah {name}";
        String orderCommand = "order {name}";
        Map<String, String> aliases = new HashMap<>();
    }

    static Config cfg = new Config();
    static State state = State.OFF;
    static int timer = 0;
    static boolean runNow = false;
    static List<Job> jobs = new ArrayList<>();
    static List<Row> rows = new ArrayList<>();
    static Job current;
    static CompletableFuture<FetchResult> fetch;

    record FetchResult(String token, List<String> items, String error) {}

    @Override
    public void onInitializeClient() {
        loadConfig();
        ClientCommandRegistrationCallback.EVENT.register((d, access) -> register(d));
        ClientTickEvents.END_CLIENT_TICK.register(TomInvest::tick);
    }

    // ---------------- Befehle ----------------

    static void register(CommandDispatcher<FabricClientCommandSource> d) {
        d.register(ClientCommandManager.literal("tominvest")
            .then(ClientCommandManager.literal("start").executes(c -> {
                if (!allowed(true)) return 0;
                loadConfig();
                state = State.WAIT; timer = 20; runNow = true;
                say("§aTomInvest AN §7(alle " + cfg.intervalMinutes + " Min). Erster Durchlauf gleich.");
                return 1;
            }))
            .then(ClientCommandManager.literal("stop").executes(c -> {
                state = State.OFF; jobs.clear(); rows.clear();
                say("§cTomInvest AUS");
                return 1;
            }))
            .then(ClientCommandManager.literal("status").executes(c -> {
                say("§eTomInvest: " + state + (state == State.WAIT ? " (naechster Lauf in " + (timer / 20 / 60) + " Min)" : ""));
                return 1;
            }))
            .then(ClientCommandManager.literal("test")
                .then(ClientCommandManager.argument("quelle", StringArgumentType.word())
                    .then(ClientCommandManager.argument("name", StringArgumentType.greedyString()).executes(c -> {
                        if (!allowed(true)) return 0;
                        String q = StringArgumentType.getString(c, "quelle");
                        String n = StringArgumentType.getString(c, "name");
                        String tpl = q.equals("order") ? cfg.orderCommand : cfg.ahCommand;
                        current = new Job("minecraft:" + n.replace(' ', '_'), q.equals("order") ? "order" : "ah");
                        dumpOnce = true;
                        Minecraft.getInstance().player.connection.sendCommand(tpl.replace("{name}", n));
                        timer = 100; state = State.OPEN;
                        say("§eTest: warte auf Menue ...");
                        return 1;
                    }))))
            .then(ClientCommandManager.literal("reload").executes(c -> {
                loadConfig(); say("§aConfig neu geladen"); return 1;
            })));
    }

    static boolean allowed(boolean needServer) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return false;
        if (!mc.getUser().getName().equalsIgnoreCase(OWNER)) return false;
        if (needServer && !onHugo(mc)) { say("§cTomInvest geht nur auf hugosmp.net"); return false; }
        return true;
    }

    static boolean onHugo(Minecraft mc) {
        var s = mc.getCurrentServer();
        if (s == null || s.ip == null) return false;
        String ip = s.ip.toLowerCase();
        int colon = ip.indexOf(':');
        if (colon >= 0) ip = ip.substring(0, colon);
        return ip.equals("hugosmp.net") || ip.endsWith(".hugosmp.net");
    }

    static void say(String msg) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.displayClientMessage(Component.literal(msg), false);
    }

    // ---------------- Ablauf ----------------

    static void tick(Minecraft mc) {
        if (state == State.OFF) return;
        if (mc.player == null || !onHugo(mc)) { state = State.OFF; return; }

        switch (state) {
            case WAIT -> {
                if (--timer > 0) return;
                if (mc.screen != null) { timer = 20; return; }
                fetch = CompletableFuture.supplyAsync(TomInvest::login);
                rows.clear();
                state = State.FETCH;
            }
            case FETCH -> {
                if (!fetch.isDone()) return;
                FetchResult r = fetch.join();
                if (r.error() != null) {
                    say("§cTomInvest: " + r.error());
                    scheduleNext();
                    return;
                }
                jobs.clear();
                for (String id : r.items()) { jobs.add(new Job(id, "ah")); jobs.add(new Job(id, "order")); }
                token = r.token();
                if (jobs.isEmpty()) { say("§eTomInvest: Watchlist leer (auf der Website Items hinzufuegen)"); scheduleNext(); return; }
                state = State.NEXT;
            }
            case NEXT -> {
                if (jobs.isEmpty()) { finishCycle(); return; }
                if (mc.screen != null) return;
                current = jobs.remove(0);
                String tpl = current.source().equals("ah") ? cfg.ahCommand : cfg.orderCommand;
                String cmd = tpl.replace("{name}", searchName(current.itemId()));
                mc.player.connection.sendCommand(cmd);
                timer = 100; // 5 Sekunden
                state = State.OPEN;
            }
            case OPEN -> {
                if (mc.screen instanceof AbstractContainerScreen<?>) { timer = 15; state = State.READ; return; }
                if (--timer <= 0) {
                    if (dumpOnce) { dumpOnce = false; say("§cTest: kein Menue ging auf. Stimmt der Befehl in tominvest.json?"); state = State.OFF; return; }
                    say("§eTomInvest: kein Menue fuer " + current.itemId() + " (" + current.source() + ") geoeffnet");
                    timer = 40; state = State.GAP;
                }
            }
            case READ -> {
                if (--timer > 0) return;
                if (mc.screen instanceof AbstractContainerScreen<?> acs) {
                    if (dumpOnce) {
                        dumpOnce = false;
                        writeDump(mc, acs.getMenu(), acs.getTitle().getString());
                        double t = readPrice(mc, acs.getMenu(), current);
                        say("§eTest-Ergebnis: " + (t > 0 ? "Preis " + t : "kein Preis erkannt"));
                        mc.player.closeContainer();
                        state = State.OFF;
                        return;
                    }
                    double p = readPrice(mc, acs.getMenu(), current);
                    if (p > 0) rows.add(new Row(current.itemId(), current.source(), p));
                    else say("§7TomInvest: kein Preis fuer " + current.itemId() + " (" + current.source() + ")");
                    mc.player.closeContainer();
                }
                timer = 40; state = State.GAP;
            }
            case GAP -> { if (--timer <= 0) state = State.NEXT; }
            default -> {}
        }
    }

    static String token;
    static boolean dumpOnce = false;

    static void finishCycle() {
        if (!rows.isEmpty()) {
            List<Row> copy = new ArrayList<>(rows);
            String t = token;
            CompletableFuture.runAsync(() -> upload(t, copy));
        } else say("§eTomInvest: nichts gefunden, nichts hochgeladen");
        scheduleNext();
    }

    static void scheduleNext() {
        state = State.WAIT;
        timer = Math.max(1, cfg.intervalMinutes) * 60 * 20;
    }

    static String searchName(String itemId) {
        String a = cfg.aliases.get(itemId);
        if (a != null && !a.isBlank()) return a;
        return itemId.replace("minecraft:", "").replace('_', ' ');
    }

    // ---------------- Preise lesen ----------------

    static List<String> loreLines(ItemStack st) {
        List<String> out = new ArrayList<>();
        ItemLore lore = st.get(DataComponents.LORE);
        if (lore != null) for (Component c : lore.lines()) out.add(c.getString());
        return out;
    }

    static String idOf(ItemStack st) {
        return BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
    }

    /** ah: guenstigster Preis pro Stueck. order: hoechster Preis pro Stueck. */
    static double readPrice(Minecraft mc, AbstractContainerMenu menu, Job job) {
        double best = -1;
        for (Slot slot : menu.slots) {
            if (slot.container == mc.player.getInventory()) continue;
            ItemStack st = slot.getItem();
            if (st.isEmpty() || !idOf(st).equals(job.itemId())) continue;
            if (st.isEnchanted() || st.has(DataComponents.CUSTOM_NAME)) continue; // nur normale Items
            String text = String.join("\n", loreLines(st));
            double price;
            if (job.source().equals("ah")) {
                Matcher m = AH_PRICE.matcher(text);
                if (!m.find()) continue;
                price = money(m.group(1), m.group(2)) / Math.max(1, st.getCount());
                if (price > 0 && (best < 0 || price < best)) best = price;
            } else {
                Matcher m = ORDER_PRICE.matcher(text);
                if (!m.find()) continue;
                Matcher dm = DELIVERED.matcher(text);
                if (dm.find() && Integer.parseInt(dm.group(1)) >= Integer.parseInt(dm.group(2))) continue;
                price = money(m.group(1), m.group(2));
                if (price > best) best = price;
            }
        }
        return best;
    }

    static double money(String num, String suffix) {
        try {
            double mult = 1;
            if (suffix != null) {
                switch (Character.toLowerCase(suffix.charAt(0))) {
                    case 'k' -> mult = 1e3; case 'm' -> mult = 1e6;
                    case 'b' -> mult = 1e9; case 't' -> mult = 1e12;
                    default -> {}
                }
                return Double.parseDouble(num.replace(',', '.')) * mult;
            }
            return Double.parseDouble(num.replace(".", "").replace(",", ""));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ---------------- Debug ----------------

    static void writeDump(Minecraft mc, AbstractContainerMenu menu, String title) {
        StringBuilder sb = new StringBuilder("Titel: " + title + "\n");
        for (Slot s : menu.slots) {
            if (s.container == mc.player.getInventory()) continue;
            ItemStack st = s.getItem();
            if (st.isEmpty()) continue;
            sb.append("Slot ").append(s.index).append(": ").append(idOf(st)).append(" x").append(st.getCount())
              .append(" name=").append(st.getHoverName().getString()).append("\n");
            for (String l : loreLines(st)) sb.append("    ").append(l).append("\n");
        }
        try {
            Path p = FabricLoader.getInstance().getConfigDir().resolve("tominvest-dump.txt");
            Files.writeString(p, sb.toString(), StandardCharsets.UTF_8);
            say("§aDump gespeichert: " + p);
        } catch (Exception e) {
            say("§cDump fehlgeschlagen: " + e.getMessage());
        }
    }

    // ---------------- Supabase ----------------

    static FetchResult login() {
        try {
            JsonObject body = new JsonObject();
            body.addProperty("email", cfg.email);
            body.addProperty("password", cfg.password);
            HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(
                    URI.create(cfg.supabaseUrl + "/auth/v1/token?grant_type=password"))
                .header("apikey", cfg.publishableKey).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) return new FetchResult(null, null, "Login fehlgeschlagen (" + r.statusCode() + "), E-Mail/Passwort in tominvest.json pruefen");
            String token = JsonParser.parseString(r.body()).getAsJsonObject().get("access_token").getAsString();

            HttpResponse<String> w = HTTP.send(HttpRequest.newBuilder(
                    URI.create(cfg.supabaseUrl + "/rest/v1/watchlist?select=item_id&order=created_at"))
                .header("apikey", cfg.publishableKey).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (w.statusCode() != 200) return new FetchResult(null, null, "Watchlist laden fehlgeschlagen (" + w.statusCode() + ")");
            List<String> items = new ArrayList<>();
            for (JsonElement e : JsonParser.parseString(w.body()).getAsJsonArray())
                items.add(e.getAsJsonObject().get("item_id").getAsString());
            return new FetchResult(token, items, null);
        } catch (Exception e) {
            return new FetchResult(null, null, "Netzwerkfehler: " + e.getMessage());
        }
    }

    static void upload(String token, List<Row> list) {
        try {
            JsonArray arr = new JsonArray();
            for (Row r : list) {
                JsonObject o = new JsonObject();
                o.addProperty("item_id", r.itemId());
                o.addProperty("source", r.source());
                o.addProperty("price", r.price());
                arr.add(o);
            }
            HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(cfg.supabaseUrl + "/rest/v1/prices"))
                .header("apikey", cfg.publishableKey).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").header("Prefer", "return=minimal")
                .POST(HttpRequest.BodyPublishers.ofString(arr.toString())).build(), HttpResponse.BodyHandlers.ofString());
            Minecraft.getInstance().execute(() -> say(r.statusCode() / 100 == 2
                ? "§aTomInvest: " + list.size() + " Preise hochgeladen"
                : "§cTomInvest Upload Fehler " + r.statusCode() + ": " + r.body()));
        } catch (Exception e) {
            Minecraft.getInstance().execute(() -> say("§cTomInvest Upload Fehler: " + e.getMessage()));
        }
    }

    // ---------------- Config ----------------

    static void loadConfig() {
        Path p = FabricLoader.getInstance().getConfigDir().resolve("tominvest.json");
        try {
            if (Files.exists(p)) {
                Config c = GSON.fromJson(Files.readString(p, StandardCharsets.UTF_8), Config.class);
                if (c != null) { if (c.aliases == null) c.aliases = new HashMap<>(); cfg = c; }
            } else {
                cfg.aliases.put("minecraft:totem_of_undying", "totem");
                Files.writeString(p, GSON.toJson(cfg), StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {}
    }
}
