package me.lovelace.lovechat.listeners;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ChatCooldownRulesTest {
    @Test
    void cooldownBlocksWithoutBypass() {
        assertEquals(3000L, ChatCooldownRules.remainingMillis(10_000L, 10_000L, 3, false));
    }

    @Test
    void bypassLiftsCooldown() {
        assertEquals(0L, ChatCooldownRules.remainingMillis(10_000L, 10_000L, 3, true));
    }

    @Test
    void expiredCooldownIsZero() {
        assertEquals(0L, ChatCooldownRules.remainingMillis(0L, 10_000L, 3, false));
    }
}
