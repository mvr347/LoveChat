package me.lovelace.lovechat.listeners;

/** Pure cooldown arithmetic, kept free of Bukkit so it can be unit-tested. */
final class ChatCooldownRules {
    private ChatCooldownRules() {}

    /** Milliseconds left on a cooldown; 0 when the player bypasses it or no cooldown is configured. */
    static long remainingMillis(long lastMillis, long nowMillis, int cooldownSeconds, boolean bypass) {
        if (bypass || cooldownSeconds <= 0) return 0L;
        return Math.max(0L, lastMillis + cooldownSeconds * 1000L - nowMillis);
    }
}
