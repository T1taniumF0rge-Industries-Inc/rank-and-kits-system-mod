package com.titanium.rankkits;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.serialization.JsonOps;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.Team;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Server-only ranks, player/team prefixes, and non-combat reward kits.
 * All mutable state is accessed from the Minecraft server thread.
 */
public final class RankKitsMod implements ModInitializer {
    public static final String MOD_ID = "rankkits";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Map<UUID, PlayerData> PLAYERS = new HashMap<>();
    private static final Map<Integer, JsonArray> KITS = new HashMap<>();
    private static final Map<UUID, Long> LAST_CLAIM = new HashMap<>();

    private static MinecraftServer server;
    private static Path dataFile;
    private static Path configFile;
    private static int qualificationKills = 3;
    private static int cooldownHours = 48;
    private static long nextQualificationOrder = 1L;
    private static final String[] RANK_COLORS = {"GOLD", "AQUA", "LIGHT_PURPLE"};

    /* Explicit vanilla-only allowlist for ordinary food, building and utility supplies. */
    private static final Set<String> FOOD_ITEMS = Set.of(
            "apple", "bread", "carrot", "potato", "baked_potato", "cooked_beef",
            "cooked_porkchop", "cooked_chicken", "cooked_mutton", "cooked_rabbit",
            "cooked_cod", "cooked_salmon", "cookie", "pumpkin_pie", "melon_slice",
            "sweet_berries", "glow_berries", "dried_kelp", "beetroot_soup",
            "mushroom_stew", "rabbit_stew"
    );
    private static final Set<String> SUPPLY_ITEMS = Set.of(
            "stone", "cobblestone", "dirt", "coarse_dirt", "rooted_dirt", "grass_block",
            "sand", "red_sand", "gravel", "glass", "glass_pane", "bricks", "stone_bricks",
            "moss_block", "moss_carpet", "crafting_table", "furnace", "chest", "barrel",
            "bookshelf", "chiseled_bookshelf", "torch", "soul_torch", "lantern",
            "soul_lantern", "ladder", "scaffolding", "paper", "book", "compass", "clock",
            "map", "empty_map", "bucket", "water_bucket"
    );
    private static final Set<String> BASIC_ARMOR_ITEMS = Set.of(
            "leather_helmet", "leather_chestplate", "leather_leggings", "leather_boots",
            "chainmail_helmet", "chainmail_chestplate", "chainmail_leggings", "chainmail_boots",
            "iron_helmet", "iron_chestplate", "iron_leggings", "iron_boots",
            "golden_helmet", "golden_chestplate", "golden_leggings", "golden_boots",
            "diamond_helmet", "diamond_chestplate", "diamond_leggings", "diamond_boots",
            "turtle_helmet"
    );

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(s -> {
            server = s;
            Path dataDirectory = s.getWorldPath(LevelResource.ROOT).resolve("data");
            dataFile = dataDirectory.resolve("rankkits-data.json");
            configFile = dataDirectory.resolve("rankkits-config.json");
            PLAYERS.clear();
            KITS.clear();
            LAST_CLAIM.clear();
            nextQualificationOrder = 1L;
            loadConfig();
            loadData();
            applyAllTags();
            s.getPlayerList().getPlayers().forEach(RankKitsMod::applyTag);
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(s -> {
            saveData();
            saveConfig();
            server = null;
            dataFile = null;
            configFile = null;
        });

        ServerPlayConnectionEvents.JOIN.register((handler, sender, s) -> applyTag(handler.player));

        ServerLivingEntityEvents.AFTER_DEATH.register((entity, damageSource) -> {
            if (!(entity instanceof ServerPlayer victim)) return;
            Entity attacker = damageSource.getEntity();
            if (!(attacker instanceof ServerPlayer killer)) return;
            if (killer.getUUID().equals(victim.getUUID())) return;

            PlayerData data = getData(killer);
            if (data.qualificationOrder > 0L) return; // Qualification is a one-time phase.

            if (!data.uniqueVictims.add(victim.getUUID())) return;
            if (data.uniqueVictims.size() >= qualificationKills) {
                data.qualificationOrder = nextQualificationOrder++;
                data.uniqueVictims.clear(); // Stop tracking victims once the player qualifies.
                int rank = rankOf(killer.getUUID());
                Component message = Component.literal("✦ ").withStyle(ChatFormatting.GOLD)
                        .append(Component.literal(killer.getGameProfile().name()).withStyle(ChatFormatting.WHITE))
                        .append(Component.literal(" has qualified for the season!").withStyle(ChatFormatting.YELLOW));
                if (rank > 0) {
                    message = Component.literal("✦ ").withStyle(ChatFormatting.GOLD)
                            .append(Component.literal(killer.getGameProfile().name()).withStyle(ChatFormatting.WHITE))
                            .append(Component.literal(" secured rank #" + rank + "!").withStyle(colorOf(RANK_COLORS[rank - 1]), ChatFormatting.BOLD));
                }
                broadcast(message);
                applyAllTags();
            }
            saveData();
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            registerRankCommands(dispatcher);
            registerKitCommands(dispatcher);
        });
    }

    private static void registerRankCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        var root = Commands.literal("ranks");

        root.then(Commands.literal("reset").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2)))).executes(context -> {
            Map<UUID, Long> previousOrders = new HashMap<>();
            Map<UUID, Set<UUID>> previousVictims = new HashMap<>();
            for (Map.Entry<UUID, PlayerData> entry : PLAYERS.entrySet()) {
                previousOrders.put(entry.getKey(), entry.getValue().qualificationOrder);
                previousVictims.put(entry.getKey(), new LinkedHashSet<>(entry.getValue().uniqueVictims));
                entry.getValue().uniqueVictims.clear();
                entry.getValue().qualificationOrder = 0L;
            }
            long previousNextOrder = nextQualificationOrder;
            nextQualificationOrder = 1L;
            if (!saveData()) {
                nextQualificationOrder = previousNextOrder;
                for (Map.Entry<UUID, PlayerData> entry : PLAYERS.entrySet()) {
                    entry.getValue().qualificationOrder = previousOrders.getOrDefault(entry.getKey(), 0L);
                    entry.getValue().uniqueVictims.clear();
                    entry.getValue().uniqueVictims.addAll(previousVictims.getOrDefault(entry.getKey(), Set.of()));
                }
                return fail(context.getSource(), "Could not save the season reset. The previous rankings have been restored.");
            }
            applyAllTags();
            context.getSource().sendSuccess(() -> Component.literal(
                    "New rank season started. Player/team tags, kits and kit cooldowns were preserved."
            ).withStyle(ChatFormatting.GREEN), true);
            return 1;
        }));

        root.then(Commands.literal("threshold").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2))))
                .then(Commands.argument("unique_kills", IntegerArgumentType.integer(1, 1000)).executes(context -> {
                    if (hasSeasonProgress()) {
                        return fail(context.getSource(), "A season is already in progress. Run /ranks reset before changing the threshold.");
                    }
                    int previousThreshold = qualificationKills;
                    qualificationKills = IntegerArgumentType.getInteger(context, "unique_kills");
                    if (!saveConfig()) {
                        qualificationKills = previousThreshold;
                        return fail(context.getSource(), "Could not write the config file. The previous threshold remains active.");
                    }
                    context.getSource().sendSuccess(() -> Component.literal(
                            "Qualification threshold set to " + qualificationKills + " unique player kills."
                    ).withStyle(ChatFormatting.GREEN), true);
                    return 1;
                })));

        var tag = Commands.literal("tag");
        tag.then(Commands.literal("set").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2))))
                .then(Commands.argument("player", EntityArgument.player())
                        .then(Commands.argument("text", StringArgumentType.greedyString()).executes(context -> {
                            ServerPlayer target = EntityArgument.getPlayer(context, "player");
                            PlayerData data = getData(target);
                            data.tag = cleanTag(StringArgumentType.getString(context, "text"), 16);
                            applyTag(target);
                            saveData();
                            context.getSource().sendSuccess(() -> Component.literal("Updated player tag for " + target.getGameProfile().name() + ".").withStyle(ChatFormatting.GREEN), true);
                            return 1;
                        }))));
        tag.then(Commands.literal("clear").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2))))
                .then(Commands.argument("player", EntityArgument.player()).executes(context -> {
                    ServerPlayer target = EntityArgument.getPlayer(context, "player");
                    getData(target).tag = "";
                    applyTag(target);
                    saveData();
                    context.getSource().sendSuccess(() -> Component.literal("Player tag cleared.").withStyle(ChatFormatting.GREEN), true);
                    return 1;
                })));
        tag.then(Commands.literal("color").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2))))
                .then(Commands.argument("player", EntityArgument.player())
                        .then(Commands.argument("color", StringArgumentType.word()).executes(context -> {
                            ServerPlayer target = EntityArgument.getPlayer(context, "player");
                            String color = validColor(StringArgumentType.getString(context, "color"));
                            if (color == null) return fail(context.getSource(), "Unknown color. Use a ChatFormatting color name such as GOLD, AQUA or RED.");
                            getData(target).tagColor = color;
                            applyTag(target);
                            saveData();
                            context.getSource().sendSuccess(() -> Component.literal("Player tag color set to " + color + ".").withStyle(ChatFormatting.GREEN), true);
                            return 1;
                        }))));
        root.then(tag);

        var team = Commands.literal("team");
        team.then(Commands.literal("set").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2))))
                .then(Commands.argument("player", EntityArgument.player())
                        .then(Commands.argument("text", StringArgumentType.greedyString()).executes(context -> {
                            ServerPlayer target = EntityArgument.getPlayer(context, "player");
                            getData(target).team = cleanTag(StringArgumentType.getString(context, "text"), 16);
                            applyTag(target);
                            saveData();
                            context.getSource().sendSuccess(() -> Component.literal("Updated team tag for " + target.getGameProfile().name() + ".").withStyle(ChatFormatting.GREEN), true);
                            return 1;
                        }))));
        team.then(Commands.literal("clear").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2))))
                .then(Commands.argument("player", EntityArgument.player()).executes(context -> {
                    ServerPlayer target = EntityArgument.getPlayer(context, "player");
                    getData(target).team = "";
                    applyTag(target);
                    saveData();
                    context.getSource().sendSuccess(() -> Component.literal("Team tag cleared.").withStyle(ChatFormatting.GREEN), true);
                    return 1;
                })));
        team.then(Commands.literal("color").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2))))
                .then(Commands.argument("player", EntityArgument.player())
                        .then(Commands.argument("color", StringArgumentType.word()).executes(context -> {
                            ServerPlayer target = EntityArgument.getPlayer(context, "player");
                            String color = validColor(StringArgumentType.getString(context, "color"));
                            if (color == null) return fail(context.getSource(), "Unknown color. Use a ChatFormatting color name.");
                            getData(target).teamColor = color;
                            applyTag(target);
                            saveData();
                            context.getSource().sendSuccess(() -> Component.literal("Team tag color set to " + color + ".").withStyle(ChatFormatting.GREEN), true);
                            return 1;
                        }))));
        root.then(team);

        root.then(Commands.literal("rankcolor").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2))))
                .then(Commands.argument("rank", IntegerArgumentType.integer(1, 3))
                        .then(Commands.argument("color", StringArgumentType.word()).executes(context -> {
                            int rank = IntegerArgumentType.getInteger(context, "rank");
                            String color = validColor(StringArgumentType.getString(context, "color"));
                            if (color == null) return fail(context.getSource(), "Unknown color. Use a ChatFormatting color name.");
                            String previousColor = RANK_COLORS[rank - 1];
                            RANK_COLORS[rank - 1] = color;
                            if (!saveConfig()) {
                                RANK_COLORS[rank - 1] = previousColor;
                                return fail(context.getSource(), "Could not write the config file. The previous rank color remains active.");
                            }
                            applyAllTags();
                            context.getSource().sendSuccess(() -> Component.literal("Rank #" + rank + " color set to " + color + ".").withStyle(ChatFormatting.GREEN), true);
                            return 1;
                        }))));

        root.then(Commands.literal("leaderboard").executes(context -> {
            List<Map.Entry<UUID, PlayerData>> ranked = qualifiedPlayers();
            context.getSource().sendSuccess(() -> Component.literal("✦ SEASON TOP THREE ✦").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD), false);
            if (ranked.isEmpty()) {
                context.getSource().sendSuccess(() -> Component.literal(
                        "Nobody has qualified yet. The threshold is " + qualificationKills + " unique player kills."
                ).withStyle(ChatFormatting.GRAY), false);
            } else {
                int shown = Math.min(3, ranked.size());
                for (int i = 0; i < shown; i++) {
                    final int rank = i + 1;
                    PlayerData player = ranked.get(i).getValue();
                    String name = player.lastKnownName;
                    int count = qualificationKills;
                    context.getSource().sendSuccess(() -> Component.literal("#" + rank + "  ")
                            .withStyle(colorOf(RANK_COLORS[rank - 1]), ChatFormatting.BOLD)
                            .append(Component.literal(name).withStyle(ChatFormatting.WHITE))
                            .append(Component.literal("  ·  qualified with " + count + " unique kills").withStyle(ChatFormatting.GRAY)), false);
                }
            }
            return 1;
        }));

        root.then(Commands.literal("stats").executes(context -> {
            ServerPlayer player = context.getSource().getPlayerOrException();
            PlayerData data = getData(player);
            int rank = rankOf(player.getUUID());
            if (data.qualificationOrder > 0L) {
                String status = rank > 0 ? "#" + rank : "qualified outside the top three";
                context.getSource().sendSuccess(() -> Component.literal("Season status: " + status + ". Qualification tracking is complete.").withStyle(ChatFormatting.AQUA), false);
            } else {
                int progress = data.uniqueVictims.size();
                context.getSource().sendSuccess(() -> Component.literal(
                        "Unique player kills toward qualification: " + progress + "/" + qualificationKills + " · Rank: unranked"
                ).withStyle(ChatFormatting.AQUA), false);
            }
            return 1;
        }));

        root.then(Commands.literal("reload").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2)))).executes(context -> {
            int previousThreshold = qualificationKills;
            loadConfig();
            if (qualificationKills != previousThreshold && hasSeasonProgress()) {
                qualificationKills = previousThreshold;
                saveConfig();
                applyAllTags();
                return fail(context.getSource(), "Config reloaded, but the threshold was not changed because this season has progress. Run /ranks reset first.");
            }
            applyAllTags();
            context.getSource().sendSuccess(() -> Component.literal("Rank & Kits configuration reloaded.").withStyle(ChatFormatting.GREEN), true);
            return 1;
        }));

        dispatcher.register(root);
    }

    private static void registerKitCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        var root = Commands.literal("kits");

        root.then(Commands.literal("claim").executes(context -> claimKit(context.getSource())));
        root.then(Commands.literal("status").executes(context -> {
            ServerPlayer player = context.getSource().getPlayerOrException();
            int rank = rankOf(player.getUUID());
            long remaining = remainingCooldown(player.getUUID(), System.currentTimeMillis());
            String cooldown = remaining <= 0L ? "READY" : formatDuration(remaining);
            boolean configured = rank > 0 && KITS.containsKey(rank);
            context.getSource().sendSuccess(() -> Component.literal(
                    "Rank: " + (rank == 0 ? "unranked" : "#" + rank) +
                    " · Reward kit: " + (configured ? "configured" : "unavailable") +
                    " · Cooldown: " + cooldown
            ).withStyle(ChatFormatting.AQUA), false);
            return 1;
        }));

        root.then(Commands.literal("adminpanel").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2)))).executes(context -> {
            context.getSource().sendSuccess(() -> Component.literal("✦ RANK & KITS ADMIN ✦").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD), false);
            context.getSource().sendSuccess(() -> Component.literal("Hold a filled shulker box and run /kits set <1|2|3>.").withStyle(ChatFormatting.YELLOW), false);
            context.getSource().sendSuccess(() -> Component.literal("/kits clear <1|2|3>  ·  /kits cooldown <hours>").withStyle(ChatFormatting.YELLOW), false);
            context.getSource().sendSuccess(() -> Component.literal("/kits status  ·  /kits claim  ·  /ranks leaderboard  ·  /ranks reset").withStyle(ChatFormatting.GRAY), false);
            context.getSource().sendSuccess(() -> Component.literal("Only approved non-combat vanilla supplies are accepted. Kits are saved as item stacks and delivered individually.").withStyle(ChatFormatting.DARK_GRAY), false);
            return 1;
        }));

        root.then(Commands.literal("set").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2))))
                .then(Commands.argument("rank", IntegerArgumentType.integer(1, 3)).executes(context -> {
                    ServerPlayer player = context.getSource().getPlayerOrException();
                    int rank = IntegerArgumentType.getInteger(context, "rank");
                    ItemStack held = player.getMainHandItem();
                    if (held.isEmpty() || !(held.getItem() instanceof BlockItem blockItem) || !(blockItem.getBlock() instanceof ShulkerBoxBlock)) {
                        return fail(context.getSource(), "Hold a filled shulker box in your main hand. The box is not consumed.");
                    }

                    ItemContainerContents contents = held.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY);
                    List<ItemStack> accepted = new ArrayList<>();
                    int rejected = 0;
                    for (ItemStack item : contents.nonEmptyItems()) {
                        if (isAllowedRewardItem(item)) accepted.add(item.copy());
                        else rejected++;
                    }
                    if (rejected > 0) {
                        return fail(context.getSource(), "That shulker contains " + rejected + " unsupported item stack(s). Only approved non-combat vanilla supplies can be saved.");
                    }
                    if (accepted.isEmpty()) return fail(context.getSource(), "The shulker is empty. Add approved food, building or utility supplies first.");

                    RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, player.registryAccess());
                    JsonArray encodedKit = new JsonArray();
                    for (ItemStack item : accepted) {
                        JsonElement encoded = ItemStack.CODEC.encodeStart(ops, item).result().orElse(null);
                        if (encoded == null) return fail(context.getSource(), "Minecraft could not serialize one of the shulker's item stacks. Nothing was saved.");
                        encodedKit.add(encoded);
                    }
                    JsonArray previousKit = KITS.put(rank, encodedKit);
                    if (!saveData()) {
                        if (previousKit == null) KITS.remove(rank);
                        else KITS.put(rank, previousKit);
                        return fail(context.getSource(), "Could not save the kit data. The previous kit configuration remains active.");
                    }
                    context.getSource().sendSuccess(() -> Component.literal(
                            "Saved rank #" + rank + " reward kit with " + accepted.size() + " item stacks."
                    ).withStyle(ChatFormatting.GREEN), true);
                    return 1;
                })));

        root.then(Commands.literal("clear").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2))))
                .then(Commands.argument("rank", IntegerArgumentType.integer(1, 3)).executes(context -> {
                    int rank = IntegerArgumentType.getInteger(context, "rank");
                    JsonArray previousKit = KITS.remove(rank);
                    if (!saveData()) {
                        if (previousKit != null) KITS.put(rank, previousKit);
                        return fail(context.getSource(), "Could not save the kit data. The previous kit configuration remains active.");
                    }
                    context.getSource().sendSuccess(() -> Component.literal("Cleared reward kit for rank #" + rank + ".").withStyle(ChatFormatting.GREEN), true);
                    return 1;
                })));

        root.then(Commands.literal("cooldown").requires(source -> source.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(2))))
                .then(Commands.argument("hours", IntegerArgumentType.integer(1, 720)).executes(context -> {
                    int previousCooldown = cooldownHours;
                    cooldownHours = IntegerArgumentType.getInteger(context, "hours");
                    if (!saveConfig()) {
                        cooldownHours = previousCooldown;
                        return fail(context.getSource(), "Could not write the config file. The previous cooldown remains active.");
                    }
                    context.getSource().sendSuccess(() -> Component.literal("Kit cooldown set to " + cooldownHours + " hours.").withStyle(ChatFormatting.GREEN), true);
                    return 1;
                })));

        dispatcher.register(root);
    }

    private static int claimKit(CommandSourceStack source) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        int rank = rankOf(player.getUUID());
        if (rank == 0) return fail(source, "You are not in the top three. Qualify through " + qualificationKills + " unique player kills first.");

        JsonArray encodedKit = KITS.get(rank);
        if (encodedKit == null || encodedKit.isEmpty()) return fail(source, "The reward kit for your rank has not been configured yet.");

        long now = System.currentTimeMillis();
        long remaining = remainingCooldown(player.getUUID(), now);
        if (remaining > 0L) return fail(source, "Your reward kit is on cooldown for another " + formatDuration(remaining) + ".");

        RegistryOps<JsonElement> ops = RegistryOps.create(JsonOps.INSTANCE, player.registryAccess());
        List<ItemStack> decoded = new ArrayList<>();
        for (JsonElement element : encodedKit) {
            ItemStack item = ItemStack.CODEC.parse(ops, element).result().orElse(ItemStack.EMPTY);
            if (item.isEmpty() || !isAllowedRewardItem(item)) {
                return fail(source, "The saved reward kit contains an invalid or unsupported item. Ask an operator to configure it again.");
            }
            decoded.add(item);
        }
        if (decoded.isEmpty()) return fail(source, "The configured reward kit is empty.");

        // Persist the claim before delivery to avoid reconnect-based duplicate claims.
        Long previousClaim = LAST_CLAIM.put(player.getUUID(), now);
        if (!saveData()) {
            if (previousClaim == null) LAST_CLAIM.remove(player.getUUID());
            else LAST_CLAIM.put(player.getUUID(), previousClaim);
            return fail(source, "Could not save your claim cooldown. No items were delivered; ask an operator to check server storage.");
        }
        for (ItemStack item : decoded) {
            ItemStack remainder = item.copy();
            player.getInventory().add(remainder);
            if (!remainder.isEmpty()) player.drop(remainder, false);
        }
        source.sendSuccess(() -> Component.literal(
                "✦ Rank #" + rank + " reward claimed. Next claim in " + cooldownHours + " hours."
        ).withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD), false);
        return 1;
    }

    /** Allow basic supplies and ordinary protection; never accept combat-weapon items. */
    private static boolean isAllowedRewardItem(ItemStack stack) {
        if (stack.isEmpty()) return true;
        Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        if (id == null || !"minecraft".equals(id.getNamespace())) return false;
        String path = id.getPath();

        boolean armor = BASIC_ARMOR_ITEMS.contains(path);
        boolean allowed = armor || FOOD_ITEMS.contains(path) || SUPPLY_ITEMS.contains(path) || isBuildingMaterial(path);
        if (!allowed) return false;

        // Armor is deliberately limited to named basic vanilla pieces above.
        // The rejected components exclude weapon behavior, ranged projectiles, shields and containers.
        if (stack.has(DataComponents.WEAPON)
                || stack.has(DataComponents.PIERCING_WEAPON)
                || stack.has(DataComponents.KINETIC_WEAPON)
                || stack.has(DataComponents.ATTACK_RANGE)
                || stack.has(DataComponents.BLOCKS_ATTACKS)
                || stack.has(DataComponents.CONTAINER)
                || stack.has(DataComponents.BUNDLE_CONTENTS)
                || stack.has(DataComponents.CHARGED_PROJECTILES)
                || stack.has(DataComponents.FIREWORKS)
                || stack.has(DataComponents.FIREWORK_EXPLOSION)
                || stack.has(DataComponents.POTION_CONTENTS)
                || stack.hasNonDefault(DataComponents.ENCHANTMENTS)
                || stack.hasNonDefault(DataComponents.STORED_ENCHANTMENTS)
                || stack.has(DataComponents.UNBREAKABLE)) return false;

        // Only approved armor may carry the default vanilla equipment/armor components.
        return armor
                ? !stack.hasNonDefault(DataComponents.ATTRIBUTE_MODIFIERS)
                    && !stack.hasNonDefault(DataComponents.EQUIPPABLE)
                : !stack.has(DataComponents.ATTRIBUTE_MODIFIERS) && !stack.has(DataComponents.EQUIPPABLE);
    }

    private static boolean isBuildingMaterial(String path) {
        return path.endsWith("_planks")
                || path.endsWith("_wool")
                || path.endsWith("_terracotta")
                || path.endsWith("_concrete")
                || path.endsWith("_concrete_powder")
                || path.endsWith("_glass")
                || path.endsWith("_glass_pane")
                || path.endsWith("_carpet")
                || path.endsWith("_log")
                || path.endsWith("_wood")
                || path.endsWith("_leaves")
                || path.endsWith("_sapling")
                || path.endsWith("_stairs")
                || path.endsWith("_slab")
                || path.endsWith("_fence")
                || path.endsWith("_fence_gate")
                || path.endsWith("_door")
                || path.endsWith("_trapdoor");
    }

    private static PlayerData getData(ServerPlayer player) {
        PlayerData data = PLAYERS.computeIfAbsent(player.getUUID(), id -> new PlayerData());
        data.lastKnownName = player.getGameProfile().name();
        return data;
    }

    private static int rankOf(UUID uuid) {
        List<Map.Entry<UUID, PlayerData>> qualified = qualifiedPlayers();
        for (int i = 0; i < Math.min(3, qualified.size()); i++) {
            if (qualified.get(i).getKey().equals(uuid)) return i + 1;
        }
        return 0;
    }

    private static List<Map.Entry<UUID, PlayerData>> qualifiedPlayers() {
        List<Map.Entry<UUID, PlayerData>> result = new ArrayList<>();
        for (Map.Entry<UUID, PlayerData> entry : PLAYERS.entrySet()) {
            if (entry.getValue().qualificationOrder > 0L) result.add(entry);
        }
        result.sort(Comparator.comparingLong(entry -> entry.getValue().qualificationOrder));
        return result;
    }

    private static boolean hasSeasonProgress() {
        for (PlayerData player : PLAYERS.values()) {
            if (player.qualificationOrder > 0L || !player.uniqueVictims.isEmpty()) return true;
        }
        return false;
    }

    private static void applyAllTags() {
        if (server != null) server.getPlayerList().getPlayers().forEach(RankKitsMod::applyTag);
    }

    private static void applyTag(ServerPlayer player) {
        if (server == null) return;
        PlayerData data = getData(player);
        Scoreboard scoreboard = server.getScoreboard();
        String teamName = "rk_" + player.getUUID().toString().replace("-", "").substring(0, 12);
        PlayerTeam team = scoreboard.getPlayerTeam(teamName);
        if (team == null) team = scoreboard.addPlayerTeam(teamName);

        MutableComponent prefix = Component.empty();
        if (!data.team.isBlank()) {
            prefix = prefix.append(Component.literal("{" + data.team + "} ")
                    .withStyle(colorOf(data.teamColor), ChatFormatting.BOLD));
        }
        int rank = rankOf(player.getUUID());
        if (rank > 0) {
            prefix = prefix.append(Component.literal("#" + rank + " ")
                    .withStyle(colorOf(RANK_COLORS[rank - 1]), ChatFormatting.BOLD));
        }
        if (!data.tag.isBlank()) {
            prefix = prefix.append(Component.literal("[" + data.tag + "] ")
                    .withStyle(colorOf(data.tagColor), ChatFormatting.BOLD));
        }
        team.setPlayerPrefix(prefix);
        team.setNameTagVisibility(Team.Visibility.ALWAYS);
        scoreboard.addPlayerToTeam(player.getScoreboardName(), team);
    }

    private static long remainingCooldown(UUID playerId, long now) {
        long lastClaim = LAST_CLAIM.getOrDefault(playerId, 0L);
        if (lastClaim <= 0L) return 0L;
        long cooldown = cooldownMillis();
        long elapsed = Math.max(0L, now - lastClaim); // A backwards system-clock change never shortens a cooldown.
        return Math.max(0L, cooldown - elapsed);
    }

    private static void loadConfig() {
        if (configFile == null) return;
        if (!Files.exists(configFile)) {
            saveConfig();
            return;
        }
        try (Reader reader = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
            qualificationKills = clamp(json, "qualificationKills", qualificationKills, 1, 1000);
            cooldownHours = clamp(json, "cooldownHours", cooldownHours, 1, 720);
            if (json.has("rankColors") && json.get("rankColors").isJsonArray()) {
                JsonArray colors = json.getAsJsonArray("rankColors");
                for (int i = 0; i < Math.min(3, colors.size()); i++) {
                    if (!colors.get(i).isJsonPrimitive()) continue;
                    String color = validColor(colors.get(i).getAsString());
                    if (color != null) RANK_COLORS[i] = color;
                }
            }
        } catch (Exception exception) {
            log("Could not load config; existing/default settings remain active: " + exception.getMessage());
        }
    }

    private static int clamp(JsonObject json, String key, int fallback, int minimum, int maximum) {
        if (!json.has(key)) return fallback;
        try {
            return Math.max(minimum, Math.min(maximum, json.get(key).getAsInt()));
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static boolean saveConfig() {
        if (configFile == null) return false;
        JsonObject json = new JsonObject();
        json.addProperty("qualificationKills", qualificationKills);
        json.addProperty("cooldownHours", cooldownHours);
        JsonArray colors = new JsonArray();
        for (String color : RANK_COLORS) colors.add(color);
        json.add("rankColors", colors);
        return writeJsonAtomically(configFile, json);
    }

    private static void loadData() {
        if (dataFile == null || !Files.exists(dataFile)) return;
        try (Reader reader = Files.newBufferedReader(dataFile, StandardCharsets.UTF_8)) {
            JsonObject root = JsonParser.parseReader(reader).getAsJsonObject();
            if (root.has("players") && root.get("players").isJsonArray()) {
                for (JsonElement element : root.getAsJsonArray("players")) {
                    try {
                        JsonObject object = element.getAsJsonObject();
                        UUID uuid = UUID.fromString(object.get("uuid").getAsString());
                        PlayerData player = new PlayerData();
                        player.lastKnownName = getString(object, "name", "Unknown");
                        player.tag = cleanTag(getString(object, "tag", ""), 16);
                        player.tagColor = safeColor(getString(object, "tagColor", "AQUA"), "AQUA");
                        player.team = cleanTag(getString(object, "team", ""), 16);
                        player.teamColor = safeColor(getString(object, "teamColor", "DARK_AQUA"), "DARK_AQUA");
                        player.qualificationOrder = object.has("qualificationOrder") ? Math.max(0L, object.get("qualificationOrder").getAsLong()) : 0L;
                        if (player.qualificationOrder == 0L && object.has("uniqueVictims") && object.get("uniqueVictims").isJsonArray()) {
                            for (JsonElement victim : object.getAsJsonArray("uniqueVictims")) {
                                try { player.uniqueVictims.add(UUID.fromString(victim.getAsString())); }
                                catch (IllegalArgumentException ignored) { /* Skip malformed UUID. */ }
                            }
                        }
                        PLAYERS.put(uuid, player);
                    } catch (Exception exception) {
                        log("Skipped one malformed player entry: " + exception.getMessage());
                    }
                }
            }

            if (root.has("kits") && root.get("kits").isJsonObject()) {
                JsonObject kits = root.getAsJsonObject("kits");
                for (int rank = 1; rank <= 3; rank++) {
                    String key = String.valueOf(rank);
                    if (kits.has(key) && kits.get(key).isJsonArray()) KITS.put(rank, kits.getAsJsonArray(key));
                }
            }

            if (root.has("cooldowns") && root.get("cooldowns").isJsonObject()) {
                for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject("cooldowns").entrySet()) {
                    try {
                        LAST_CLAIM.put(UUID.fromString(entry.getKey()), Math.max(0L, entry.getValue().getAsLong()));
                    } catch (Exception ignored) {
                        log("Skipped malformed kit cooldown entry for " + entry.getKey());
                    }
                }
            }

            long highestOrder = PLAYERS.values().stream().mapToLong(player -> player.qualificationOrder).max().orElse(0L);
            long savedNext = root.has("nextQualificationOrder") ? Math.max(1L, root.get("nextQualificationOrder").getAsLong()) : 1L;
            nextQualificationOrder = Math.max(savedNext, highestOrder + 1L);
        } catch (Exception exception) {
            log("Could not load data; a fresh data set will be used: " + exception.getMessage());
            PLAYERS.clear();
            KITS.clear();
            LAST_CLAIM.clear();
            nextQualificationOrder = 1L;
        }
    }

    private static boolean saveData() {
        if (dataFile == null) return false;
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", 2);
        root.addProperty("nextQualificationOrder", nextQualificationOrder);

        JsonArray players = new JsonArray();
        for (Map.Entry<UUID, PlayerData> entry : PLAYERS.entrySet()) {
            PlayerData player = entry.getValue();
            JsonObject object = new JsonObject();
            object.addProperty("uuid", entry.getKey().toString());
            object.addProperty("name", player.lastKnownName);
            object.addProperty("tag", player.tag);
            object.addProperty("tagColor", player.tagColor);
            object.addProperty("team", player.team);
            object.addProperty("teamColor", player.teamColor);
            object.addProperty("qualificationOrder", player.qualificationOrder);
            JsonArray victims = new JsonArray();
            for (UUID victim : player.uniqueVictims) victims.add(victim.toString());
            object.add("uniqueVictims", victims);
            players.add(object);
        }
        root.add("players", players);

        JsonObject kits = new JsonObject();
        for (Map.Entry<Integer, JsonArray> entry : KITS.entrySet()) kits.add(String.valueOf(entry.getKey()), entry.getValue());
        root.add("kits", kits);

        JsonObject cooldowns = new JsonObject();
        for (Map.Entry<UUID, Long> entry : LAST_CLAIM.entrySet()) cooldowns.addProperty(entry.getKey().toString(), entry.getValue());
        root.add("cooldowns", cooldowns);
        return writeJsonAtomically(dataFile, root);
    }

    private static boolean writeJsonAtomically(Path destination, JsonObject json) {
        if (destination == null) return false;
        Path temporary = destination.resolveSibling(destination.getFileName() + ".tmp");
        try {
            Files.createDirectories(destination.getParent());
            try (Writer writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                GSON.toJson(json, writer);
            }
            try {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicMoveUnsupported) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException exception) {
            log("Could not save " + destination.getFileName() + ": " + exception.getMessage());
            try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
            return false;
        }
    }

    private static String getString(JsonObject object, String key, String fallback) {
        try { return object.has(key) ? object.get(key).getAsString() : fallback; }
        catch (RuntimeException ignored) { return fallback; }
    }

    private static String cleanTag(String input, int maxLength) {
        String clean = input.replaceAll("[\\r\\n\\t]", " ")
                .replaceAll("§[0-9A-FK-ORa-fk-or]", "")
                .replaceAll("\\s{2,}", " ")
                .trim();
        return clean.length() > maxLength ? clean.substring(0, maxLength) : clean;
    }

    private static String validColor(String input) {
        try {
            ChatFormatting formatting = ChatFormatting.valueOf(input.toUpperCase(Locale.ROOT));
            return formatting.isColor() ? formatting.name() : null;
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static String safeColor(String input, String fallback) {
        String color = validColor(input);
        return color == null ? fallback : color;
    }

    private static ChatFormatting colorOf(String name) {
        try { return ChatFormatting.valueOf(name.toUpperCase(Locale.ROOT)); }
        catch (Exception ignored) { return ChatFormatting.WHITE; }
    }

    private static long cooldownMillis() {
        return cooldownHours * 60L * 60L * 1000L;
    }

    private static String formatDuration(long millis) {
        long minutes = Math.max(1L, millis / 60_000L);
        long hours = minutes / 60L;
        long days = hours / 24L;
        if (days > 0L) return days + "d " + (hours % 24L) + "h";
        if (hours > 0L) return hours + "h " + (minutes % 60L) + "m";
        return minutes + "m";
    }

    private static int fail(CommandSourceStack source, String message) {
        source.sendFailure(Component.literal(message).withStyle(ChatFormatting.RED));
        return 0;
    }

    private static void broadcast(Component message) {
        if (server != null) server.getPlayerList().broadcastSystemMessage(message, false);
    }

    private static void log(String message) {
        System.err.println("[RankKits] " + message);
    }

    private static final class PlayerData {
        private String lastKnownName = "Unknown";
        private String tag = "";
        private String tagColor = "AQUA";
        private String team = "";
        private String teamColor = "DARK_AQUA";
        private long qualificationOrder;
        private final Set<UUID> uniqueVictims = new LinkedHashSet<>();
    }
}
