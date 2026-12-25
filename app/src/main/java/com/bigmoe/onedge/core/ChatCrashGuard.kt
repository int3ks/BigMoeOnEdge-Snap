package com.bigmoe.onedge.core

import android.content.Context
import java.io.File

/**
 * Remembers which chat was on the screen when the app closed with a Kotlin/Java crash. What a chat holds is saved, so
 * a message the chat view cannot draw closes the app again each time the chat is opened, and there is no way in to
 * read, export or delete it. Such a chat opens as plain text instead (ChatScreen), until the user asks for the normal
 * view.
 */
object ChatCrashGuard {
    private const val FILE = "crashed-chats.txt"
    private const val MAX_CHATS = 50

    /** The chat the chat page shows, null on any other page. */
    @Volatile var shown: String? = null
    private var file: File? = null

    fun init(context: Context) { file = File(context.filesDir, FILE) }

    private fun chats(): List<String> = file?.takeIf { it.isFile }?.readLines()?.filter { it.isNotBlank() }.orEmpty()

    /** Called by the crash handler, on the way out: a crash of the main thread while a chat was shown. */
    fun crashed() {
        val id = shown ?: return
        runCatching { file?.writeText((chats() - id + id).takeLast(MAX_CHATS).joinToString("\n")) }
    }

    fun isSuspect(chatId: String): Boolean = runCatching { chatId in chats() }.getOrDefault(false)

    /** The user wants the normal view back. If it closes the app again, the chat is noted again. */
    fun clear(chatId: String) {
        runCatching { file?.writeText((chats() - chatId).joinToString("\n")) }
    }

    internal fun initForTest(dir: File) { file = File(dir, FILE) }
}
