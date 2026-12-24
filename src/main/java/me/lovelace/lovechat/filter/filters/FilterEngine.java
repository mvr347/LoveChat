package me.lovelace.lovechat.filter.filters;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import me.clip.placeholderapi.PlaceholderAPI;
import me.lovelace.lovechat.filter.FilterModule;
import me.lovelace.lovechat.filter.managers.ConfigManager;
import me.lovelace.lovechat.filter.managers.WordLists;
import me.lovelace.lovechat.filter.managers.SafeWordStore;
import me.lovelace.lovechat.filter.managers.WordRules;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@SuppressWarnings({"deprecation", "DuplicatedCode"})
public class FilterEngine {
    private final FilterModule plugin;
    private final MiniMessage mm = MiniMessage.miniMessage();
    private final me.lovelace.lovechat.filter.integration.LoveBehaviorBridge loveBehaviorBridge;

    // Written by reloadCache() (main thread, via /lovechatfilteradmin reload) and read from
    // async chat-processing threads on every message — volatile so a reload becomes visible to
    // other threads immediately instead of racing on the Java Memory Model.
    private volatile ProfanityScanner scanner = ProfanityScanner.create(
            List.of(), List.of(), List.of(), new ProfanityScanner.Settings(false, false, false, false, false, false, 1, 4), w -> {});
    private volatile Pattern ipPattern;
    private volatile Pattern adsWhitelistPattern;
    private volatile Pattern goodwordsPattern;
    private volatile Pattern additionalPattern;
    private volatile Pattern politePhrasePattern;
    private volatile boolean obfuscatedDots;

    private volatile int capsPercentThreshold;
    private volatile boolean bwSignFilter, bwBookFilter, bwItemFilter;
    private volatile boolean adsSignFilter, adsBookFilter, adsItemFilter;

    private volatile int repeatCap = 5;

    private volatile boolean autoModEnabled;
    private volatile int severityProfanity, severitySpam, severityCaps, severityAds;

    private final Cache<UUID, Long> lastMessageTime = Caffeine.newBuilder()
            .maximumSize(10000)
            .expireAfterAccess(5, TimeUnit.MINUTES)
            .build();
    private final Cache<UUID, String> lastMessageText = Caffeine.newBuilder()
            .maximumSize(10000)
            .expireAfterAccess(5, TimeUnit.MINUTES)
            .build();
    private final Cache<UUID, Long> lastGoodwordTimeWithTarget = Caffeine.newBuilder()
            .maximumSize(10000)
            .expireAfterAccess(1, TimeUnit.HOURS)
            .build();
    private final Cache<UUID, Long> lastGoodwordTimeNoTarget = Caffeine.newBuilder()
            .maximumSize(10000)
            .expireAfterAccess(1, TimeUnit.HOURS)
            .build();
    private final Cache<UUID, Long> lastAdditionalTime = Caffeine.newBuilder()
            .maximumSize(10000)
            .expireAfterAccess(1, TimeUnit.HOURS)
            .build();

    private record CacheKey(String text, boolean bypassCaps, boolean bypassBadwords, boolean bypassAds, boolean grammarEnabled, ContentType type) {}
    private record CacheValue(String processedText, boolean triggeredCaps, boolean triggeredSwear, boolean triggeredAds, boolean triggeredGoodwords, String target, boolean triggeredAdditional, String additionalTarget) {}

    private volatile Cache<CacheKey, CacheValue> contentCache = newContentCache();

    private static Cache<CacheKey, CacheValue> newContentCache() {
        return Caffeine.newBuilder()
            .maximumSize(15000)
            .expireAfterAccess(1, TimeUnit.HOURS)
            .build();
    }

    public enum ContentType { CHAT, SIGN, BOOK, ITEM }

    public static class ProcessResult {
        public String message;
        public boolean cancelled;
        public ProcessResult(String message, boolean cancelled) {
            this.message = message;
            this.cancelled = cancelled;
        }
    }

    public FilterEngine(FilterModule plugin) {
        this.plugin = plugin;
        this.loveBehaviorBridge = new me.lovelace.lovechat.filter.integration.LoveBehaviorBridge(plugin.host());
        reloadCache();
    }

