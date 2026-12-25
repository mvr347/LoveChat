package me.lovelace.lovechat.filter;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FilterImportTest {

    @TempDir
    Path plugins;

    @Test
    void oldFilesAreCopiedOnceAndTheOldFolderStays() throws IOException {
        Path old = Files.createDirectories(plugins.resolve("LoveChatFilter"));
        Files.writeString(old.resolve("config.yml"), "mine: true");
        Files.writeString(old.resolve("database.db"), "db");
        Path target = plugins.resolve("Lovechat").resolve("filter");
        Files.createDirectories(target.getParent());

        assertTrue(FilterImport.run(old.toFile(), target.toFile()));
        assertEquals("mine: true", Files.readString(target.resolve("config.yml")));
        assertEquals("db", Files.readString(target.resolve("database.db")));
        assertTrue(Files.exists(old.resolve("config.yml")));

        Files.writeString(target.resolve("config.yml"), "edited after import");
        assertFalse(FilterImport.run(old.toFile(), target.toFile()));
        assertEquals("edited after import", Files.readString(target.resolve("config.yml")));
    }

    @Test
    void aLeftoverHalfCopyIsReplaced() throws IOException {
        Path old = Files.createDirectories(plugins.resolve("LoveChatFilter"));
        Files.writeString(old.resolve("messages.yml"), "new");
        Path staging = Files.createDirectories(plugins.resolve("filter.importing"));
        Files.writeString(staging.resolve("messages.yml"), "partial");

        assertTrue(FilterImport.run(old.toFile(), plugins.resolve("filter").toFile()));
        assertEquals("new", Files.readString(plugins.resolve("filter").resolve("messages.yml")));
    }

    @Test
    void nothingToImportIsNotAnError() throws IOException {
        assertFalse(FilterImport.run(plugins.resolve("absent").toFile(), plugins.resolve("filter").toFile()));
        assertFalse(Files.exists(plugins.resolve("filter")));
    }
}
