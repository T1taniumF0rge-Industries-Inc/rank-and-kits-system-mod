# Rank & Kits System

A server-side Fabric mod for Minecraft **1.21.11**. It provides a persistent seasonal top-three qualification ladder, custom player/team nameplate prefixes, and operator-managed shulker-defined reward kits.

## Compatibility

- Minecraft `1.21.11`
- Java `21`
- Fabric Loader `0.18.4`
- Fabric API `0.141.7+1.21.11`
- Fabric Loom `1.14.10`
- Official Mojang mappings

Install the mod and Fabric API on the **server only**. Players do not need the mod on their clients. There is no client entrypoint or custom client networking.

## Ranking rules

The default qualification threshold is **3 unique player victims**.

- Each victim UUID is counted once per killer, and only while that player is still qualifying.
- The first player to reach the threshold receives `#1`, the second receives `#2`, and the third receives `#3`.
- Qualification order is persisted as a monotonic sequence, so timestamp ties cannot change the order.
- As soon as a player qualifies, their unique-victim set is cleared and no additional kills are tracked for them during that season.
- Later qualifiers are recorded but do not displace the top three.
- `/ranks reset` starts a new season and resets qualification progress while preserving tags, kits, and kit cooldowns.

Nameplate prefix order:

```text
{TEAM} #1 [TAG] PlayerName
```

The mod uses vanilla scoreboard teams for prefixes. It manages each online player's scoreboard-team membership while active; another plugin or mod that also rewrites player team membership may conflict with it.

## Commands

### Player commands

| Command | Description |
|---|---|
| `/ranks stats` | Your qualification progress or completed season status. |
| `/ranks leaderboard` | Display the current top three. |
| `/kits status` | Show your rank, kit availability, and cooldown. |
| `/kits claim` | Claim your configured reward kit when eligible and ready. |

### Operator commands (permission level 2)

| Command | Description |
|---|---|
| `/ranks reset` | Start a new ranking season. |
| `/ranks threshold <kills>` | Change the unique-kill threshold. A reset is required first if the current season has progress. |
| `/ranks tag set <player> <text>` | Set a player's `[TAG]`. || `/ranks tag color <player> <color>` | Set tag color, e.g. `GOLD`, `AQUA`, or `RED`. |
| `/ranks tag clear <player>` | Clear the player tag. |
| `/ranks team set <player> <text>` | Set a player's `{TEAM}` tag. |
| `/ranks team color <player> <color>` | Set team-tag color. |
| `/ranks team clear <player>` | Clear the team tag. |
| `/ranks rankcolor <1-3> <color>` | Set a rank color. |
| `/ranks reload` | Reload JSON configuration. |
| `/kits adminpanel` | Display kit administration commands. |
| `/kits set <1-3>` | Save validated contents from the shulker box in your main hand. The box is not consumed. |
| `/kits clear <1-3>` | Remove a rank's reward kit. |
| `/kits cooldown <hours>` | Set the global claim cooldown (default `48`). |

## Preparing reward kits

1. Fill a shulker box with the supplies and basic equipment you want that rank to receive.
2. Hold it in your main hand and run `/kits set 1`, `/kits set 2`, or `/kits set 3` as an operator.
3. Players in the matching top-three position can use `/kits claim` once every 48 hours by default.

The framework currently accepts a conservative allowlist of vanilla food, building materials, utility supplies, and unenchanted basic armor. Unsupported items, nested containers, modded items, and stacks with disallowed components are rejected at setup and revalidated at claim time. This keeps the default reward path predictable; extend `isAllowedRewardItem` in `RankKitsMod.java` if your server needs a different item policy.

Saved item stacks use Minecraft's registry-aware `ItemStack.CODEC` so supported item components survive restarts. Kit contents are delivered individually; items that do not fit are dropped at the player's location. The original admin shulker is left untouched.

Example basic kit: bread, cooked food, stone, planks, torches, ladders, scaffolding, and unenchanted iron armor.

## Configuration and persistence

The mod creates these files in the active world's `data/` directory:

- `rankkits-config.json`: qualification threshold, kit cooldown, and rank colors.
- `rankkits-data.json`: player/team tags, qualification order, unqualified players' unique victim UUIDs, saved reward kits, and claim timestamps.

Example config:

```json
{
  "qualificationKills": 3,
  "cooldownHours": 48,
  "rankColors": ["GOLD", "AQUA", "LIGHT_PURPLE"]
}
```

Persistent writes use a temporary file followed by an atomic replace where supported. Kit claims save the cooldown before delivery to prevent reconnect-based duplicate claims. If the save fails, the claim is not delivered.

## Build locally

Requires JDK 21 and Gradle 9.2.1 or later compatible with Loom 1.14.10:

```bash
gradle --no-daemon clean build
```

The remapped server mod JAR and sources JAR are written to `build/libs/`. GitHub Actions runs the same build automatically on pushes and pull requests, then uploads the JARs as workflow artifacts. Build outputs are not committed to this repository.

## Implementation notes

- `fabric.mod.json` declares `environment: "server"`; there is no client entrypoint.
- Kill attribution uses Fabric's server-side `ServerLivingEntityEvents.AFTER_DEATH` and the causing entity from `DamageSource`.
- Unique victim UUIDs are retained only for players who have not yet qualified.
- Shulker contents use `DataComponents.CONTAINER` / `ItemContainerContents` and `ItemStack.CODEC` with registry-aware `RegistryOps`.
- Commands use Fabric's command registration callback and operator permission checks.