    /**
     * Full reload from config.yml: also forgets cooldowns, as it always did. Words added from the
     * game go through {@link #rebuildFilters()} instead so adding a word never resets anti-spam.
     */
    public void reloadCache() {
        lastMessageTime.invalidateAll();
        lastMessageText.invalidateAll();
        lastGoodwordTimeWithTarget.invalidateAll();
        lastGoodwordTimeNoTarget.invalidateAll();
        lastAdditionalTime.invalidateAll();
        bundledFromStore = null; // re-read the shipped words (a /lcf reload may follow a change in safe-words.db)
        rebuildFilters();
    }

    /** Rebuilds every compiled filter (config + words added in game) and drops the content cache. */
    public void rebuildFilters() {
        FileConfiguration config = plugin.getConfigManager().getConfig();

        bwSignFilter = config.getBoolean("badwords-filter.sign-filter", true);
        bwBookFilter = config.getBoolean("badwords-filter.book-filter", true);
        bwItemFilter = config.getBoolean("badwords-filter.item-filter", true);

        adsSignFilter = config.getBoolean("ads-filter.sign-filter", true);
        adsBookFilter = config.getBoolean("ads-filter.book-filter", true);
        adsItemFilter = config.getBoolean("ads-filter.item-filter", true);

        capsPercentThreshold = config.getInt("anti-caps.max-caps-percent", 70);

        WordLists words = plugin.getWordLists();
        List<String> customBad = new ArrayList<>(words.words(WordRules.Kind.BAD));
        List<String> safe = new ArrayList<>(configSafeWords(config));
        safe.addAll(bundledSafeWords(config));
        safe.addAll(words.words(WordRules.Kind.SAFE));

        boolean advanced = config.getBoolean("badwords-filter.advanced.enabled", false);
        scanner = ProfanityScanner.create(
                config.getStringList("badwords-filter.list"),
                customBad,
                safe,
                new ProfanityScanner.Settings(
                        advanced,
                        config.getBoolean("badwords-filter.advanced.homoglyph-detection", true),
                        config.getBoolean("badwords-filter.advanced.digit-substitution-detection", true),
                        config.getBoolean("badwords-filter.advanced.fuzzy-matching", true),
                        config.getBoolean("badwords-filter.advanced.compact-detection", true),
                        config.getBoolean("badwords-filter.advanced.transliteration-detection", true),
                        config.getInt("badwords-filter.advanced.max-typo-distance", 1),
                        config.getInt("badwords-filter.advanced.min-fuzzy-word-length", 4)),
                plugin.getLogger()::warning);

        List<String> adPatterns = new ArrayList<>(config.getStringList("ads-filter.patterns"));
        adPatterns.addAll(config.getStringList("ads-filter.extra-link-patterns"));
        for (String custom : words.words(WordRules.Kind.AD)) adPatterns.add(Pattern.quote(custom));
        if (!adPatterns.isEmpty()) {
            ipPattern = Pattern.compile("(?ui)\\S*(?:" + String.join("|", adPatterns) + "|(?:\\d{1,3}[ .,]{1,3}){3}\\d{1,3})\\S*");
        } else ipPattern = null;

        obfuscatedDots = config.getBoolean("ads-filter.detect-obfuscated", true);
        int maxRepeat = config.getInt("anti-spam.max-repeated-chars", 5);
        repeatCap = maxRepeat >= 2 ? maxRepeat : 0;

        List<String> whitelist = config.getStringList("ads-filter.whitelist");
        if (!whitelist.isEmpty()) {
            List<String> safeWL = new ArrayList<>();
            for (String w : whitelist) safeWL.add(Pattern.quote(w));
            adsWhitelistPattern = Pattern.compile("(?ui)(" + String.join("|", safeWL) + ")");
        } else adsWhitelistPattern = null;

        List<String> goodwords = config.getStringList("goodwords-detector.list");
        goodwordsPattern = goodwords.isEmpty() ? null : Pattern.compile("(?ui)" + String.join("|", goodwords));

        List<String> additional = config.getStringList("goodwords-detector.additional-list");
        additionalPattern = additional.isEmpty() ? null : Pattern.compile("(?ui)" + String.join("|", additional));

        autoModEnabled = config.getBoolean("modules.auto-moderation", true);
        severityProfanity = config.getInt("auto-moderation.violation-severity.profanity", 3);
        severitySpam = config.getInt("auto-moderation.violation-severity.spam", 2);
        severityCaps = config.getInt("auto-moderation.violation-severity.caps", 1);
        severityAds = config.getInt("auto-moderation.violation-severity.ads", 2);

        List<String> politePhrases = config.getStringList("auto-moderation.polite-phrases.list");
        politePhrasePattern = politePhrases.isEmpty() ? null : Pattern.compile("(?ui)" + String.join("|", politePhrases));
        // Publish after every scanner is rebuilt. Concurrent chat may still finish an old cache
        // load: replacing the cache prevents that old decision from entering the new generation.
        contentCache = newContentCache();
    }

