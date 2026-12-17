package com.neekhar.pccontrol.core.storage

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import kotlin.reflect.KType
import kotlin.reflect.typeOf

@Serializable
internal data class CacheEnvelope(
    val v: Int = LocalCache.CACHE_VERSION,
    val ts: Long,
    val payload: String,
)

/**
 * Fast two-tier (in-memory + disk JSON) stale-while-revalidate cache rooted in `context.cacheDir`.
 * Mirrors `src/lib/cache.ts` with versioned envelopes and safe error isolation.
 */
class LocalCache(
    private val directory: File,
    @PublishedApi internal val json: Json = DefaultJson,
    @PublishedApi internal val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    constructor(
        context: Context,
        json: Json = DefaultJson,
    ) : this(
        directory = File(context.applicationContext.cacheDir, CACHE_DIR_NAME),
        json = json,
    )

    @PublishedApi
    internal data class MemoryEntry(
        val ts: Long,
        val payload: String,
        val decoded: Any? = null,
        val decodedType: KType? = null,
    )

    private val memoryLock = Any()
    private val memory = object : LinkedHashMap<String, MemoryEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MemoryEntry>?): Boolean =
            size > MAX_MEMORY_ENTRIES
    }

    init {
        runCatching {
            if (!directory.exists()) {
                directory.mkdirs()
            }
        }
    }

    /**
     * Synchronous lookup for instant stale-while-revalidate initial screen state.
     * Returns the in-memory decoded object when warm (zero JSON parsing), falling back to disk.
     */
    inline fun <reified T> get(key: String, maxAgeMs: Long? = null): T? {
        val targetType = typeOf<T>()
        val entry = getEntry(key, maxAgeMs) ?: return null
        if (entry.decodedType == targetType && entry.decoded is T) {
            return entry.decoded
        }
        val parsed = runCatching { json.decodeFromString<T>(entry.payload) }.getOrNull() ?: return null
        cacheDecoded(key, entry.ts, entry.payload, parsed, targetType)
        return parsed
    }

    /** IO-dispatched lookup when reading larger blobs off the main thread. */
    suspend inline fun <reified T> getAsync(key: String, maxAgeMs: Long? = null): T? =
        withContext(ioDispatcher) {
            get<T>(key, maxAgeMs)
        }

    /** Updates memory immediately (with decoded object) and persists atomically to disk. */
    inline fun <reified T> put(key: String, value: T) {
        val targetType = typeOf<T>()
        runCatching {
            val encoded = json.encodeToString(value)
            putRawPayload(key, encoded, decoded = value, decodedType = targetType)
        }
    }

    /** IO-dispatched write for larger payloads. */
    suspend inline fun <reified T> putAsync(key: String, value: T) =
        withContext(ioDispatcher) {
            put(key, value)
        }

    fun getString(key: String, maxAgeMs: Long? = null): String? = getEntry(key, maxAgeMs)?.payload

    fun putString(key: String, value: String) {
        putRawPayload(key, value)
    }

    suspend fun putStringAsync(key: String, value: String) =
        withContext(ioDispatcher) {
            putString(key, value)
        }

    fun getTimestamp(key: String): Long? {
        synchronized(memoryLock) {
            memory[key]?.let { return it.ts }
        }
        val env = readEnvelopeFromDisk(key) ?: return null
        synchronized(memoryLock) {
            memory[key] = MemoryEntry(ts = env.ts, payload = env.payload)
        }
        return env.ts
    }

    fun remove(key: String) {
        synchronized(memoryLock) {
            memory.remove(key)
        }
        runCatching {
            fileForKey(key).delete()
        }
    }

    fun clear() {
        synchronized(memoryLock) {
            memory.clear()
        }
        runCatching {
            directory.listFiles()?.forEach { it.delete() }
        }
    }

    /** Clears only the in-memory layer (primarily for testing disk persistence). */
    internal fun clearMemoryOnly() {
        synchronized(memoryLock) {
            memory.clear()
        }
    }

    @PublishedApi
    internal fun cacheDecoded(key: String, ts: Long, payload: String, value: Any?, type: KType) {
        synchronized(memoryLock) {
            val cur = memory[key]
            if (cur == null || cur.ts == ts) {
                memory[key] = MemoryEntry(ts = ts, payload = payload, decoded = value, decodedType = type)
            }
        }
    }

    @PublishedApi
    internal fun getEntry(key: String, maxAgeMs: Long? = null): MemoryEntry? {
        val now = clockMs()
        val hit = synchronized(memoryLock) { memory[key] }
        if (hit != null) {
            if (maxAgeMs != null && now - hit.ts > maxAgeMs) {
                remove(key)
                return null
            }
            return hit
        }

        val env = readEnvelopeFromDisk(key) ?: return null
        if (maxAgeMs != null && now - env.ts > maxAgeMs) {
            remove(key)
            return null
        }
        val entry = MemoryEntry(ts = env.ts, payload = env.payload)
        synchronized(memoryLock) {
            memory[key] = entry
        }
        return entry
    }

    @PublishedApi
    internal fun getRawPayload(key: String, maxAgeMs: Long? = null): String? =
        getEntry(key, maxAgeMs)?.payload

    @PublishedApi
    internal fun putRawPayload(
        key: String,
        payload: String,
        decoded: Any? = null,
        decodedType: KType? = null,
    ) {
        val now = clockMs()
        synchronized(memoryLock) {
            memory[key] = MemoryEntry(ts = now, payload = payload, decoded = decoded, decodedType = decodedType)
        }
        runCatching {
            if (!directory.exists()) directory.mkdirs()
            val target = fileForKey(key)
            val tmp = File(directory, "${target.name}.tmp")
            val content = json.encodeToString(CacheEnvelope(v = CACHE_VERSION, ts = now, payload = payload))
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun readEnvelopeFromDisk(key: String): CacheEnvelope? {
        val file = fileForKey(key)
        if (!file.isFile) return null
        return runCatching {
            val raw = file.readText(Charsets.UTF_8)
            val env = json.decodeFromString<CacheEnvelope>(raw)
            if (env.v != CACHE_VERSION) {
                file.delete()
                null
            } else {
                env
            }
        }.getOrElse {
            runCatching { file.delete() }
            null
        }
    }

    private fun fileForKey(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            for (b in digest) {
                val i = b.toInt() and 0xFF
                append(HEX_CHARS[i ushr 4])
                append(HEX_CHARS[i and 0x0F])
            }
        }
        return File(directory, "$hex.json")
    }

    companion object {
        const val CACHE_VERSION = 1
        private const val CACHE_DIR_NAME = "pc_local_cache"
        private const val MAX_MEMORY_ENTRIES = 64
        private const val HEX_CHARS = "0123456789abcdef"

        val DefaultJson: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }
    }
}
