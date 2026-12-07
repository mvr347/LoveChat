package me.lovelace.lovechat.managers;

import me.lovelace.lovechat.Lovechat;

import java.io.File;
import java.sql.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public class DatabaseManager {
    private final Lovechat plugin;
    private Connection connection;
    private final ExecutorService dbExecutor = Executors.newSingleThreadExecutor();
    private volatile boolean isShuttingDown = false;

    // dbExecutor has an unbounded queue and every chat message used to add two tasks that each hold the text.
    // Message counts are therefore coalesced per player into one flush task, and message-log inserts are capped:
    // when SQLite stalls, losing a log row is better than the queue (and the heap) growing without limit.
    private static final int MAX_PENDING_LOG_WRITES = 5000;
    private final ConcurrentHashMap<UUID, Integer> pendingCounts = new ConcurrentHashMap<>();
    private final AtomicBoolean countFlushScheduled = new AtomicBoolean();
    private final AtomicInteger pendingLogWrites = new AtomicInteger();
    private final AtomicInteger droppedLogWrites = new AtomicInteger();
    private volatile int maxMessageIdAtStartup = 0;

    private final java.util.logging.Logger logger;
    /** Set only by the test constructor; production resolves the file from the plugin config. */
    private final File dbFileOverride;

    public DatabaseManager(Lovechat plugin) {
        this.plugin = plugin;
        this.logger = plugin.getLogger();
        this.dbFileOverride = null;
    }

    /** Test seam: a manager that needs no running plugin, only a logger and a database file. */
    DatabaseManager(java.util.logging.Logger logger, File dbFile) {
        this.plugin = null;
        this.logger = logger;
        this.dbFileOverride = dbFile;
    }

    public void init() {
        try {
            File dbFile;
            if (dbFileOverride != null) {
                dbFile = dbFileOverride;
                File parent = dbFile.getAbsoluteFile().getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) logger.warning("Error creating folder");
            } else {
                File dataFolder = plugin.getDataFolder();
                if (!dataFolder.exists() && !dataFolder.mkdirs()) logger.warning("Error creating folder");
                dbFile = new File(dataFolder, plugin.getConfig().getString("database.file", "chat.db"));
            }
            connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
            createTables();
            // Code-review fix: read the highest persisted message id at startup so the in-memory
            // id counter (ChatHistoryManager) can be seeded past it, instead of always restarting
            // at 1 and colliding with rows from before the restart that the hourly cleanup sweep
            // hasn't purged yet (which made the INSERT below fail its PRIMARY KEY constraint).
            try (Statement stmt = connection.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT COALESCE(MAX(id), 0) FROM messages")) {
                if (rs.next()) maxMessageIdAtStartup = rs.getInt(1);
            }
        } catch (SQLException e) {
            logger.severe("SQLite error: " + e.getMessage());
            connection = null;
        }
    }

    /** Highest {@code messages.id} found in the database at {@link #init()} time, or 0 if the
     *  table was empty/unreadable. Used to seed {@code ChatHistoryManager}'s message-id counter. */
    public int getMaxMessageIdAtStartup() { return maxMessageIdAtStartup; }

    /** All DB methods below run on {@code dbExecutor} (single-threaded, so no explicit
     *  synchronization is needed between them) — but a caller can still race against
     *  {@link #close()}, or against a connection that never got initialized in the first
     *  place if {@link #init()} failed. Guards every query. */
    private boolean notReady() {
        return connection == null || isShuttingDown;
    }
    private void createTables() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("CREATE TABLE IF NOT EXISTS messages (id INTEGER PRIMARY KEY, player_uuid TEXT, content TEXT, timestamp LONG)");
            stmt.execute("CREATE TABLE IF NOT EXISTS ignores (uuid_from TEXT, uuid_to TEXT, PRIMARY KEY(uuid_from, uuid_to))");
            stmt.execute("CREATE TABLE IF NOT EXISTS player_settings (uuid TEXT PRIMARY KEY, default_channel TEXT)");
            stmt.execute("CREATE TABLE IF NOT EXISTS player_tags (uuid TEXT PRIMARY KEY, disabled BOOLEAN)");
            stmt.execute("CREATE TABLE IF NOT EXISTS player_stats (uuid TEXT PRIMARY KEY, message_count INTEGER DEFAULT 0)");
        }
    }

    private void logSqlWarning(String action, SQLException e) {
        logger.log(Level.WARNING, "SQLite error while " + action + ": " + e.getMessage(), e);
    }

    public CompletableFuture<Integer> getMessageCount(UUID uuid) { return CompletableFuture.supplyAsync(() -> { if (notReady()) return 0; try (PreparedStatement pstmt = connection.prepareStatement("SELECT message_count FROM player_stats WHERE uuid = ?")) { pstmt.setString(1, uuid.toString()); try (ResultSet rs = pstmt.executeQuery()) { if (rs.next()) return rs.getInt("message_count"); } } catch (SQLException e) { logSqlWarning("reading message count", e); } return 0; }, dbExecutor); }
    public void incrementMessageCount(UUID uuid) {
        pendingCounts.merge(uuid, 1, Integer::sum);
        if (!countFlushScheduled.compareAndSet(false, true)) return;
        try {
            dbExecutor.execute(this::flushMessageCounts);
        } catch (RejectedExecutionException e) {
            // Executor already shut down. Keep the counts: close() flushes whatever is still pending once the
            // executor has drained, so an increment that races the shutdown is not thrown away.
            countFlushScheduled.set(false);
        }
    }

    private void flushMessageCounts() {
        // Reset before draining: an increment that arrives meanwhile schedules a fresh flush instead of being lost.
        countFlushScheduled.set(false);
        List<UUID> players = new ArrayList<>(pendingCounts.keySet());
        for (UUID uuid : players) {
            Integer amount = pendingCounts.remove(uuid);
            if (amount == null || notReady()) continue;
            try (PreparedStatement pstmt = connection.prepareStatement("INSERT INTO player_stats (uuid, message_count) VALUES (?, ?) ON CONFLICT(uuid) DO UPDATE SET message_count = message_count + ?")) {
                pstmt.setString(1, uuid.toString());
                pstmt.setInt(2, amount);
                pstmt.setInt(3, amount);
                pstmt.executeUpdate();
            } catch (SQLException e) {
                logSqlWarning("incrementing message count", e);
            }
        }
    }

    /** Queues one message-log insert unless the backlog is already at the cap (then the row is dropped and counted). */
    private void queueLogWrite(int id, String playerUuid, String content, String action) {
        if (pendingLogWrites.incrementAndGet() > MAX_PENDING_LOG_WRITES) {
            pendingLogWrites.decrementAndGet();
            int dropped = droppedLogWrites.incrementAndGet();
            if (dropped == 1 || dropped % 1000 == 0) {
                logger.warning("Chat log write backlog is full (SQLite too slow); dropped " + dropped + " message log rows so far");
            }
            return;
        }
        try {
        CompletableFuture.runAsync(() -> {
            try {
                if (notReady()) return;
                try (PreparedStatement pstmt = connection.prepareStatement("INSERT INTO messages (id, player_uuid, content, timestamp) VALUES (?, ?, ?, ?)")) {
                    pstmt.setInt(1, id);
                    pstmt.setString(2, playerUuid);
                    pstmt.setString(3, content);
                    pstmt.setLong(4, System.currentTimeMillis());
                    pstmt.executeUpdate();
                } catch (SQLException e) {
                    logSqlWarning(action + " " + id, e);
                }
            } finally {
                pendingLogWrites.decrementAndGet();
            }
        }, dbExecutor);
        } catch (RejectedExecutionException e) {
            pendingLogWrites.decrementAndGet(); // executor already shut down: the task never ran
        }
    }
    /** Named "Sync" for its external API contract (caller expects the delete to be done when
     *  this returns), but actually routed through dbExecutor and blocked on — running it
     *  directly on the caller's thread would race the same Connection against dbExecutor's
     *  other queries, since a JDBC Connection isn't safe for concurrent use across threads. */
    public void clearAllMessagesSync() {
        if (notReady()) return;
        try {
            dbExecutor.submit(() -> {
                try (Statement stmt = connection.createStatement()) {
                    stmt.executeUpdate("DELETE FROM messages");
                } catch (SQLException e) {
                    logSqlWarning("clearing messages", e);
                }
            }).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            logger.log(Level.WARNING, "Failed to clear messages synchronously: " + e.getMessage(), e);
        }
    }
    /** Async counterpart to {@link #clearAllMessagesSync()} for the public API surface (code-review
     *  fix): callers of {@link me.lovelace.lovechat.api.LovechatAPI#clearAllMessages()} should not be
     *  blocked on the calling thread for up to 10 seconds. */
    public CompletableFuture<Void> clearAllMessages() {
        return CompletableFuture.runAsync(() -> {
            if (notReady()) return;
            try (Statement stmt = connection.createStatement()) {
                stmt.executeUpdate("DELETE FROM messages");
            } catch (SQLException e) {
                logSqlWarning("clearing messages", e);
            }
        }, dbExecutor);
    }
    public void deleteMessage(int id) { CompletableFuture.runAsync(() -> { if (notReady()) return; try (PreparedStatement pstmt = connection.prepareStatement("DELETE FROM messages WHERE id = ?")) { pstmt.setInt(1, id); pstmt.executeUpdate(); } catch (SQLException e) { logSqlWarning("deleting message " + id, e); } }, dbExecutor); }
    public void updateMessage(int id, String text) { CompletableFuture.runAsync(() -> { if (notReady()) return; try (PreparedStatement pstmt = connection.prepareStatement("UPDATE messages SET content = ? WHERE id = ?")) { pstmt.setString(1, text); pstmt.setInt(2, id); pstmt.executeUpdate(); } catch (SQLException e) { logSqlWarning("updating message " + id, e); } }, dbExecutor); }
    public void cleanOldMessages(long age) { CompletableFuture.runAsync(() -> { if (notReady()) return; try (PreparedStatement pstmt = connection.prepareStatement("DELETE FROM messages WHERE timestamp < ?")) { pstmt.setLong(1, System.currentTimeMillis() - age); pstmt.executeUpdate(); } catch (SQLException e) { logSqlWarning("cleaning old messages", e); } }, dbExecutor); }
    public CompletableFuture<Set<UUID>> getIgnores(UUID who) { return CompletableFuture.supplyAsync(() -> { Set<UUID> set = new HashSet<>(); if (notReady()) return set; try (PreparedStatement pstmt = connection.prepareStatement("SELECT uuid_to FROM ignores WHERE uuid_from = ?")) { pstmt.setString(1, who.toString()); try (ResultSet rs = pstmt.executeQuery()) { while (rs.next()) set.add(UUID.fromString(rs.getString("uuid_to"))); } } catch (SQLException e) { logSqlWarning("reading ignores for " + who, e); } return set; }, dbExecutor); }
    public void addIgnore(UUID who, UUID target) { CompletableFuture.runAsync(() -> { if (notReady()) return; try (PreparedStatement pstmt = connection.prepareStatement("INSERT OR IGNORE INTO ignores (uuid_from, uuid_to) VALUES (?, ?)")) { pstmt.setString(1, who.toString()); pstmt.setString(2, target.toString()); pstmt.executeUpdate(); } catch (SQLException e) { logSqlWarning("adding ignore " + who + " -> " + target, e); } }, dbExecutor); }
    public void removeIgnore(UUID who, UUID target) { CompletableFuture.runAsync(() -> { if (notReady()) return; try (PreparedStatement pstmt = connection.prepareStatement("DELETE FROM ignores WHERE uuid_from = ? AND uuid_to = ?")) { pstmt.setString(1, who.toString()); pstmt.setString(2, target.toString()); pstmt.executeUpdate(); } catch (SQLException e) { logSqlWarning("removing ignore " + who + " -> " + target, e); } }, dbExecutor); }
    public void clearIgnores(UUID who) { CompletableFuture.runAsync(() -> { if (notReady()) return; try (PreparedStatement pstmt = connection.prepareStatement("DELETE FROM ignores WHERE uuid_from = ?")) { pstmt.setString(1, who.toString()); pstmt.executeUpdate(); } catch (SQLException e) { logSqlWarning("clearing ignores for " + who, e); } }, dbExecutor); }
    public CompletableFuture<String> getDefaultChannel(UUID uuid) { return CompletableFuture.supplyAsync(() -> { if (notReady()) return null; try (PreparedStatement pstmt = connection.prepareStatement("SELECT default_channel FROM player_settings WHERE uuid = ?")) { pstmt.setString(1, uuid.toString()); try (ResultSet rs = pstmt.executeQuery()) { if (rs.next()) return rs.getString("default_channel"); } } catch (SQLException e) { logSqlWarning("reading default channel for " + uuid, e); } return null; }, dbExecutor); }
    public void saveDefaultChannel(UUID uuid, String ch) { CompletableFuture.runAsync(() -> { if (notReady()) return; try (PreparedStatement pstmt = connection.prepareStatement("INSERT INTO player_settings (uuid, default_channel) VALUES (?, ?) ON CONFLICT(uuid) DO UPDATE SET default_channel = ?")) { pstmt.setString(1, uuid.toString()); pstmt.setString(2, ch); pstmt.setString(3, ch); pstmt.executeUpdate(); } catch (SQLException e) { logSqlWarning("saving default channel for " + uuid, e); } }, dbExecutor); }
    public void clearDefaultChannel(UUID uuid) { CompletableFuture.runAsync(() -> { if (notReady()) return; try (PreparedStatement pstmt = connection.prepareStatement("DELETE FROM player_settings WHERE uuid = ?")) { pstmt.setString(1, uuid.toString()); pstmt.executeUpdate(); } catch (SQLException e) { logSqlWarning("clearing default channel for " + uuid, e); } }, dbExecutor); }
    public CompletableFuture<Boolean> getTagsDisabled(UUID uuid) { return CompletableFuture.supplyAsync(() -> { if (notReady()) return false; try (PreparedStatement pstmt = connection.prepareStatement("SELECT disabled FROM player_tags WHERE uuid = ?")) { pstmt.setString(1, uuid.toString()); try (ResultSet rs = pstmt.executeQuery()) { if (rs.next()) return rs.getBoolean("disabled"); } } catch (SQLException e) { logSqlWarning("reading tags-disabled for " + uuid, e); } return false; }, dbExecutor); }
    public void saveTagsDisabled(UUID uuid, boolean d) { CompletableFuture.runAsync(() -> { if (notReady()) return; try (PreparedStatement pstmt = connection.prepareStatement("INSERT INTO player_tags (uuid, disabled) VALUES (?, ?) ON CONFLICT(uuid) DO UPDATE SET disabled = ?")) { pstmt.setString(1, uuid.toString()); pstmt.setBoolean(2, d); pstmt.setBoolean(3, d); pstmt.executeUpdate(); } catch (SQLException e) { logSqlWarning("saving tags-disabled for " + uuid, e); } }, dbExecutor); }
    public void clearTagsDisabled(UUID uuid) { CompletableFuture.runAsync(() -> { if (notReady()) return; try (PreparedStatement pstmt = connection.prepareStatement("DELETE FROM player_tags WHERE uuid = ?")) { pstmt.setString(1, uuid.toString()); pstmt.executeUpdate(); } catch (SQLException e) { logSqlWarning("clearing tags-disabled for " + uuid, e); } }, dbExecutor); }
    public void close() {
        // The shutdown flag must NOT be raised before the queue has drained: every queued write checks notReady()
        // first, so raising it up front turned all of them (message counts, log rows, ignores, settings) into
        // silent no-ops and lost whatever was still queued at shutdown.
        boolean drained = false;
        try {
            dbExecutor.shutdown(); // queued tasks still run, new ones are rejected
            drained = dbExecutor.awaitTermination(10, TimeUnit.SECONDS);
            if (!drained) {
                logger.warning("Database tasks did not finish in time during shutdown, forcing stop");
                isShuttingDown = true;
                dbExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            isShuttingDown = true;
            dbExecutor.shutdownNow();
        }
        // Counts that arrived after the last scheduled flush ran. Safe on this thread: the executor has terminated,
        // so nothing else is using the connection.
        if (drained) flushMessageCounts();
        isShuttingDown = true;
        try {
            if (connection != null && !connection.isClosed()) connection.close();
        } catch (SQLException e) {
            logSqlWarning("closing database connection", e);
        }
    }
    public void logMessage(int id, UUID uuid, String c) { queueLogWrite(id, uuid.toString(), c, "logging message"); }
    public void logSystemMessage(int id, String c) { queueLogWrite(id, "SYSTEM", c, "logging system message"); }
}
