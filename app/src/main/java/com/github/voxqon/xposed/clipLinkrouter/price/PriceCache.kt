package com.github.voxqon.xposed.clipLinkrouter.price

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal class PriceCache(
    private val directory: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    suspend fun put(id: String, details: PriceDetails) = withContext(ioDispatcher) {
        synchronized(lock) {
            runCatching {
                directory.mkdirs()
                prune()
                val target = file(id) ?: return@runCatching
                val temp = File(directory, "$id.tmp")
                try {
                    temp.writeText(details.cacheJson().toString())
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    temp.delete()
                }
                prune()
            }
        }
    }

    suspend fun get(id: String): PriceDetails? = withContext(ioDispatcher) {
        synchronized(lock) {
            runCatching {
                prune()
                val target = file(id)?.takeIf { it.isFile && it.length() in 1..(4L * 1024 * 1024) }
                target?.let { PriceParser.parse(JSONObject(it.readText())).takeIf(PriceDetails::hasPrices) }
            }.getOrNull()
        }
    }

    suspend fun clean() = withContext(ioDispatcher) { synchronized(lock) { prune() } }

    private fun file(id: String): File? = if (runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false))
        File(directory, "$id.json") else null

    private fun prune() {
        val currentTime = now()
        val files = directory.listFiles().orEmpty()
        files.filter { currentTime - it.lastModified() !in 0 until PRICE_NOTIFICATION_TTL }.forEach { it.delete() }
        files.filter { it.isFile && it.extension == "json" }.sortedByDescending(File::lastModified)
            .drop(5).forEach { it.delete() }
    }
}

internal const val PRICE_NOTIFICATION_TTL = 10 * 60_000L
