package me.lovelace.lovechat.filter.managers;

import me.lovelace.lovechat.filter.FilterModule;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

public class ConfigManager {
    private final FilterModule plugin;
    private FileConfiguration config;
    private FileConfiguration messages;

    public ConfigManager(FilterModule plugin) {
        this.plugin = plugin;
        loadFiles();
    }

    public void loadFiles() {
        plugin.saveDefaultConfig();
        File msgFile = new File(plugin.getDataFolder(), "messages.yml");
        if (!msgFile.exists()) plugin.saveResource("messages.yml");

        plugin.reloadConfig();
        config = plugin.getConfig();
        messages = YamlConfiguration.loadConfiguration(msgFile);

        // Подтягиваем дефолты из встроенного ресурса, чтобы новые ключи
        // работали даже если файл на диске был создан старой версией плагина
        try (InputStream stream = plugin.getResource("messages.yml")) {
            if (stream != null) {
                YamlConfiguration defaults = YamlConfiguration.loadConfiguration(
                        new InputStreamReader(stream, StandardCharsets.UTF_8));
                messages.setDefaults(defaults);
            }
        } catch (IOException e) {
            plugin.getLogger().warning("Failed to load default messages from messages.yml: " + e.getMessage());
        }
    }

    public void reloadConfig() {
        loadFiles();
    }

    public boolean isModuleEnabled(String module) {
        return config.getBoolean("modules." + module, false);
    }

    /**
     * Возвращает "сырую" строку сообщения без префикса плагина.
     * Используется для баннеров справки (шапка/подвал), которые не должны
     * дублировать префикс на каждой строке.
     */
    public String getRawMsg(String path) {
        // getString(path, def) ignores the bundled defaults, so keys added after the file was written were lost
        String raw = messages.getString(path);
        return raw != null ? raw : "<red>Message not found: " + path + "</red>";
    }

    public void sendMessage(CommandSender sender, String path, String placeholder, String value) {
        String raw = java.util.Objects.requireNonNullElse(messages.getString(path), "");

        if (raw.isEmpty() || raw.equalsIgnoreCase("NONE")) return;

        if (placeholder != null && value != null) {
            raw = raw.replace(placeholder, value);
        }

        String prefix = java.util.Objects.requireNonNullElse(messages.getString("prefix"), "");
        if (prefix.equalsIgnoreCase("NONE")) prefix = "";

        sender.sendMessage(MiniMessage.miniMessage().deserialize(prefix + raw));
    }

    /**
     * Same as {@link #sendMessage(CommandSender, String, String, String)} with several placeholders.
     * Values are escaped, so a word an admin typed (or a player wrote) can never inject MiniMessage tags.
     */
    public void sendMessage(CommandSender sender, String path, java.util.Map<String, String> values) {
        String raw = java.util.Objects.requireNonNullElse(messages.getString(path), "");
        if (raw.isEmpty() || raw.equalsIgnoreCase("NONE")) return;
        for (var entry : values.entrySet()) {
            raw = raw.replace("{" + entry.getKey() + "}", MiniMessage.miniMessage().escapeTags(entry.getValue()));
        }
        String prefix = java.util.Objects.requireNonNullElse(messages.getString("prefix"), "");
        if (prefix.equalsIgnoreCase("NONE")) prefix = "";
        sender.sendMessage(MiniMessage.miniMessage().deserialize(prefix + raw));
    }

    public FileConfiguration getConfig() { return config; }

    @SuppressWarnings("unused")
    public FileConfiguration getMessages() { return messages; }
}
