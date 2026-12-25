package me.lovelace.lovechat.filter.listeners;

import me.lovelace.lovechat.Lovechat;
import me.lovelace.lovechat.api.LovechatAPI.LovechatDeleteEvent;
import me.lovelace.lovechat.api.LovechatAPI.LovechatMessageEditEvent;
import me.lovelace.lovechat.api.LovechatAPI.LovechatMessageEvent;
import me.lovelace.lovechat.filter.FilterModule;
import me.lovelace.lovechat.filter.filters.FilterEngine;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerEditBookEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.List;

@SuppressWarnings({"deprecation", "UnstableApiUsage"})
public class ChatListener implements Listener {
    private final FilterModule acf;
    private final java.util.concurrent.atomic.AtomicBoolean echoApiWarned = new java.util.concurrent.atomic.AtomicBoolean();

    public ChatListener(FilterModule acf) {
        this.acf = acf;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        acf.getDatabaseManager().preloadGrammarEnabled(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLovechatMessage(LovechatMessageEvent event) {
        String originalText = event.getMessage();
        FilterEngine.ProcessResult result = processChatMessage(event.getPlayer(), originalText);

        if (result.cancelled) {
            event.setCancelled(true);
            return;
        }

        if (!originalText.equals(result.message)) {
            event.setMessage(result.message);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLovechatMessageEdit(LovechatMessageEditEvent event) {
        removeLovechatPacketEcho(event.getMessageId());

        String originalText = event.getNewMessage();
        FilterEngine.ProcessResult result = processEditedChatMessage(event.getPlayer(), originalText);

        if (result.cancelled) {
            event.setCancelled(true);
            return;
        }

        if (!originalText.equals(result.message)) {
            event.setNewMessage(result.message);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onLovechatDelete(LovechatDeleteEvent event) {
        removeLovechatPacketEcho(event.getMessageId());
    }

    private FilterEngine.ProcessResult processChatMessage(Player player, String originalText) {
        FilterEngine.ProcessResult result = acf.getFilterEngine().processChat(player, originalText);
        if (result.cancelled) {
            return result;
        }

        String finalText = result.message;
        if (acf.getConfigManager().isModuleEnabled("grammar-fix") && acf.getGrammarManager().isEnabled(player)) {
            finalText = acf.getGrammarManager().applyGrammar(finalText);
        }

        result.message = finalText;
        return result;
    }

    private FilterEngine.ProcessResult processEditedChatMessage(Player player, String originalText) {
        String finalText = acf.getFilterEngine().processContent(player, originalText, FilterEngine.ContentType.CHAT);
        if (acf.getConfigManager().isModuleEnabled("grammar-fix") && acf.getGrammarManager().isEnabled(player)) {
            finalText = acf.getGrammarManager().applyGrammar(finalText);
        }

        if (acf.getConfigManager().isModuleEnabled("emptymessages-clear")) {
            String clean = finalText.replaceAll("(?i)[&§][0-9a-fk-orx]", "").strip();
            if (clean.isEmpty()) {
                return new FilterEngine.ProcessResult("", true);
            }
        }

        return new FilterEngine.ProcessResult(finalText, false);
    }

    private void removeLovechatPacketEcho(int messageId) {
        try {
            Lovechat.getInstance().removePluginEchoes(messageId);
        } catch (RuntimeException | LinkageError e) {
            // Older LoveChat without the public API: warn once, never break filtering.
            if (echoApiWarned.compareAndSet(false, true)) {
                acf.getLogger().warning("LoveChat does not provide removePluginEchoes (" + e + "); "
                        + "packet echo cleanup is disabled. Update LoveChat.");
            }
        }
    }

    private boolean isOwnAdminCommand(String cmd) {
        var own = acf.host().getCommand("lovechatfilteradmin");
        if (own == null) return false;
        // Both the own prefix and the one of the former separate plugin count.
        String bare = cmd.startsWith(acf.host().getName().toLowerCase() + ":") || cmd.startsWith("lovechatfilter:") ? cmd.substring(cmd.indexOf(':') + 1) : cmd;
        return own.getName().equalsIgnoreCase(bare) || own.getAliases().stream().anyMatch(bare::equalsIgnoreCase);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        if (!isAuthenticated(event.getPlayer())) return;

        String message = event.getMessage();
        if (message.length() < 2) return;

        String[] parts = message.split(" ", 2);
        // A real client always sends the leading "/", but some senders (tests, other plugins running a
        // command line through the event) do not; cutting a letter off the name would let it slip past
        // every command rule below.
        String cmd = (parts[0].startsWith("/") ? parts[0].substring(1) : parts[0]).toLowerCase();

        // 0. Собственная админ-команда плагина: в ней админ сам вводит слова (в том числе мат),
        // и фильтр не должен закрашивать их до выполнения команды. Права на неё проверяет
        // сама команда, поэтому обход фильтра обычному игроку это не даёт.
        if (isOwnAdminCommand(cmd)) return;

        // 1. Полностью игнорируемые команды (для паролей и авторизации)
        List<String> ignored = acf.getConfigManager().getConfig().getStringList("ignore-commands");
        if (ignored.contains(cmd)) return;

        if (parts.length > 1) {
            String args = parts[1];

            // 2. Читаем список команд, где разрешена грамматика
            List<String> grammarAllowed = acf.getConfigManager().getConfig().getStringList("grammar-allowed-commands");
            if (grammarAllowed.isEmpty()) {
                grammarAllowed = List.of("msg", "tell", "w", "r", "reply", "me", "say", "broadcast", "bc");
            }

            if (grammarAllowed.contains(cmd)) {
                // Полная проверка (грамматика, капс, мат, спам)
                FilterEngine.ProcessResult result = acf.getFilterEngine().processChat(event.getPlayer(), args);
                if (result.cancelled) {
                    event.setCancelled(true);
                    return;
                }
                if (!args.equals(result.message)) {
                    event.setMessage(parts[0] + " " + result.message);
                }
            } else {
                // 3. Для всех остальных команд (например /tp)
                // Игнорируем грамматику и капс, проверяем только на мат и рекламу (используем ContentType.ITEM как обход)
                String processedArgs = acf.getFilterEngine().processContent(event.getPlayer(), args, FilterEngine.ContentType.ITEM);
                if (!args.equals(processedArgs)) {
                    event.setMessage(parts[0] + " " + processedArgs);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSignChange(SignChangeEvent event) {
        String[] lines = event.getLines();
        for (int i = 0; i < lines.length; i++) {
            if (lines[i] == null || lines[i].isEmpty()) continue;

            String processed = acf.getFilterEngine().processContent(event.getPlayer(), lines[i], FilterEngine.ContentType.SIGN);
            if (!lines[i].equals(processed)) {
                event.setLine(i, processed);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBookEdit(PlayerEditBookEvent event) {
        BookMeta meta = event.getNewBookMeta();
        if (censorBook(acf, event.getPlayer(), meta, event.isSigning())) {
            event.setNewBookMeta(meta);
            Bukkit.getScheduler().runTask(acf.host(), () -> {
                if (event.getPlayer().isOnline()) {
                    event.getPlayer().updateInventory();
                }
            });
        }
    }

    /** Runs a book's pages (and, when {@code withTitle}, its title) through the filter; true when something changed. */
    static boolean censorBook(FilterModule acf, Player player, BookMeta meta, boolean withTitle) {
        boolean changed = false;

        if (meta.hasPages()) {
            List<String> newPages = new ArrayList<>();
            boolean pagesChanged = false;
            for (String page : meta.getPages()) {
                String processed = acf.getFilterEngine().processContent(player, page, FilterEngine.ContentType.BOOK);
                if (!page.equals(processed)) pagesChanged = true;
                newPages.add(processed);
            }
            if (pagesChanged) {
                meta.setPages(newPages);
                changed = true;
            }
        }

        String title = withTitle && meta.hasTitle() ? meta.getTitle() : null;
        if (title != null) {
            String processed = acf.getFilterEngine().processContent(player, title, FilterEngine.ContentType.BOOK);
            if (!title.equals(processed)) {
                meta.setTitle(processed);
                changed = true;
            }
        }
        return changed;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onAnvilRename(PrepareAnvilEvent event) {
        ItemStack resultItem = event.getResult();
        if (resultItem == null || !resultItem.hasItemMeta()) return;

        ItemMeta meta = resultItem.getItemMeta();
        if (meta != null && meta.hasDisplayName()) {
            Component displayName = meta.displayName();
            if (displayName != null) {
                String originalName = PlainTextComponentSerializer.plainText().serialize(displayName);
                Player player = (Player) event.getView().getPlayer();

                String processed = acf.getFilterEngine().processContent(player, originalName, FilterEngine.ContentType.ITEM);

                if (!originalName.equals(processed)) {
                    meta.displayName(Component.text(processed));
                    resultItem.setItemMeta(meta);
                    event.setResult(resultItem);

                    Bukkit.getScheduler().runTask(acf.host(), () -> {
                        if (player.isOnline()) {
                            player.updateInventory();
                        }
                    });
                }
            }
        }
    }

    private boolean isAuthenticated(Player player) {
        return dev.lovelace.lovecore.api.LoveCore.service(dev.lovelace.lovecore.api.auth.AuthOracle.class)
                .map(oracle -> oracle.isAuthenticated(player.getUniqueId()))
                .orElse(true);
    }
}