    public ProcessResult processChat(Player player, String originalMessage) {
        ConfigManager cm = plugin.getConfigManager();

        // Only the message-rate cooldown is lifted by the unified bypass; content filters (badwords, ads, caps)
        // below stay on. Callers run on the main thread, which LoveCore.bypassing requires.
        if (cm.isModuleEnabled("anti-spam") && !player.hasPermission("lovechatfilter.bypass.spam")
                && !dev.lovelace.lovecore.api.LoveCore.bypassing(player)) {
            double remainingTime = checkSpam(player, originalMessage);
            if (remainingTime > 0) {
                triggerCommands("anti-spam.commands-on-detect", player, originalMessage, originalMessage, "");
                sendConfigMessage(player, "anti-spam.message", "{time}", String.format("%.1f", remainingTime));
                playConfigSound(player, "anti-spam.sound");
                fireViolation(player, me.lovelace.lovechatfilter.api.events.ChatViolationEvent.ViolationType.SPAM, severitySpam);
                return new ProcessResult(originalMessage, true);
            }
        }

        boolean bypassCaps = player.hasPermission("lovechatfilter.bypass.caps");
        boolean bypassBadwords = player.hasPermission("lovechatfilter.bypass.badwords");
        boolean bypassAds = player.hasPermission("lovechatfilter.bypass.ads");
        boolean grammarEnabled = plugin.getGrammarManager().isEnabled(player);

        CacheKey key = new CacheKey(originalMessage, bypassCaps, bypassBadwords, bypassAds, grammarEnabled, ContentType.CHAT);
        CacheValue result = contentCache.get(key, this::evaluateContent);

        // A courteous word inside a message that was just censored for swearing earns nothing.
        if (!result.triggeredSwear) scanPolitePhrase(player, originalMessage);

        if (result.triggeredSwear && cm.getConfig().getBoolean("badwords-filter.full-delete-message", false)) {
            triggerCommands("badwords-filter.commands-on-detect", player, result.processedText, originalMessage, "");
            playConfigSound(player, "badwords-filter.sound");
            fireViolation(player, me.lovelace.lovechatfilter.api.events.ChatViolationEvent.ViolationType.PROFANITY, severityProfanity);
            return new ProcessResult("", true);
        }
        if (result.triggeredAds && cm.getConfig().getBoolean("ads-filter.full-delete-message", false)) {
            triggerCommands("ads-filter.commands-on-detect", player, result.processedText, originalMessage, "");
            playConfigSound(player, "ads-filter.sound");
            fireViolation(player, me.lovelace.lovechatfilter.api.events.ChatViolationEvent.ViolationType.ADS, severityAds);
            return new ProcessResult("", true);
        }

        if (cm.isModuleEnabled("emptymessages-clear")) {
            String clean = result.processedText.replaceAll("(?i)[&§][0-9a-fk-orx]", "").strip();
            if (clean.isEmpty()) {
                // The message is dropped before the violation signals below: the panel statistics still count what was caught.
                if (result.triggeredCaps) recordViolation(me.lovelace.lovechatfilter.api.events.ChatViolationEvent.ViolationType.CAPS);
                if (result.triggeredSwear) recordViolation(me.lovelace.lovechatfilter.api.events.ChatViolationEvent.ViolationType.PROFANITY);
                if (result.triggeredAds) recordViolation(me.lovelace.lovechatfilter.api.events.ChatViolationEvent.ViolationType.ADS);
                return new ProcessResult("", true);
            }
        }

        if (result.triggeredCaps) {
            sendConfigMessage(player, "anti-caps.message", null, null);
            playConfigSound(player, "anti-caps.sound");
            triggerCommands("anti-caps.commands-on-detect", player, result.processedText, originalMessage, "");
            fireViolation(player, me.lovelace.lovechatfilter.api.events.ChatViolationEvent.ViolationType.CAPS, severityCaps);
        }
        if (result.triggeredSwear) {
            triggerCommands("badwords-filter.commands-on-detect", player, result.processedText, originalMessage, "");
            playConfigSound(player, "badwords-filter.sound");
            fireViolation(player, me.lovelace.lovechatfilter.api.events.ChatViolationEvent.ViolationType.PROFANITY, severityProfanity);
        }
        if (result.triggeredAds) {
            triggerCommands("ads-filter.commands-on-detect", player, result.processedText, originalMessage, "");
            playConfigSound(player, "ads-filter.sound");
            fireViolation(player, me.lovelace.lovechatfilter.api.events.ChatViolationEvent.ViolationType.ADS, severityAds);
        }

        if (result.triggeredAdditional && cm.isModuleEnabled("goodwords-detector")) {
            String targetName = "";
            boolean validToExecute = true;

            if (result.additionalTarget != null && !result.additionalTarget.isEmpty()) {
                Player targetPlayer = Bukkit.getPlayerExact(result.additionalTarget);
                if (targetPlayer != null && !player.getName().equalsIgnoreCase(result.additionalTarget)) {
                    targetName = targetPlayer.getName();
                } else validToExecute = false;
            }

            if (validToExecute) {
                double remaining = getRemainingTime(player, "additional");
                if (remaining <= 0) {
                    triggerCommands("goodwords-detector.additional-commands", player, result.processedText, originalMessage, targetName);
                    playConfigSound(player, "goodwords-detector.additional-sound");
                    lastAdditionalTime.put(player.getUniqueId(), System.currentTimeMillis());
                } else {
                    String rawMsg = cm.getConfig().getString("goodwords-detector.additional-cooldown-message");
                    if (rawMsg != null && !rawMsg.isEmpty() && !rawMsg.equalsIgnoreCase("NONE")) {
                        player.sendMessage(mm.deserialize(rawMsg.replace("{time}", String.format("%.1f", remaining)).replace("%target%", targetName)));
                    }
                }
            }
        }

        if (result.triggeredGoodwords && cm.isModuleEnabled("goodwords-detector")) {
            String commandPath = "goodwords-detector.commands-without-target";
            String targetName = "";
            boolean isWithTarget = false;

            if (result.target != null && !result.target.isEmpty()) {
                Player targetPlayer = Bukkit.getPlayerExact(result.target);
                if (targetPlayer != null && !player.getName().equalsIgnoreCase(result.target)) {
                    commandPath = "goodwords-detector.commands-with-target";
                    targetName = targetPlayer.getName();
                    isWithTarget = true;
                }
            }

            double remaining = getRemainingTime(player, isWithTarget ? "target" : "normal");
            if (remaining <= 0) {
                triggerCommands(commandPath, player, result.processedText, originalMessage, targetName);
                playConfigSound(player, isWithTarget ? "goodwords-detector.sound-target" : "goodwords-detector.sound-normal");
                if (isWithTarget) lastGoodwordTimeWithTarget.put(player.getUniqueId(), System.currentTimeMillis());
                else lastGoodwordTimeNoTarget.put(player.getUniqueId(), System.currentTimeMillis());
            } else {
                String configKey = isWithTarget ? "goodwords-detector.cooldown-message-target" : "goodwords-detector.cooldown-message-normal";
                String rawMsg = cm.getConfig().getString(configKey);
                if (rawMsg != null && !rawMsg.isEmpty() && !rawMsg.equalsIgnoreCase("NONE")) {
                    player.sendMessage(mm.deserialize(rawMsg.replace("{time}", String.format("%.1f", remaining)).replace("%target%", targetName)));
                }
            }
        }

        return new ProcessResult(result.processedText, false);
    }

