package com.screwbot.app

import android.content.Context
import com.screwbot.core.bot.Memory
import java.io.File

/** What the bot has learned, in a file of the app. It stays when the app is updated. */
object Experience {
    private var memory: Memory? = null

    @Synchronized
    fun get(context: Context): Memory = memory ?: Memory(FileStore(File(context.applicationContext.filesDir, "memory.txt"))).also { memory = it }

    private class FileStore(private val file: File) : Memory.Store {
        override fun load(): String? = if (file.exists()) runCatching { file.readText() }.getOrNull() else null

        override fun save(text: String) {
            // never leave half a file behind
            val tmp = File(file.path + ".tmp")
            runCatching { tmp.writeText(text); tmp.renameTo(file) }
        }
    }
}
