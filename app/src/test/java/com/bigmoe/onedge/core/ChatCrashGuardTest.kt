package com.bigmoe.onedge.core

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatCrashGuardTest {
    private val dir = File.createTempFile("bmoe-guard", "").apply { delete(); mkdirs() }

    @After
    fun tidy() { ChatCrashGuard.shown = null; dir.deleteRecursively() }

    @Test
    fun onlyTheChatOnTheScreenIsSuspect() {
        ChatCrashGuard.initForTest(dir)
        ChatCrashGuard.crashed() // no chat shown
        assertFalse(ChatCrashGuard.isSuspect("a"))
        ChatCrashGuard.shown = "a"; ChatCrashGuard.crashed()
        ChatCrashGuard.shown = "b"; ChatCrashGuard.crashed()
        assertTrue(ChatCrashGuard.isSuspect("a"))
        assertTrue(ChatCrashGuard.isSuspect("b"))
        assertFalse(ChatCrashGuard.isSuspect("c"))
        ChatCrashGuard.clear("a")
        assertFalse(ChatCrashGuard.isSuspect("a"))
        assertTrue(ChatCrashGuard.isSuspect("b"))
    }
}