    /**
     * Pure badwords-filter check, independent of caps/ads/goodwords and immune to bypass
     * permissions — used by cross-plugin integrations (e.g. LoveTweaks' Herald announcements)
     * that broadcast text to the whole server, where a player's own chat-bypass permission
     * shouldn't also whitelist a public announcement. No Player, no side effects (no
     * goodword-detector commands, no caps rewriting) — just "would badwords-filter touch this".
     */
    public boolean isProfane(String text) {
        if (text == null || text.isEmpty()) return false;
        if (!plugin.getConfigManager().isModuleEnabled("badwords-filter")) return false;
        return scanner.scan(text, " ").filtered();
    }

    /**
     * An existing server keeps the config.yml it was created with, which has no safe-words key; the
     * built-in defaults then apply, so the fix works without anyone editing the file by hand.
     */
    private static List<String> configSafeWords(FileConfiguration config) {
        return config.isList("badwords-filter.safe-words")
                ? config.getStringList("badwords-filter.safe-words")
                : List.of("скрафт*", "крафт*", "сукно*");
    }

    private static volatile List<String> bundledResource;
    private volatile List<String> bundledFromStore;

    /**
     * The safe words shipped in the jar ({@code safe-words.txt}: one word per line, "#" starts a comment). At startup they are copied
     * into the plugin's own {@code safe-words.db} ({@link SafeWordStore}); this reads the file itself, for that copy and for tests.
     */
    public static List<String> bundledResourceWords() {
        List<String> cached = bundledResource;
        if (cached != null) return cached;
        List<String> words = new ArrayList<>();
        try (var in = FilterEngine.class.getResourceAsStream("/safe-words.txt")) {
            if (in != null) {
                for (String line : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\\R")) {
                    String word = line.strip();
                    if (!word.isEmpty() && !word.startsWith("#")) words.add(word);
                }
            }
        } catch (java.io.IOException unreadable) {
            // no bundled list: the config and database words still apply
        }
        bundledResource = List.copyOf(words);
        return bundledResource;
    }

