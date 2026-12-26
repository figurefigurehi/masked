package dev.mask;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.plugin.java.JavaPlugin;

public class MaskPlugin extends JavaPlugin implements Listener {
    private record Hit(UUID attacker, long time) {}

    private record Skin(String value, String signature) {}

    private final Map<UUID, PlayerProfile> originals = new HashMap<>();
    private final Set<UUID> restoreOnRespawn = new HashSet<>();
    private final Map<UUID, Hit> lastHits = new HashMap<>();
    private final Map<UUID, UUID> waiting = new HashMap<>(); // holder -> attacker who is choosing
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private File file;
    private YamlConfiguration names; // survives relogs and restarts

    @Override
    public void onEnable() {
        saveDefaultConfig();
        file = new File(getDataFolder(), "names.yml");
        names = YamlConfiguration.loadConfiguration(file);
        getServer().getPluginManager().registerEvents(this, this);
        if (getConfig().getString("skin-value", "").isBlank()) {
            getLogger().warning("No black skin set in config.yml. An empty skin box gives a default skin.");
        }
    }

    @Override
    public void onDisable() {
        for (Player player : Bukkit.getOnlinePlayers()) restore(player);
    }

    private void save() {
        try {
            names.save(file);
        } catch (IOException e) {
            getLogger().warning("Could not save names.yml: " + e.getMessage());
        }
    }

    private void forget(UUID id) {
        names.set(id.toString(), null);
        save();
    }

    private void disguise(Player player, String name, Skin skin) {
        originals.putIfAbsent(player.getUniqueId(), player.getPlayerProfile());
        PlayerProfile profile = Bukkit.createProfileExact(player.getUniqueId(), name);
        if (!skin.value().isBlank()) {
            profile.setProperty(new ProfileProperty("textures", skin.value(), skin.signature()));
        }
        player.setPlayerProfile(profile);
        player.displayName(Component.text(name));
        player.playerListName(Component.text(name));
    }

    private void restore(Player player) {
        PlayerProfile original = originals.remove(player.getUniqueId());
        if (original == null) return;
        player.setPlayerProfile(original);
        player.displayName(null);
        player.playerListName(null);
    }

