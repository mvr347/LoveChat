package me.lovelace.lovechat.filter.listeners;

import static org.junit.jupiter.api.Assertions.*;

import me.lovelace.lovechat.filter.FilterHost;
import me.lovelace.lovechat.filter.FilterModule;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BookMeta;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

/** Books are filtered even when the core never fires {@code PlayerEditBookEvent}. */
class BookFallbackListenerTest {
    private BookFallbackListener books;
    private PlayerMock player;

    @BeforeEach
    void setUp() {
        ServerMock server = MockBukkit.mock();
        books = new BookFallbackListener(FilterHost.load());
        player = server.addPlayer("Guest");
    }

    @AfterEach
    void tearDown() {
        MockBukkit.unmock();
    }

    private ItemStack book(Material type, String author) {
        ItemStack item = new ItemStack(type);
        BookMeta meta = (BookMeta) item.getItemMeta();
        meta.setPages("ах ты сука");
        if (type == Material.WRITTEN_BOOK) {
            meta.setTitle("сука");
            meta.setAuthor(author);
        }
        item.setItemMeta(meta);
        return item;
    }

    private BookMeta meta(int slot) {
        return (BookMeta) player.getInventory().getItem(slot).getItemMeta();
    }

    @Test
    void anUnsignedBookInTheHotbarIsFiltered() {
        player.getInventory().setItem(3, book(Material.WRITABLE_BOOK, null));
        books.scan(player);
        assertFalse(meta(3).getPage(1).contains("сука"), meta(3).getPage(1));
    }

    @Test
    void theOwnSignedBookIsFilteredTitleIncluded() {
        player.getInventory().setItem(40, book(Material.WRITTEN_BOOK, "Guest"));
        books.scan(player);
        assertFalse(meta(40).getPage(1).contains("сука"), meta(40).getPage(1));
        assertFalse(meta(40).getTitle().contains("сука"), meta(40).getTitle());
    }

    @Test
    void someoneElsesSignedBookIsLeftAlone() {
        player.getInventory().setItem(0, book(Material.WRITTEN_BOOK, "Librarian"));
        books.scan(player);
        assertEquals("ах ты сука", meta(0).getPage(1));
    }
}