    /** Shipped words that are switched on: from {@code safe-words.db}, or from the jar when the database is unavailable. */
    private List<String> shippedWords() {
        SafeWordStore store = plugin.getSafeWordStore();
        if (store == null) return bundledResourceWords();
        List<String> cached = bundledFromStore;
        if (cached == null) {
            cached = List.copyOf(store.activeBundled());
            bundledFromStore = cached;
        }
        return cached;
    }

    private List<String> bundledSafeWords(FileConfiguration config) {
        java.util.Set<String> disabled = new java.util.HashSet<>();
        for (String word : config.getStringList("badwords-filter.safe-words-disabled")) {
            disabled.add(ProfanityScanner.normalize(word));
        }
        List<String> shipped = shippedWords();
        if (disabled.isEmpty()) return shipped;
        List<String> kept = new ArrayList<>();
        for (String word : shipped) {
            if (!disabled.contains(ProfanityScanner.normalize(word))) kept.add(word);
        }
        return kept;
    }

    /** Words already present in config.yml (or shipped with the plugin) for this kind, so an admin is not allowed to double them. */
    public java.util.Set<String> configWords(WordRules.Kind kind) {
        java.util.Set<String> out = listedConfigWords(kind);
        if (kind == WordRules.Kind.SAFE) {
            bundledSafeWords(plugin.getConfigManager().getConfig()).forEach(w -> out.add(ProfanityScanner.normalize(w)));
        }
        return out;
    }

    /** The config.yml part of {@link #configWords}: what a list view shows (thousands of shipped words would only bury it). */
    public java.util.Set<String> listedConfigWords(WordRules.Kind kind) {
        FileConfiguration config = plugin.getConfigManager().getConfig();
        java.util.Set<String> out = new java.util.HashSet<>();
        switch (kind) {
            case BAD -> config.getStringList("badwords-filter.list").forEach(w -> out.add(w.toLowerCase()));
            case SAFE -> configSafeWords(config).forEach(w -> out.add(ProfanityScanner.normalize(w)));
            case AD -> { }
        }
        return out;
    }

    /** What the filters would do to this text, for the admin preview; nothing is sent or recorded. */
    public record Preview(String text, boolean profane, java.util.Set<String> layers, boolean ads, boolean caps) {}

    public Preview preview(String text) {
        ConfigManager cm = plugin.getConfigManager();
        String repl = cm.getConfig().getString("badwords-filter.replacement-char", "👑");
        String message = text;
        boolean caps = false, profane = false, ads = false;
        java.util.Set<String> layers = new java.util.LinkedHashSet<>();
        if (cm.isModuleEnabled("anti-caps") && hasLetters(message) && checkCaps(message, capsPercentThreshold)) {
            caps = true;
            message = message.toLowerCase();
        }
        if (cm.isModuleEnabled("badwords-filter")) {
            var r = scanner.scan(message, repl);
            profane = r.filtered();
            layers = r.layers();
            message = r.text();
        }
        if (cm.isModuleEnabled("ads-filter") && ipPattern != null) {
            String adRepl = cm.getConfig().getString("ads-filter.replacement-char", "*");
            FilterResult ar = filterAds(message, adRepl);
            ads = ar.wasFiltered;
            message = ar.text;
        }
        return new Preview(message, profane, layers, ads, caps);
    }

