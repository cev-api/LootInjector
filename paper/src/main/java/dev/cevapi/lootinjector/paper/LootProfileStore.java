package dev.cevapi.lootinjector.paper;

import dev.cevapi.lootinjector.common.ChanceUtil;
import dev.cevapi.lootinjector.common.TargetKey;
import dev.cevapi.lootinjector.common.TargetType;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class LootProfileStore {
    private static final String SERIALIZED_TYPE_KEY = "==";
    private static final String ESCAPED_SERIALIZED_TYPE_KEY = "__lootinjector_serialized_type";
    private static final Pattern COMPONENT_ENCHANTMENT_KEY = Pattern.compile(
            "[\\\"']?([a-z0-9_.-]+:[a-z0-9_./-]+)[\\\"']?\\s*:");

    private final JavaPlugin plugin;
    private final File file;
    private final Map<String, StructureLootProfile> profiles = new LinkedHashMap<>();
    private final Map<String, Map<String, Map<String, Object>>> deferredRules = new LinkedHashMap<>();

    public LootProfileStore(@NotNull JavaPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "loot_profiles.yml");
    }

    public synchronized void load() {
        profiles.clear();
        deferredRules.clear();
        if (!file.exists()) {
            save();
            return;
        }
        YamlConfiguration yaml = loadWithoutAutomaticDeserialization();
        if (yaml == null) {
            return;
        }
        ConfigurationSection structures = yaml.getConfigurationSection("targets");
        if (structures == null) {
            return;
        }

        Map<String, Integer> unavailableEnchantments = new LinkedHashMap<>();
        int unavailableItems = 0;
        int invalidItems = 0;
        for (String targetKey : structures.getKeys(false)) {
            ConfigurationSection profileSection = structures.getConfigurationSection(targetKey);
            if (profileSection == null) {
                continue;
            }
            StructureLootProfile profile = new StructureLootProfile(targetKey);
            ConfigurationSection rulesSection = profileSection.getConfigurationSection("rules");
            if (rulesSection != null) {
                for (String ruleId : rulesSection.getKeys(false)) {
                    ConfigurationSection ruleSection = rulesSection.getConfigurationSection(ruleId);
                    if (ruleSection == null) {
                        continue;
                    }
                    String typeRaw = ruleSection.getString("type", LootRuleType.CUSTOM.name());
                    // Legacy OBSERVED entries came from old auto-learning behavior; ignore them completely.
                    if ("OBSERVED".equalsIgnoreCase(typeRaw)) {
                        continue;
                    }
                    LootRuleType type = LootRuleType.fromString(typeRaw);
                    double chance = ChanceUtil.clamp(ruleSection.getDouble("chance", 100.0D));
                    Map<String, Object> serializedRule = sectionToMap(ruleSection);
                    ItemStack item = null;
                    ConfigurationSection itemSection = ruleSection.getConfigurationSection("item");
                    if (itemSection != null) {
                        Map<String, Object> serializedItem = sectionToMap(itemSection);
                        List<String> missing = unavailableEnchantments(serializedItem);
                        if (!missing.isEmpty()) {
                            for (String key : missing) {
                                unavailableEnchantments.merge(key, 1, Integer::sum);
                            }
                            unavailableItems++;
                            deferRule(targetKey, ruleId, serializedRule);
                            continue;
                        }
                        try {
                            item = ItemStack.deserialize(serializedItem);
                        } catch (Throwable ignored) {
                            invalidItems++;
                            deferRule(targetKey, ruleId, serializedRule);
                        }
                    }
                    if (item == null || item.getType().isAir()) {
                        continue;
                    }
                    profile.rules().add(new LootRule(ruleId, type, chance, item));
                }
            }
            profiles.put(targetKey, profile);
        }

        if (!unavailableEnchantments.isEmpty()) {
            plugin.getLogger().warning("Skipped " + unavailableItems + " loot profile item(s) with unavailable enchantments: "
                    + formatCounts(unavailableEnchantments)
                    + ". The rules remain in loot_profiles.yml and will load after those enchantments are registered.");
        }
        if (invalidItems > 0) {
            plugin.getLogger().warning("Skipped " + invalidItems
                    + " loot profile item(s) that could not be deserialized. The rules remain in loot_profiles.yml.");
        }
    }

    public synchronized void save() {
        YamlConfiguration yaml = new YamlConfiguration();
        ConfigurationSection targets = yaml.createSection("targets");
        for (Map.Entry<String, StructureLootProfile> entry : profiles.entrySet()) {
            ConfigurationSection profileSection = targets.createSection(entry.getKey());
            ConfigurationSection rules = profileSection.createSection("rules");
            Map<String, Map<String, Object>> deferred = deferredRules.get(entry.getKey());
            if (deferred != null) {
                for (Map.Entry<String, Map<String, Object>> rule : deferred.entrySet()) {
                    rules.createSection(rule.getKey(), rule.getValue());
                }
            }
            for (LootRule rule : entry.getValue().rules()) {
                ConfigurationSection ruleSection = rules.createSection(rule.id());
                ruleSection.set("type", rule.type().name());
                ruleSection.set("chance", ChanceUtil.clamp(rule.chance()));
                ruleSection.set("item", rule.item());
            }
        }
        try {
            if (!file.getParentFile().exists() && !file.getParentFile().mkdirs()) {
                plugin.getLogger().warning("Could not create LootInjector data folder.");
            }
            yaml.save(file);
        } catch (IOException ex) {
            plugin.getLogger().warning("Failed to save loot_profiles.yml: " + ex.getMessage());
        }
    }

    public synchronized @NotNull StructureLootProfile profile(@NotNull String targetKey) {
        return profiles.computeIfAbsent(targetKey, StructureLootProfile::new);
    }

    public synchronized boolean hasProfile(@NotNull String targetKey) {
        StructureLootProfile profile = profiles.get(targetKey);
        return profile != null && !profile.rules().isEmpty();
    }

    public synchronized @NotNull List<String> configuredTargetKeys(@NotNull TargetType type) {
        List<String> keys = new ArrayList<>();
        for (Map.Entry<String, StructureLootProfile> entry : profiles.entrySet()) {
            if (entry.getValue().rules().isEmpty()) {
                continue;
            }
            if (TargetKey.typeOf(entry.getKey()) == type) {
                keys.add(entry.getKey());
            }
        }
        return keys;
    }

    public synchronized @NotNull List<String> allConfiguredTargetKeys() {
        List<String> keys = new ArrayList<>();
        for (Map.Entry<String, StructureLootProfile> entry : profiles.entrySet()) {
            if (!entry.getValue().rules().isEmpty()) {
                keys.add(entry.getKey());
            }
        }
        return keys;
    }

    public synchronized @NotNull String addRule(@NotNull String targetKey, @NotNull LootRuleType type, double chance, @NotNull ItemStack item) {
        String id = UUID.randomUUID().toString();
        profile(targetKey).rules().add(new LootRule(id, type, ChanceUtil.clamp(chance), item.clone()));
        save();
        return id;
    }

    public synchronized boolean removeRule(@NotNull String targetKey, @NotNull String ruleId) {
        StructureLootProfile profile = profile(targetKey);
        boolean removed = profile.rules().removeIf(rule -> rule.id().equals(ruleId));
        if (removed) {
            save();
        }
        return removed;
    }

    public synchronized void updateChance(@NotNull String targetKey, @NotNull String ruleId, double chance) {
        StructureLootProfile profile = profile(targetKey);
        List<LootRule> rules = profile.rules();
        for (int i = 0; i < rules.size(); i++) {
            LootRule rule = rules.get(i);
            if (rule.id().equals(ruleId)) {
                rules.set(i, new LootRule(rule.id(), rule.type(), ChanceUtil.clamp(chance), rule.item()));
                break;
            }
        }
        save();
    }

    public synchronized void updateItem(@NotNull String targetKey, @NotNull String ruleId, @NotNull ItemStack item) {
        StructureLootProfile profile = profile(targetKey);
        List<LootRule> rules = profile.rules();
        for (int i = 0; i < rules.size(); i++) {
            LootRule rule = rules.get(i);
            if (rule.id().equals(ruleId)) {
                rules.set(i, new LootRule(rule.id(), rule.type(), rule.chance(), item.clone()));
                break;
            }
        }
        save();
    }

    public synchronized void clearRules(@NotNull String targetKey) {
        profile(targetKey).rules().clear();
        deferredRules.remove(targetKey);
        save();
    }

    private void deferRule(@NotNull String targetKey,
                           @NotNull String ruleId,
                           @NotNull Map<String, Object> serializedRule) {
        deferredRules.computeIfAbsent(targetKey, ignored -> new LinkedHashMap<>()).put(ruleId, serializedRule);
    }

    private static @NotNull Map<String, Object> sectionToMap(@NotNull ConfigurationSection section) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (String key : section.getKeys(false)) {
            Object value = section.get(key);
            String restoredKey = key.equals(ESCAPED_SERIALIZED_TYPE_KEY) ? SERIALIZED_TYPE_KEY : key;
            if (value instanceof ConfigurationSection nested) {
                map.put(restoredKey, sectionToMap(nested));
            } else {
                map.put(restoredKey, value);
            }
        }
        return map;
    }

    private YamlConfiguration loadWithoutAutomaticDeserialization() {
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            String contents = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            yaml.loadFromString(escapeSerializedTypeKeys(contents));
            return yaml;
        } catch (IOException | InvalidConfigurationException ex) {
            plugin.getLogger().warning("Failed to load loot_profiles.yml: " + ex.getMessage());
            return null;
        }
    }

    static @NotNull String escapeSerializedTypeKeys(@NotNull String yaml) {
        return yaml.replaceAll("(?m)^([ \\t]*)(?:==|'=='|\"==\")([ \\t]*:)",
                "$1" + ESCAPED_SERIALIZED_TYPE_KEY + "$2");
    }

    private static @NotNull List<String> unavailableEnchantments(@NotNull Map<String, Object> serializedItem) {
        List<String> missing = new ArrayList<>();
        collectUnavailableEnchantments(serializedItem, null, missing);
        return missing;
    }

    private static void collectUnavailableEnchantments(@NotNull Map<?, ?> map,
                                                        String containerName,
                                                        @NotNull List<String> missing) {
        boolean enchantmentMap = "enchants".equals(containerName) || "stored-enchants".equals(containerName);
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object value = entry.getValue();
            if (enchantmentMap) {
                addIfUnavailable(key, missing);
            }
            if (("minecraft:enchantments".equals(key) || "minecraft:stored_enchantments".equals(key))
                    && value instanceof String serializedEnchantments) {
                Matcher matcher = COMPONENT_ENCHANTMENT_KEY.matcher(serializedEnchantments);
                while (matcher.find()) {
                    addIfUnavailable(matcher.group(1), missing);
                }
            }
            if (value instanceof Map<?, ?> nested) {
                collectUnavailableEnchantments(nested, key, missing);
            }
        }
    }

    private static void addIfUnavailable(@NotNull String key, @NotNull List<String> missing) {
        if (!isRegisteredEnchantment(key) && !missing.contains(key)) {
            missing.add(key);
        }
    }

    private static boolean isRegisteredEnchantment(@NotNull String rawKey) {
        NamespacedKey key = NamespacedKey.fromString(rawKey);
        return key != null && Registry.ENCHANTMENT.get(key) != null;
    }

    private static @NotNull String formatCounts(@NotNull Map<String, Integer> counts) {
        List<String> entries = new ArrayList<>(counts.size());
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            entries.add(entry.getKey() + " (" + entry.getValue() + ")");
        }
        return String.join(", ", entries);
    }
}
