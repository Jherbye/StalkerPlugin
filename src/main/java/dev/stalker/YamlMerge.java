package dev.stalker;

import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/** Adds options that an update introduced to a data file, without touching anything the owner changed. */
final class YamlMerge {

    private YamlMerge() { }

    /** Returns how many options were added. A timestamped backup is saved first. */
    static int merge(StalkerPlugin plugin, String resourceName) {
        File f = new File(plugin.getDataFolder(), resourceName);
        if (!f.exists()) return 0;
        try (InputStream in = plugin.getResource(resourceName)) {
            if (in == null) return 0;
            YamlConfiguration def = YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8));
            YamlConfiguration cur = YamlConfiguration.loadConfiguration(f);
            List<String> missing = new ArrayList<>();
            for (String key : def.getKeys(true)) {
                if (def.isConfigurationSection(key)) continue;
                if (cur.contains(key)) continue;
                boolean blocked = false;                              // owner turned a parent into a plain value
                String[] parts = key.split("\\.");
                StringBuilder path = new StringBuilder();
                for (int i = 0; i < parts.length - 1; i++) {
                    if (i > 0) path.append('.');
                    path.append(parts[i]);
                    if (cur.contains(path.toString()) && !cur.isConfigurationSection(path.toString())) { blocked = true; break; }
                }
                if (!blocked) missing.add(key);
            }
            if (missing.isEmpty()) return 0;
            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            Files.copy(f.toPath(), new File(plugin.getDataFolder(), resourceName + ".backup-" + stamp).toPath());
            for (String key : missing) cur.set(key, def.get(key));
            cur.save(f);
            plugin.getLogger().info(resourceName + " updated: added " + missing.size() + " new entr" + (missing.size() == 1 ? "y" : "ies") + " (old file backed up).");
            return missing.size();
        } catch (Exception e) {
            plugin.getLogger().warning("Could not update " + resourceName + ": " + e.getMessage());
            return 0;
        }
    }
}