    public String processContent(Player player, String text, ContentType type) {
        if (text == null || text.isEmpty()) return text;
        CacheKey key = new CacheKey(text,
                player.hasPermission("lovechatfilter.bypass.caps"),
                player.hasPermission("lovechatfilter.bypass.badwords"),
                player.hasPermission("lovechatfilter.bypass.ads"),
                plugin.getGrammarManager().isEnabled(player), type);
        return contentCache.get(key, this::evaluateContent).processedText;
    }

    private CacheValue evaluateContent(CacheKey key) {
        String message = key.text;
        boolean triggeredCaps = false, triggeredSwear = false, triggeredAds = false, triggeredGoodwords = false, triggeredAdditional = false;
        String foundTarget = "", additionalTarget = "";
        ConfigManager cm = plugin.getConfigManager();

        if (key.type == ContentType.CHAT && repeatCap >= 2 && cm.isModuleEnabled("anti-spam")) {
            message = TextRules.collapseRepeats(message, repeatCap);
        }

        if (key.type == ContentType.CHAT && cm.isModuleEnabled("anti-caps") && !key.bypassCaps && hasLetters(message)) {
            if (checkCaps(message, capsPercentThreshold)) { triggeredCaps = true; message = message.toLowerCase(); }
        }

        if (cm.isModuleEnabled("badwords-filter") && !key.bypassBadwords) {
            if (shouldFilter(key.type, bwSignFilter, bwBookFilter, bwItemFilter)) {
                String repl = cm.getConfig().getString("badwords-filter.replacement-char", "👑");
                var scan = scanner.scan(message, repl);
                if (scan.filtered()) { triggeredSwear = true; message = scan.text(); }
            }
        }

        if (cm.isModuleEnabled("ads-filter") && !key.bypassAds && ipPattern != null) {
            if (shouldFilter(key.type, adsSignFilter, adsBookFilter, adsItemFilter)) {
                String repl = cm.getConfig().getString("ads-filter.replacement-char", "*");
                FilterResult ar = filterAds(message, repl);
                if (ar.wasFiltered) { triggeredAds = true; message = ar.text; }
            }
        }

        if (key.type == ContentType.CHAT && cm.isModuleEnabled("goodwords-detector")) {
            if (goodwordsPattern != null) {
                Matcher m = goodwordsPattern.matcher(message);
                if (m.find()) {
                    triggeredGoodwords = true;
                    int groupCount = m.groupCount();
                    for (int i = 1; i <= groupCount; i++) {
                        try {
                            String group = m.group(i);
                            if (group != null) {
                                foundTarget = group;
                                break;
                            }
                        } catch (IndexOutOfBoundsException e) {
                            plugin.getLogger().warning("Regex group " + i + " out of bounds in goodwords pattern");
                            break;
                        }
                    }
                }
            }
            if (additionalPattern != null) {
                Matcher m = additionalPattern.matcher(message);
                if (m.find()) {
                    triggeredAdditional = true;
                    int groupCount = m.groupCount();
                    for (int i = 1; i <= groupCount; i++) {
                        try {
                            String group = m.group(i);
                            if (group != null) {
                                additionalTarget = group;
                                break;
                            }
                        } catch (IndexOutOfBoundsException e) {
                            plugin.getLogger().warning("Regex group " + i + " out of bounds in additional pattern");
                            break;
                        }
                    }
                }
            }
        }

        if (key.type == ContentType.CHAT && cm.isModuleEnabled("grammar-fix") && key.grammarEnabled && hasLetters(message)) {
            message = plugin.getGrammarManager().applyGrammar(message);
        }

        return new CacheValue(message, triggeredCaps, triggeredSwear, triggeredAds, triggeredGoodwords, foundTarget, triggeredAdditional, additionalTarget);
    }

