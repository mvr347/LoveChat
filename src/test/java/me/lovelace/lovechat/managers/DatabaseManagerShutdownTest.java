package me.lovelace.lovechat.managers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Writes that are still queued when the server stops must reach the database. close() used to raise the shutdown
 * flag first, which turned every queued write into a no-op.
 */
class DatabaseManagerShutdownTest {

    private static int scalar(File db, String sql) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db.getAbsolutePath());
             Statement s = c.createStatement();
             ResultSet r = s.executeQuery(sql)) {
            return r.next() ? r.getInt(1) : -1;
        }
    }

    @Test
    void queuedWritesSurviveClose(@TempDir Path dir) throws Exception {
        File db = dir.resolve("chat.db").toFile();
        DatabaseManager manager = new DatabaseManager(Logger.getLogger("test"), db);
        manager.init();

        UUID player = UUID.randomUUID();
        int logRows = 400;
        int counts = 250;
        // Far more work than the single DB thread can finish before close() is called right behind it.
        for (int i = 1; i <= logRows; i++) manager.logMessage(i, player, "message " + i);
        for (int i = 0; i < counts; i++) manager.incrementMessageCount(player);
        manager.saveDefaultChannel(player, "global");

        manager.close();

        assertEquals(logRows, scalar(db, "SELECT COUNT(*) FROM messages"),
                "log rows queued before close() must be written");
        assertEquals(counts, scalar(db, "SELECT message_count FROM player_stats WHERE uuid = '" + player + "'"),
                "message counts queued before close() must be flushed");
        assertEquals(1, scalar(db, "SELECT COUNT(*) FROM player_settings WHERE uuid = '" + player + "'"),
                "settings queued before close() must be written");
    }

    @Test
    void closeIsSafeToCallOnAManagerWithNothingQueued(@TempDir Path dir) throws Exception {
        DatabaseManager manager = new DatabaseManager(Logger.getLogger("test"), dir.resolve("empty.db").toFile());
        manager.init();
        manager.close();
        // A write after close must not throw into the caller (the plugin is already disabled).
        manager.incrementMessageCount(UUID.randomUUID());
        manager.logMessage(1, UUID.randomUUID(), "late");
    }
}
