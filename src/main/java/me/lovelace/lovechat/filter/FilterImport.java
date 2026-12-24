package me.lovelace.lovechat.filter;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.stream.Stream;

/**
 * One-time copy of the former LoveChatFilter data folder into {@code plugins/Lovechat/filter/}. The old folder is left as it is.
 * The copy goes to a temporary folder first and is renamed at the end: a half-copied folder would otherwise look like a finished import
 * and the words and settings left behind would be lost silently.
 */
public final class FilterImport {

    /** SQLite side files travel with their database, or the last writes of an unclean stop are lost. */
    private static final String[] FILES = {"config.yml", "messages.yml", "database.db", "database.db-wal", "database.db-journal",
            "safe-words.db", "safe-words.db-wal", "safe-words.db-journal"};

    private FilterImport() {
    }

    /** @return true when files were imported; false when there was nothing to import or it was done before. */
    public static boolean run(File oldFolder, File newFolder) throws IOException {
        if (newFolder.exists() || !oldFolder.isDirectory()) return false;
        Path staging = newFolder.toPath().resolveSibling(newFolder.getName() + ".importing");
        delete(staging);
        Files.createDirectories(staging);
        for (String name : FILES) {
            Path source = oldFolder.toPath().resolve(name);
            if (Files.isRegularFile(source)) Files.copy(source, staging.resolve(name), StandardCopyOption.COPY_ATTRIBUTES);
        }
        Files.move(staging, newFolder.toPath(), StandardCopyOption.ATOMIC_MOVE);
        return true;
    }

    private static void delete(Path folder) throws IOException {
        if (!Files.exists(folder)) return;
        try (Stream<Path> files = Files.list(folder)) {
            for (Path file : files.toList()) Files.delete(file);
        }
        Files.delete(folder);
    }
}