    /**
     * Link filter plus the "dot written another way" case ("mysrv (точка) net"): the normalised
     * text is matched, and since that text has no 1:1 offsets the whole message is censored.
     */
    private FilterResult filterAds(String message, String repl) {
        FilterResult direct = applyRegexFilter(message, ipPattern, adsWhitelistPattern, repl);
        if (!obfuscatedDots) return direct;
        // Always look at what is left after the direct pass: an ordinary address in the same message
        // must not hide a second, disguised one ("decoy.ru mysrv (точка) ru").
        String rest = direct.text;
        String normalised = TextRules.normalizeObfuscatedDots(rest);
        if (normalised.equals(rest)) return direct;
        FilterResult hidden = applyRegexFilter(normalised, ipPattern, adsWhitelistPattern, repl);
        if (!hidden.wasFiltered) return direct;
        return new FilterResult(repl.equalsIgnoreCase("NONE") ? "" : repl.repeat(message.length()), true);
    }

    /** Whether the ads filter would touch this text; for other plugins, independent of bypass permissions. */
    public boolean hasAdvertising(String text) {
        if (text == null || text.isEmpty()) return false;
        if (!plugin.getConfigManager().isModuleEnabled("ads-filter") || ipPattern == null) return false;
        return filterAds(text, "*").wasFiltered;
    }

    private boolean shouldFilter(ContentType type, boolean signF, boolean bookF, boolean itemF) {
        if (type == ContentType.CHAT) return true;
        if (type == ContentType.SIGN) return signF;
        if (type == ContentType.BOOK) return bookF;
        if (type == ContentType.ITEM) return itemF;
        return true;
    }

    private FilterResult applyRegexFilter(String text, Pattern pattern, Pattern whitelist, String repl) {
        boolean useNone = repl.equalsIgnoreCase("NONE");
        Matcher m = pattern.matcher(text);
        StringBuilder sb = new StringBuilder();
        boolean matched = false;

        while (m.find()) {
            String matchStr = m.group();
            if (whitelist != null && whitelist.matcher(matchStr).find()) {
                m.appendReplacement(sb, Matcher.quoteReplacement(matchStr));
            } else {
                matched = true;
                m.appendReplacement(sb, useNone ? "" : Matcher.quoteReplacement(repl.repeat(matchStr.length())));
            }
        }
        m.appendTail(sb);
        return new FilterResult(sb.toString(), matched);
    }

    private double getRemainingTime(Player player, String type) {
        UUID uuid = player.getUniqueId();
        Cache<UUID, Long> targetMap = switch (type) {
            case "target" -> lastGoodwordTimeWithTarget;
            case "additional" -> lastAdditionalTime;
            default -> lastGoodwordTimeNoTarget;
        };

        Long cachedTime = targetMap.getIfPresent(uuid);
        if (cachedTime == null) return 0;

        long now = System.currentTimeMillis();
        String configPath = switch (type) {
            case "target" -> "goodwords-detector.cooldown-seconds-target";
            case "additional" -> "goodwords-detector.additional-cooldown";
            default -> "goodwords-detector.cooldown-seconds-normal";
        };

        double cd = plugin.getConfigManager().getConfig().getDouble(configPath, 30.0) * 1000.0;
        long diff = now - cachedTime;
        return diff >= cd ? 0 : (cd - diff) / 1000.0;
    }

    private double checkSpam(Player player, String message) {
        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();
        FileConfiguration config = plugin.getConfigManager().getConfig();
        String lastText = lastMessageText.getIfPresent(uuid);
        double cd = (message.equalsIgnoreCase(lastText))
                ? config.getDouble("anti-spam.same-message-cooldown-seconds", 2.0)
                : config.getDouble("anti-spam.message-cooldown-seconds", 1.5);
        Long lastTime = lastMessageTime.getIfPresent(uuid);
        long diff = now - (lastTime != null ? lastTime : 0L);
        if (diff < (cd * 1000.0)) return (cd * 1000.0 - diff) / 1000.0;
        lastMessageTime.put(uuid, now);
        lastMessageText.put(uuid, message);
        return 0;
    }

    private boolean hasLetters(String text) {
        for (char c : text.toCharArray()) if (Character.isLetter(c)) return true;
        return false;
    }

    private boolean checkCaps(String m, int threshold) {
        int caps = 0, letters = 0;
        for (char c : m.toCharArray()) { if (Character.isLetter(c)) { letters++; if (Character.isUpperCase(c)) caps++; } }
        return letters > 3 && (caps * 100 / letters) >= threshold;
    }

