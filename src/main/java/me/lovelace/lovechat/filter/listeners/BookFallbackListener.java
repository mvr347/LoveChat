package me.lovelace.lovechat.filter.listeners;

import me.lovelace.lovechat.filter.FilterModule;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.BookMeta;

/**
 * Filters books on cores that never fire {@code PlayerEditBookEvent} (Soulshale 26.3): the client can only edit a book
 * in the hotbar or the off hand, so those slots are checked once a second and right before the book can leave them
 * (drop, use on a lectern, quit). A signed book is touched only when the player wrote it. On cores with the event the
 * text is already clean and nothing changes.
 */
public final class BookFallbackListener implements Listener {

    private static final int OFF_HAND_SLOT = 40;

    private final FilterModule plugin;

    public BookFallbackListener(FilterModule plugin) {
        this.plugin = plugin;
    }

    public void scanOnline() {
        for (Player player : Bukkit.getOnlinePlayers()) scan(player);
    }

    public void scan(Player player) {
        PlayerInventory inventory = player.getInventory();
        for (int slot = 0; slot < 9; slot++) scanSlot(player, inventory, slot);
        scanSlot(player, inventory, OFF_HAND_SLOT);
    }

    private void scanSlot(Player player, PlayerInventory inventory, int slot) {
        ItemStack item = inventory.getItem(slot);
        if (censor(player, item)) inventory.setItem(slot, item);
    }

    private boolean censor(Player player, ItemStack item) {
        if (item == null) return false;
        boolean signed = item.getType() == Material.WRITTEN_BOOK;
        if (!signed && item.getType() != Material.WRITABLE_BOOK) return false;
        if (!(item.getItemMeta() instanceof BookMeta meta)) return false;
        if (signed && !player.getName().equals(meta.getAuthor())) return false;
        if (!ChatListener.censorBook(plugin, player, meta, signed)) return false;
        item.setItemMeta(meta);
        return true;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) {
        ItemStack item = event.getItemDrop().getItemStack();
        if (censor(event.getPlayer(), item)) event.getItemDrop().setItemStack(item);
    }

    // Not ignoreCancelled: a click into the air arrives "cancelled" although the book is still used.
    @EventHandler(priority = EventPriority.LOW)
    public void onUse(PlayerInteractEvent event) {
        if (event.getItem() != null) scan(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        scan(event.getPlayer());
    }
}
