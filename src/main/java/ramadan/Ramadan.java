package ramadan;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.sun.net.httpserver.HttpServer;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.Commands;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.storage.LevelResource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Ramadan implements ModInitializer {
    enum Phase { STOPPED, SUHOOR, FAST, IFTAR, EID }
    record Msg(String author, String text) {}

    private static final String[] COLORS = {"red", "blue", "green"};
    private static final String[] CHALLENGES = {"تحدي الوحوش", "تحدي الجوع", "يوم الخير"};

    private volatile Phase phase = Phase.STOPPED;
    public static volatile List<String> hud = List.of();
    private boolean paused, step;
    private int recoil;
    private int wait;
    private int left, day = 1, fed, subs;
    private int[] village;
    private final Set<UUID> ateSuhoor = Collections.synchronizedSet(new HashSet<>());
    private final Map<String, Integer> votes = new HashMap<>();
    private final Map<String, Long> cooldown = new HashMap<>();
    private final ConcurrentLinkedQueue<Msg> chat = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> newSubs = new ConcurrentLinkedQueue<>();
    private final Properties config = new Properties();
    private final HttpClient http = HttpClient.newHttpClient();

    @Override
    public void onInitialize() {
        for (String c : COLORS) lantern("lantern_" + c);
        cannonItem();
        loadConfig();

        UseItemCallback.EVENT.register((player, level, hand) -> {
            if (player.getItemInHand(hand).has(DataComponents.FOOD)) {
                if (phase == Phase.FAST && !player.isCreative()) return InteractionResult.FAIL;
                if (phase == Phase.SUHOOR) ateSuhoor.add(player.getUUID());
            }
            return InteractionResult.PASS;
        });

        // feed villagers after iftar
        UseEntityCallback.EVENT.register((player, level, hand, entity, hit) -> {
            var stack = player.getItemInHand(hand);
            if (phase != Phase.IFTAR || !stack.has(DataComponents.FOOD)
                    || !entity.getType().getDescriptionId().equals("entity.minecraft.villager")) return InteractionResult.PASS;
            if (!level.isClientSide()) {
                stack.shrink(1);
                fed++;
                MinecraftServer server = level.getServer();
                title(server, "مائدة الرحمن: " + fed);
                if (fed % 5 == 0) grow(server);
                save(server);
            }
            return InteractionResult.SUCCESS;
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, access, env) -> {
            var root = Commands.literal("ramadan");
            action(root, "start", s -> { paused = false; suhoor(s); });
            action(root, "hud", s -> RamadanHud.visible = !RamadanHud.visible);
            action(root, "stop", s -> { phase = Phase.STOPPED; paused = true; hud = List.of(); run(s, "kill @e[tag=rmd_ms]"); save(s); });
            action(root, "next", s -> left = 1);
            action(root, "food", this::food);
            action(root, "lanterns", s -> { for (String c : COLORS) run(s, "give @a ramadan:lantern_" + c + " 8"); });
            action(root, "cannon", this::cannon);
            root.then(Commands.literal("removecannon").executes(ctx -> {
                var p = ctx.getSource().getPosition();
                run(ctx.getSource().getServer(), String.format(Locale.ROOT,
                        "execute positioned %.2f %.2f %.2f run kill @e[tag=rmd_mc,sort=nearest,limit=1,distance=..6]", p.x, p.y, p.z));
                return 1;
            }));
            action(root, "sambousa", this::sambousa);
            action(root, "decorate", this::decorate);
            action(root, "eid", this::eid);
            root.then(Commands.literal("village").executes(ctx -> {
                var p = ctx.getSource().getPosition();
                village = new int[]{(int) Math.floor(p.x), (int) Math.floor(p.y), (int) Math.floor(p.z)};
                save(ctx.getSource().getServer());
                ctx.getSource().sendSystemMessage(Component.literal("هنا القرية"));
                return 1;
            }));
            // test a chat message without a live stream
            root.then(Commands.literal("chat").then(Commands.argument("msg", StringArgumentType.greedyString()).executes(ctx -> {
                chat.add(new Msg("test" + System.nanoTime(), StringArgumentType.getString(ctx, "msg")));
                return 1;
            })));
            root.then(Commands.literal("sub").then(Commands.argument("name", StringArgumentType.greedyString()).executes(ctx -> {
                newSubs.add(StringArgumentType.getString(ctx, "name"));
                return 1;
            })));
            dispatcher.register(root);
        });

        ServerLifecycleEvents.SERVER_STARTED.register(this::load);
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> { save(s); phase = Phase.STOPPED; hud = List.of(); });
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
    }

    private interface Action { void run(MinecraftServer server); }

    private void action(com.mojang.brigadier.builder.LiteralArgumentBuilder<net.minecraft.commands.CommandSourceStack> root,
                        String name, Action a) {
        root.then(Commands.literal(name).executes(ctx -> { a.run(ctx.getSource().getServer()); return 1; }));
    }

    private static void lantern(String name) {
        Identifier id = Identifier.fromNamespaceAndPath("ramadan", name);
        ResourceKey<Block> blockKey = ResourceKey.create(Registries.BLOCK, id);
        Block block = Registry.register(BuiltInRegistries.BLOCK, blockKey, new LanternBlock(
                BlockBehaviour.Properties.of().setId(blockKey).strength(1f).lightLevel(state -> 15).noOcclusion()));
        ResourceKey<Item> itemKey = ResourceKey.create(Registries.ITEM, id);
        Registry.register(BuiltInRegistries.ITEM, itemKey,
                new BlockItem(block, new Item.Properties().setId(itemKey).useBlockDescriptionPrefix()));
    }

    private static void run(MinecraftServer server, String command) {
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(), command);
    }

    private static void title(MinecraftServer server, String text) {
        run(server, "title @a title {text:\"" + text + "\",color:\"gold\"}");
    }

    // ---------- day cycle ----------
    private int ticksFor(String key, int fallback) {
        try {
            return Math.max(5, Integer.parseInt(config.getProperty(key, "").trim())) * 20;
        } catch (NumberFormatException e) {
            return fallback * 20;
        }
    }

    private void suhoor(MinecraftServer s) {
        if (day > 30) { eid(s); return; }
        phase = Phase.SUHOOR;
        left = ticksFor("suhoor_seconds", 90);
        ateSuhoor.clear();
        votes.clear();
        run(s, "time set 18000");
        title(s, "يوم " + day + " رمضان: اصحى يا نايم");
        run(s, "tellraw @a {text:\"صوتوا: 1 وحوش، 2 جوع، 3 يوم الخير\",color:\"yellow\"}");
        run(s, "kill @e[tag=rmd_ms]");
        run(s, "kill @e[tag=rmd_cannon]");
        display(s, "~3 ~1 ~", "musaharati", "rmd_ms", 2);
    }

    private void fajr(MinecraftServer s) {
        phase = Phase.FAST;
        left = ticksFor("fast_seconds", 600);
        run(s, "kill @e[tag=rmd_ms]");
        run(s, "time set 0");
        title(s, "الفجر أذن: صيام مقبول");
        for (ServerPlayer p : s.getPlayerList().getPlayers()) {
            if (!ateSuhoor.contains(p.getUUID()))
                run(s, "effect give " + p.getScoreboardName() + " minecraft:hunger 30 20");
        }
        int[] count = new int[3];
        votes.values().forEach(v -> count[v]++);
        if (votes.isEmpty()) return;
        int win = 0;
        for (int i = 1; i < 3; i++) if (count[i] > count[win]) win = i;
        run(s, "tellraw @a {text:\"تحدي اليوم: " + CHALLENGES[win] + "\",color:\"red\"}");
        if (win == 0) for (String mob : new String[]{"husk", "husk", "spider"})
            run(s, "execute at @a run summon minecraft:" + mob + " ~8 ~1 ~");
        if (win == 0) sambousa(s);
        if (win == 1) run(s, "effect give @a minecraft:hunger 60 3");
        if (win == 2) run(s, "give @a minecraft:bread 10");
    }

    private void iftar(MinecraftServer s) {
        phase = Phase.IFTAR;
        left = ticksFor("iftar_seconds", 180);
        run(s, "time set 12000");
        cannon(s);
        title(s, "مدفع الإفطار!");
        food(s);
        run(s, "give @a minecraft:emerald 3");
    }

    private void tick(MinecraftServer s) {
        sambousaTick(s);
        if (recoil > 0 && --recoil == 0) { frame(s, "rmd_cannon", "cannon"); frame(s, "rmd_mc", "cannon"); }
        String sub = newSubs.poll();
        if (sub != null) subscriber(s, sub);
        Msg m = chat.poll();
        if (m != null) onChat(s, m);
        if (phase == Phase.STOPPED) {
            // start by itself a few seconds after a player joins
            if (!paused && !s.getPlayerList().getPlayers().isEmpty() && ++wait >= 100) suhoor(s);
            return;
        }
        if (phase == Phase.EID) return;
        if (s.getPlayerList().getPlayers().isEmpty()) return;

        if (phase == Phase.SUHOOR && s.getTickCount() % 8 == 0) {
            step = !step;
            frame(s, "rmd_ms", step ? "musaharati_b" : "musaharati");
            if (step) run(s, "execute as @a at @s run playsound minecraft:block.note_block.basedrum master @s ~ ~ ~ 1 0.8");
        }
        if (s.getTickCount() % 20 == 0) {
            String name = phase == Phase.SUHOOR ? "السحور" : phase == Phase.FAST ? "صيام" : "فطار";
            int toIftar = phase == Phase.FAST ? left : phase == Phase.SUHOOR ? left + ticksFor("fast_seconds", 600) : 0;
            hud = List.of("رمضان يوم " + day + " من 30",
                    "الوقت: " + name,
                    toIftar > 0 ? "باقي على الإفطار " + clock(toIftar) : "صحة وهنا! السحور بعد " + clock(left),
                    "مائدة الرحمن: " + fed,
                    "فوانيس المشتركين: " + subs);
            if (phase == Phase.SUHOOR) {
                double angle = s.getTickCount() / 100.0;
                run(s, String.format(Locale.ROOT, "execute at @p run tp @e[tag=rmd_ms] ~%.2f ~1 ~%.2f",
                        3 * Math.cos(angle), 3 * Math.sin(angle)));
            }
        }
        if (--left > 0) return;
        if (phase == Phase.SUHOOR) fajr(s);
        else if (phase == Phase.FAST) iftar(s);
        else {
            day++;
            save(s);
            suhoor(s);
        }
    }

    private static String clock(int ticks) {
        return String.format(Locale.ROOT, "%d:%02d", ticks / 1200, ticks / 20 % 60);
    }

    private static void display(MinecraftServer s, String where, String model, String tag, float scale) {
        run(s, String.format(Locale.ROOT, "execute at @p run summon minecraft:item_display %s {Tags:[\"%s\"],teleport_duration:20,"
                + "item:{id:\"minecraft:stick\",components:{\"minecraft:item_model\":\"ramadan:%s\"}},"
                + "transformation:{left_rotation:[0f,0f,0f,1f],right_rotation:[0f,0f,0f,1f],translation:[0f,0f,0f],scale:[%.1ff,%.1ff,%.1ff]}}",
                where, tag, model, scale, scale, scale));
    }

    private static void frame(MinecraftServer s, String tag, String model) {
        run(s, "execute as @e[tag=" + tag + "] run data merge entity @s {item:{id:\"minecraft:stick\",components:{\"minecraft:item_model\":\"ramadan:"
                + model + "\"}}}");
    }

    // ---------- sambousa monster: an invisible husk carrying the model ----------
    private void sambousa(MinecraftServer s) {
        run(s, "execute at @p run summon minecraft:husk ~5 ~ ~5 {Tags:[\"rmd_sm\"],CustomName:\"وحش السمبوسة\",PersistenceRequired:1b,"
                + "attributes:[{id:\"minecraft:max_health\",base:40}],Health:40f,"
                + "active_effects:[{id:\"minecraft:invisibility\",duration:-1,show_particles:0b}],"
                + "Passengers:[{id:\"minecraft:item_display\",Tags:[\"rmd_sf\"],"
                + "item:{id:\"minecraft:stick\",components:{\"minecraft:item_model\":\"ramadan:sambousa\"}},"
                + "transformation:{left_rotation:[0f,0f,0f,1f],right_rotation:[0f,0f,0f,1f],translation:[0f,-1f,0f],scale:[2f,2f,2f]}}]}");
    }

    private void sambousaTick(MinecraftServer s) {
        // turn the model with the husk, and remove it once the husk is dead
        run(s, "execute as @e[tag=rmd_sm] at @s on passengers run rotate @s ~ 0");
        run(s, "tag @e[tag=rmd_sf] remove rmd_ride");
        run(s, "execute as @e[tag=rmd_sm] on passengers run tag @s add rmd_ride");
        run(s, "kill @e[tag=rmd_sf,tag=!rmd_ride]");
    }

    // ---------- craftable cannon: use it on a block to place it ----------
    private static void cannonItem() {
        ResourceKey<Item> key = ResourceKey.create(Registries.ITEM, Identifier.fromNamespaceAndPath("ramadan", "cannon"));
        Item item = Registry.register(BuiltInRegistries.ITEM, key, new Item(new Item.Properties().setId(key).stacksTo(16)));
        net.fabricmc.fabric.api.event.player.UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
            var stack = player.getItemInHand(hand);
            if (stack.getItem() != item || level.dimension() != net.minecraft.world.level.Level.OVERWORLD)
                return InteractionResult.PASS;
            if (!level.isClientSide()) {
                var pos = hit.getBlockPos().relative(hit.getDirection());
                run(level.getServer(), String.format(Locale.ROOT, "summon minecraft:item_display %.1f %d %.1f {Tags:[\"rmd_mc\"],"
                        + "Rotation:[%.1ff,0f],item:{id:\"minecraft:stick\",components:{\"minecraft:item_model\":\"ramadan:cannon\"}},"
                        + "transformation:{left_rotation:[0f,0f,0f,1f],right_rotation:[0f,0f,0f,1f],translation:[0f,0f,0f],scale:[2f,2f,2f]}}",
                        pos.getX() + 0.5, pos.getY() + 1, pos.getZ() + 0.5, player.getYRot()));
                if (!player.isCreative()) stack.shrink(1);
            }
            return InteractionResult.SUCCESS;
        });
    }

    // ---------- things ----------
    private void cannon(MinecraftServer s) {
        run(s, "kill @e[tag=rmd_cannon]");
        String where = village == null ? "~4 ~1 ~6" : village[0] + " " + (village[1] + 1) + " " + (village[2] - 4);
        display(s, where, "cannon_fire", "rmd_cannon", 2);
        recoil = 10;
        // the cannons that players placed fire too
        frame(s, "rmd_mc", "cannon_fire");
        run(s, "execute at @e[tag=rmd_mc] run particle minecraft:campfire_cosy_smoke ~ ~0.5 ~ 0.3 0.3 0.3 0.03 40");
        run(s, "execute at @e[tag=rmd_cannon] run particle minecraft:campfire_cosy_smoke ~ ~0.5 ~ 0.3 0.3 0.3 0.03 40");
        run(s, "execute as @a at @s run playsound minecraft:entity.generic.explode master @s ~ ~ ~ 4 0.6");
        run(s, "execute at @a run particle minecraft:explosion_emitter ~ ~6 ~8");
    }

    private void food(MinecraftServer s) {
        dish(s, "dried_kelp", "dates", "تمر", "regeneration", 8, 8);
        dish(s, "honey_bottle", "qamar", "قمر الدين", "resistance", 30, 2);
        dish(s, "mushroom_stew", "ful", "فول", "saturation", 3, 1);
        dish(s, "pumpkin_pie", "konafa", "كنافة", "speed", 30, 3);
        dish(s, "cookie", "qatayef", "قطايف", "jump_boost", 30, 6);
    }

    private void dish(MinecraftServer s, String item, String model, String name, String effect, int seconds, int count) {
        run(s, "give @a minecraft:" + item + "[minecraft:item_model=\"ramadan:" + model + "\",minecraft:item_name=\"" + name + "\",minecraft:consumable={on_consume_effects:"
                + "[{type:\"minecraft:apply_effects\",effects:[{id:\"minecraft:" + effect + "\",duration:" + seconds * 20
                + "}]}]}] " + count);
    }

    private void decorate(MinecraftServer s) {
        if (village == null) { title(s, "اكتب /ramadan village الأول"); return; }
        var random = new Random();
        for (int i = 0; i < 6; i++) {
            int x = village[0] + random.nextInt(17) - 8, z = village[2] + random.nextInt(17) - 8;
            run(s, "setblock " + x + " " + (village[1] + 3) + " " + z + " ramadan:lantern_" + COLORS[i % 3] + " keep");
        }
    }

    private void grow(MinecraftServer s) {
        if (village == null) return;
        run(s, "summon minecraft:villager " + village[0] + " " + village[1] + " " + village[2]);
        decorate(s);
    }

    private void subscriber(MinecraftServer s, String raw) {
        String name = raw.replaceAll("[\"\\\\\\p{Cntrl}\\p{Cf}]", "").trim();
        if (name.isEmpty() || village == null) return;
        if (name.length() > 30) name = name.substring(0, 30);
        int x = village[0] + (subs % 10) * 2, y = village[1], z = village[2] + 10 + (subs / 10) * 2;
        subs++;
        run(s, "setblock " + x + " " + y + " " + z + " minecraft:oak_fence keep");
        run(s, "setblock " + x + " " + (y + 1) + " " + z + " ramadan:lantern_" + COLORS[subs % 3] + " keep");
        run(s, "summon minecraft:text_display " + (x + 0.5) + " " + (y + 2.3) + " " + (z + 0.5)
                + " {billboard:\"center\",text:\"" + name + "\"}");
        title(s, "فانوس جديد: " + name);
        save(s);
    }

    private void eid(MinecraftServer s) {
        phase = Phase.EID;
        run(s, "time set 18000");
        title(s, "عيد مبارك!");
        run(s, "give @a minecraft:cookie[minecraft:item_model=\"ramadan:kahk\",minecraft:item_name=\"كحك العيد\"] 16");
        run(s, "give @a minecraft:emerald 30");
        for (int i = -4; i <= 4; i++) {
            run(s, "execute at @a run summon minecraft:firework_rocket ~" + i * 3 + " ~2 ~6 {LifeTime:30,FireworksItem:{id:\"minecraft:firework_rocket\",count:1,"
                    + "components:{\"minecraft:fireworks\":{explosions:[{shape:\"large_ball\",colors:[16766720,65280]}]}}}}");
        }
        // crescent in the sky
        for (int x = -7; x <= 7; x++) for (int y = -7; y <= 7; y++) {
            if (x * x + y * y <= 49 && (x - 3) * (x - 3) + (y - 2) * (y - 2) > 36)
                run(s, "execute at @p run setblock ~" + x + " ~" + (y + 35) + " ~30 minecraft:glowstone keep");
        }
    }

    // ---------- YouTube chat and subscribers ----------
    private void onChat(MinecraftServer s, Msg m) {
        String text = m.text().replaceAll("\\p{Cf}", "").trim();
        if (phase == Phase.SUHOOR && text.matches("[123١٢٣]")) {
            votes.put(m.author(), Character.getNumericValue(text.charAt(0)) - 1);
            return;
        }
        if (!text.equals("!مدفع") && !text.equals("!زينة")) return;
        long now = System.currentTimeMillis();
        if (now - cooldown.getOrDefault(text, 0L) < 30_000) return;
        cooldown.put(text, now);
        if (text.equals("!مدفع")) cannon(s);
        else decorate(s);
    }

    private void loadConfig() {
        try {
            Path file = FabricLoader.getInstance().getConfigDir().resolve("ramadan.properties");
            if (!Files.exists(file)) Files.writeString(file,
                    "api_key=\nlive_url=\nsub_port=8768\nsuhoor_seconds=90\nfast_seconds=600\niftar_seconds=180\n");
            try (var in = Files.newInputStream(file)) { config.load(in); }
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1",
                    Integer.parseInt(config.getProperty("sub_port", "8768").trim())), 0);
            server.createContext("/sub", ex -> {
                String q = ex.getRequestURI().getRawQuery();
                String site = ex.getRequestHeaders().getFirst("Sec-Fetch-Site");
                boolean ok = (site == null || site.equals("none")) && q != null && q.startsWith("name=");
                if (ok) newSubs.add(URLDecoder.decode(q.substring(5), StandardCharsets.UTF_8));
                ex.sendResponseHeaders(ok ? 200 : 400, -1);
                ex.close();
            });
            server.start();
        } catch (Exception e) {
            System.err.println("[Ramadan] settings or port problem: " + e.getMessage());
        }
        Matcher m = Pattern.compile("(?:v=|youtu\\.be/|/live/)([A-Za-z0-9_-]{11})").matcher(config.getProperty("live_url", ""));
        String key = config.getProperty("api_key", "").trim();
        if (key.isEmpty() || !m.find()) return;
        String video = m.group(1);
        Thread t = new Thread(() -> readChat(key, video), "ramadan-chat");
        t.setDaemon(true);
        t.start();
    }

    private void readChat(String key, String video) {
        String chatId = null, page = null;
        while (true) {
            long wait = 30_000;
            try {
                if (chatId == null) {
                    chatId = get("videos?part=liveStreamingDetails&id=" + video, key).getAsJsonArray("items").get(0)
                            .getAsJsonObject().getAsJsonObject("liveStreamingDetails").get("activeLiveChatId").getAsString();
                    wait = 1000;
                } else {
                    JsonObject body = get("liveChat/messages?part=snippet,authorDetails&liveChatId=" + chatId
                            + (page == null ? "" : "&pageToken=" + page), key);
                    boolean history = page == null;
                    page = body.get("nextPageToken").getAsString();
                    wait = Math.max(10_000, body.get("pollingIntervalMillis").getAsLong());
                    if (!history) for (var item : body.getAsJsonArray("items")) {
                        JsonObject o = item.getAsJsonObject();
                        var text = o.getAsJsonObject("snippet").get("displayMessage");
                        if (text != null) chat.add(new Msg(
                                o.getAsJsonObject("authorDetails").get("channelId").getAsString(), text.getAsString()));
                    }
                }
            } catch (Exception e) {
                System.err.println("[Ramadan] live chat: " + e.getClass().getSimpleName());
            }
            try { Thread.sleep(wait); } catch (InterruptedException e) { return; }
        }
    }

    private JsonObject get(String path, String key) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("https://www.googleapis.com/youtube/v3/" + path + "&key=" + key)).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new Exception("status " + response.statusCode());
        return JsonParser.parseString(response.body()).getAsJsonObject();
    }

    // ---------- saved progress, one file per world ----------
    private Path stateFile(MinecraftServer s) {
        return s.getWorldPath(LevelResource.ROOT).resolve("ramadan.properties");
    }

    private void load(MinecraftServer s) {
        day = 1; fed = 0; subs = 0; village = null; phase = Phase.STOPPED; paused = false; wait = 0; hud = List.of();
        var p = new Properties();
        try (var in = Files.newInputStream(stateFile(s))) {
            p.load(in);
            day = Integer.parseInt(p.getProperty("day", "1"));
            fed = Integer.parseInt(p.getProperty("fed", "0"));
            subs = Integer.parseInt(p.getProperty("subs", "0"));
            paused = Boolean.parseBoolean(p.getProperty("paused", "false"));
            phase = Phase.valueOf(p.getProperty("phase", "STOPPED"));
            left = Integer.parseInt(p.getProperty("left", "0"));
            String[] v = p.getProperty("village", "").split(",");
            if (v.length == 3) village = new int[]{Integer.parseInt(v[0]), Integer.parseInt(v[1]), Integer.parseInt(v[2])};
        } catch (Exception ignored) {
            // new world
        }
    }

    private void save(MinecraftServer s) {
        var p = new Properties();
        p.setProperty("day", "" + day);
        p.setProperty("fed", "" + fed);
        p.setProperty("subs", "" + subs);
        p.setProperty("paused", "" + paused);
        p.setProperty("phase", phase.name());
        p.setProperty("left", "" + left);
        if (village != null) p.setProperty("village", village[0] + "," + village[1] + "," + village[2]);
        try (var out = Files.newOutputStream(stateFile(s))) {
            p.store(out, null);
        } catch (Exception e) {
            System.err.println("[Ramadan] cannot save: " + e.getMessage());
        }
    }
}