    private void triggerCommands(String path, Player player, String msg, String orig, String target) {
        List<String> cmds = plugin.getConfigManager().getConfig().getStringList(path);
        if (cmds.isEmpty()) return;
        // User-controlled text must never reach PlaceholderAPI: "%server_ip%" typed in chat would be
        // expanded inside a console command. Expand PAPI on the template first, then insert the
        // text with '%' stripped.
        final String safeMsg = stripPercent(msg);
        final String safeOrig = stripPercent(orig);
        final String safeTarget = stripPercent(target);
        Bukkit.getScheduler().runTask(plugin.host(), () -> {
            boolean papi = Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI");
            for (String s : cmds) {
                String cmd = papi ? PlaceholderAPI.setPlaceholders(player, s) : s;
                cmd = cmd.replace("%player%", player.getName())
                        .replace("%message%", safeMsg)
                        .replace("%original%", safeOrig)
                        .replace("%target%", safeTarget);
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
            }
        });
    }

    static String stripPercent(String text) {
        return text == null ? "" : text.replace("%", "");
    }

    private void recordViolation(me.lovelace.lovechatfilter.api.events.ChatViolationEvent.ViolationType type) {
        if (plugin.getViolationStats() != null) plugin.getViolationStats().record(type.name(), java.time.LocalDate.now());
    }

    /**
     * Fires the informational ChatViolationEvent and forwards the signal to LoveBehavior (if
     * present) via reflection. Both are best-effort — a listener throwing, or LoveBehavior being
     * absent, must never affect the filtering decision that already happened in processChat.
     */
    private void fireViolation(Player player, me.lovelace.lovechatfilter.api.events.ChatViolationEvent.ViolationType type, int severity) {
        // The panel statistics count every caught violation, whether or not the reputation signals are switched on.
        recordViolation(type);
        if (!autoModEnabled) return;
        try {
            Bukkit.getPluginManager().callEvent(new me.lovelace.lovechatfilter.api.events.ChatViolationEvent(player, type, severity));
        } catch (Exception e) {
            plugin.getLogger().fine("Ошибка при вызове ChatViolationEvent: " + e.getMessage());
        }
        loveBehaviorBridge.reportViolation(player, type.name(), severity);
    }

    /**
     * Pure scan for configured courteous phrases — never touches {@code originalMessage} and
     * never affects the filtering outcome. Runs on the raw player text (not the caps/badwords
     * processed one) so it reflects what the player actually typed.
     */
    private void scanPolitePhrase(Player player, String originalMessage) {
        if (!autoModEnabled || politePhrasePattern == null) return;
        Matcher m = politePhrasePattern.matcher(originalMessage);
        if (!m.find()) return;
        String phrase = m.group();

        try {
            Bukkit.getPluginManager().callEvent(new me.lovelace.lovechatfilter.api.events.PolitePhraseEvent(player, phrase));
        } catch (Exception e) {
            plugin.getLogger().fine("Ошибка при вызове PolitePhraseEvent: " + e.getMessage());
        }
        loveBehaviorBridge.reportPolitePhrase(player, phrase);
    }

    /**
     * Sends a player-facing message whose text lives in config.yml (e.g. "anti-spam.message",
     * "anti-caps.message") - NOT in messages.yml. These two are distinct FileConfiguration
     * objects (see ConfigManager); ConfigManager#sendMessage only ever reads from messages.yml,
     * so calling it with a config.yml-only path such as "anti-spam.message" silently found nothing
     * (empty string -> early return) and the player never got warned at all, even though the
     * message text was right there in config.yml with a sensible default. Mirrors the existing
     * goodwords-detector cooldown-message handling below, which already reads config.yml directly
     * for the same reason.
     */
    private void sendConfigMessage(Player player, String path, String placeholder, String value) {
        String raw = plugin.getConfigManager().getConfig().getString(path);
        if (raw == null || raw.isEmpty() || raw.equalsIgnoreCase("NONE")) return;
        if (placeholder != null && value != null) {
            raw = raw.replace(placeholder, value);
        }
        player.sendMessage(mm.deserialize(raw));
    }

    private void playConfigSound(Player player, String path) {
        String soundName = plugin.getConfigManager().getConfig().getString(path);
        if (soundName == null || soundName.equalsIgnoreCase("NONE") || soundName.isEmpty()) return;
        try {
            org.bukkit.Sound sound = org.bukkit.Sound.valueOf(soundName.toUpperCase());
            player.playSound(player.getLocation(), sound, 1.0f, 1.0f);
        } catch (IllegalArgumentException e) {
            // Игнорируем ошибку звука
        }
    }

    private record FilterResult(String text, boolean wasFiltered) {}
}