    private static boolean onAltar(Player player) {
        Block gold = player.getLocation().subtract(0, 0.1, 0).getBlock();
        if (gold.getType() != Material.GOLD_BLOCK) return false;
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) {
                if ((x != 0 || z != 0) && gold.getRelative(x, 0, z).getType() != Material.LIME_STAINED_GLASS) {
                    return false;
                }
            }
        }
        return true;
    }

    // ---------------- who popped it ----------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHit(EntityDamageEvent event) {
        // the causing entity is the player behind a sword, arrow, TNT and so on
        if (event.getEntity() instanceof Player holder
                && event.getDamageSource().getCausingEntity() instanceof Player attacker && attacker != holder) {
            lastHits.put(holder.getUniqueId(), new Hit(attacker.getUniqueId(), System.currentTimeMillis()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPop(EntityResurrectEvent event) {
        EquipmentSlot hand = event.getHand();
        if (!(event.getEntity() instanceof Player holder) || hand == null) return;
        ItemStack totem = holder.getInventory().getItem(hand);
        if (totem.getEnchantmentLevel(Enchantment.INFINITY) < 1 || !onAltar(holder)) return;
        Hit hit = lastHits.get(holder.getUniqueId());
        if (hit == null || System.currentTimeMillis() - hit.time() > 5000) return; // nobody attacked
        Player attacker = Bukkit.getPlayer(hit.attacker());
        if (attacker == null) return;
        UUID holderId = holder.getUniqueId();
        waiting.put(holderId, attacker.getUniqueId());
        Bukkit.getScheduler().runTask(this, () -> ask(attacker, holderId));
    }

    // ---------------- the attacker's window ----------------

    private static DialogInput field(String key, String label) {
        return DialogInput.text(key, Component.text(label)).initial("").maxLength(16).build();
    }

    private void ask(Player attacker, UUID holder) {
        DialogAction enter = DialogAction.customClick((view, audience) -> {
            String name = view.getText("name");
            String skin = view.getText("skin");
            Bukkit.getScheduler().runTask(this, () -> choose(attacker, holder, name, skin));
        }, ClickCallback.Options.builder().uses(1).lifetime(Duration.ofMinutes(5)).build());

        attacker.showDialog(Dialog.create(factory -> factory.empty()
                .base(DialogBase.builder(Component.text("Change who they are"))
                        .inputs(List.of(field("name", "Their new name"),
                                field("skin", "Skin of username (empty = black)")))
                        .build())
                .type(DialogType.confirmation(
                        ActionButton.builder(Component.text("Enter")).action(enter).build(),
                        ActionButton.builder(Component.text("Cancel")).build()))));
    }

    private boolean stillWaiting(Player attacker, UUID holder) {
        return attacker.isOnline() && attacker.getUniqueId().equals(waiting.get(holder))
                && Bukkit.getPlayer(holder) != null;
    }

    private void retry(Player attacker, UUID holder, String problem) {
        attacker.sendMessage(problem);
        ask(attacker, holder);
    }

    private void choose(Player attacker, UUID holder, String name, String skinName) {
        if (!stillWaiting(attacker, holder) || name == null) return;
        String skin = skinName == null ? "" : skinName.trim();
        if (!name.matches("[A-Za-z0-9_]{1,16}") || !skin.matches("[A-Za-z0-9_]{0,16}")) {
            retry(attacker, holder, "Use up to 16 letters, numbers or _");
            return;
        }
        Player other = Bukkit.getPlayerExact(name);
        if (other != null && !other.getUniqueId().equals(holder) && !getConfig().getBoolean("allow-online-names")) {
            retry(attacker, holder, "Someone online is using that name.");
            return;
        }
        if (skin.isEmpty()) {
            apply(attacker, holder, name, new Skin(getConfig().getString("skin-value", ""),
                    getConfig().getString("skin-signature", "")));
            return;
        }
        // ask Mojang off the main thread so the server doesn't freeze
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            Skin found = fetchSkin(skin);
            Bukkit.getScheduler().runTask(this, () -> {
                if (!stillWaiting(attacker, holder)) return;
                if (found == null) retry(attacker, holder, "Couldn't get a skin for " + skin);
                else apply(attacker, holder, name, found);
            });
        });
    }

    private void apply(Player attacker, UUID id, String name, Skin skin) {
        Player holder = Bukkit.getPlayer(id);
        if (holder == null || holder.isDead()) return;
        waiting.remove(id);
        getLogger().info(attacker.getName() + " renamed " + holder.getName() + " (" + id + ") to " + name);
        disguise(holder, name, skin);
        names.set(id + ".name", name);
        names.set(id + ".value", skin.value());
        names.set(id + ".signature", skin.signature());
        save();
    }

    // ---------------- skins ----------------

    private JsonObject get(String url) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return response.statusCode() == 200 ? JsonParser.parseString(response.body()).getAsJsonObject() : null;
    }

    /** NameMC shows Mojang's skins, so this asks Mojang directly. Works on cracked servers too. */
    private Skin fetchSkin(String username) {
        try {
            JsonObject account = get("https://api.mojang.com/users/profiles/minecraft/" + username);
            if (account == null) return null;
            JsonObject profile = get("https://sessionserver.mojang.com/session/minecraft/profile/"
                    + account.get("id").getAsString() + "?unsigned=false");
            if (profile == null) return null;
            for (JsonElement element : profile.getAsJsonArray("properties")) {
                JsonObject property = element.getAsJsonObject();
                if (property.get("name").getAsString().equals("textures")) {
                    return new Skin(property.get("value").getAsString(), property.get("signature").getAsString());
                }
            }
        } catch (Exception e) {
            getLogger().warning("Skin lookup failed: " + e.getMessage());
        }
        return null;
    }

    // ---------------- staying changed until death ----------------

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        originals.remove(player.getUniqueId()); // a fresh login has the real profile
        String id = player.getUniqueId().toString();
        String name = names.getString(id + ".name");
        if (name == null) return;
        Skin skin = new Skin(names.getString(id + ".value", ""), names.getString(id + ".signature", ""));
        Bukkit.getScheduler().runTask(this, () -> disguise(player, name, skin));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent event) {
        UUID id = event.getEntity().getUniqueId();
        waiting.remove(id);
        lastHits.remove(id);
        if (!names.contains(id.toString())) return;
        forget(id);
        restoreOnRespawn.add(id);
    }

    @EventHandler
    public void onRespawn(PlayerPostRespawnEvent event) {
        if (restoreOnRespawn.remove(event.getPlayer().getUniqueId())) restore(event.getPlayer());
    }

    /** For staff: /unmask <player> (their current or real name) */
    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length != 1) return false;
        for (Player player : Bukkit.getOnlinePlayers()) {
            PlayerProfile original = originals.get(player.getUniqueId());
            if (player.getName().equalsIgnoreCase(args[0])
                    || (original != null && args[0].equalsIgnoreCase(original.getName()))) {
                forget(player.getUniqueId());
                restore(player);
                return true;
            }
        }
        sender.sendMessage("Player not online.");
        return true;
    }

    /** Lets a normal anvil put an Infinity book on a totem. */
    @EventHandler
    public void onAnvil(PrepareAnvilEvent event) {
        ItemStack first = event.getInventory().getItem(0);
        ItemStack second = event.getInventory().getItem(1);
        if (first == null || second == null || first.getType() != Material.TOTEM_OF_UNDYING
                || first.getEnchantmentLevel(Enchantment.INFINITY) > 0
                || !(second.getItemMeta() instanceof EnchantmentStorageMeta book)
                || !book.hasStoredEnchant(Enchantment.INFINITY)) {
            return;
        }
        ItemStack result = first.clone();
        result.addUnsafeEnchantment(Enchantment.INFINITY, 1);
        event.setResult(result);
        if (event.getView() instanceof AnvilView view) view.setRepairCost(5);
    }
}
