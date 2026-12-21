package com.Johnny.wcx.dexkit.cache

import com.Johnny.wcx.constants.Preferences
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.features.core.BaseFeature
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.fs.KnownPaths
import com.Johnny.wcx.utils.fs.createDirsSafe
import org.json.JSONException
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.div
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Dex 缓存管理器
 * 负责管理 Dex 查找结果的缓存，支持版本控制和增量更新。
 *
 * 缓存的 key → value 由各 [com.Johnny.wcx.dexkit.dsl.BaseDexDelegate] 直接提供
 */
object DexCacheManager {

    private const val TAG = "DexCacheManager"

    private const val CACHE_DIR_NAME = "dex_cache"
    private const val CACHE_FILE_SUFFIX = ".json"
    private const val KEY_HOST_VERSION = "host_version"

    private val cacheDir: Path by lazy {
        (KnownPaths.moduleData / CACHE_DIR_NAME).createDirsSafe()
    }

    fun init(currentVer: String) {
        val cachedVer = WePrefs.getString(KEY_HOST_VERSION)
        if (cachedVer != currentVer) {
            WeLogger.i(TAG, "host version changed: $cachedVer -> $currentVer, resetting all cache")
            clearAllCache()
            Preferences.noDexResolve = false
            WeLogger.i(TAG, "disabling NO_DEX_RESOLVE due to host version change")
        }

        WePrefs.putString(KEY_HOST_VERSION, currentVer)
    }

    enum class CacheStatus {
        VALID, MISSING, CORRUPT, READ_ERROR, HASH_CHANGED, INCOMPLETE
    }

    data class CacheRead(
        val status: CacheStatus,
        val descriptors: Map<String, Any> = emptyMap(),
    )

    /**
     * 区分存储故障、定位实现变化与缺少锚点。哈希变化时绝不恢复旧描述符；
     * 同哈希的部分缓存只恢复非空字符串委托。保留既有占位符语义。
     */
    fun readItemCache(item: IResolveDex): CacheRead {
        require(item is BaseFeature)
        val text = try {
            getCacheFile(item.name).readText()
        } catch (e: NoSuchFileException) {
            WeLogger.d(TAG, "cache not found for ${item.name}")
            return CacheRead(CacheStatus.MISSING)
        } catch (e: Exception) {
            WeLogger.e(TAG, "failed to read cache for ${item.displayName}", e)
            return CacheRead(CacheStatus.READ_ERROR)
        }

        val json = try {
            JSONObject(text)
        } catch (e: JSONException) {
            // 不在读取时删除：可能其他进程正完成重建，成功写入会原子替换旧文件。
            WeLogger.e(TAG, "invalid cache JSON for ${item.displayName}", e)
            return CacheRead(CacheStatus.CORRUPT)
        }

        val currentHash = calculateMethodHash(item)
        if (currentHash != null && json.opt("methodHash") != currentHash) {
            WeLogger.d(TAG, "resolveDex of ${item.displayName} changed")
            return CacheRead(CacheStatus.HASH_CHANGED)
        }

        val descriptors = buildMap<String, Any> {
            for (delegate in item.dexDelegates) {
                val value = json.opt(delegate.key) as? String ?: continue
                if (value.isNotBlank() && value != "null") put(delegate.key, value)
            }
        }
        val missing = item.dexDelegates.map { it.key }.filterNot(descriptors::containsKey)
        if (missing.isNotEmpty()) {
            WeLogger.d(TAG, "cache incomplete for ${item.displayName}, missing keys: $missing")
            return CacheRead(CacheStatus.INCOMPLETE, descriptors)
        }
        return CacheRead(CacheStatus.VALID, descriptors)
    }

    fun isItemCacheValid(item: IResolveDex): Boolean =
        readItemCache(item).status == CacheStatus.VALID

    /**
     * 在同一目录写独占临时文件，再原子替换目标。失败时保留旧文件，
     * 不把 I/O 故障当作已完成适配。不同进程不会共用临时文件名。
     */
    fun saveItemCache(item: IResolveDex): Boolean {
        require(item is BaseFeature)
        var temporary: Path? = null
        return try {
            val cacheFile = getCacheFile(item.name)
            val json = JSONObject()
            calculateMethodHash(item)?.let { json.put("methodHash", it) }
            json.put("timestamp", System.currentTimeMillis())
            item.collectDescriptors().forEach { (key, value) -> json.put(key, value) }

            val staged = Files.createTempFile(cacheFile.parent, ".dex-", ".tmp")
            temporary = staged
            staged.writeText(json.toString(2))
            Files.move(staged, cacheFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            WeLogger.d(TAG, "cache saved for: ${item.displayName}")
            true
        } catch (e: Exception) {
            WeLogger.e(TAG, "failed to save cache for: ${item.displayName}", e)
            false
        } finally {
            temporary?.let { runCatching { it.deleteIfExists() } }
        }
    }

    fun clearAllCache() {
        cacheDir.listDirectoryEntries("*$CACHE_FILE_SUFFIX").forEach { path ->
            path.deleteIfExists()
        }
        clearSuppressed()
        WeLogger.i(TAG, "all cache cleared")
    }

    // ── 「已经适配过、但锚点在本微信版本确实不存在」抑制表 ────────────────────
    // resolveInlineDex 是逐委托容错的：某个锚点彻底失效时它不会抛异常，DexResolver
    // 会把这个 item 记成「成功」并写缓存，但缓存里仍然缺这个 key → 下次启动又判
    // outdated → 又弹「DEX 适配」→ 用户点重启 → 又弹，无限循环。
    // 记录「功能名@微信版本」，同版本不再重复弹窗（版本一变 clearAllCache 会清空重试）。
    private const val KEY_SUPPRESSED_ITEMS = "dex_adapt_suppressed_items"
    private const val KEY_SUPPRESSED_VERSION = "dex_adapt_suppressed_version"

    fun suppressItem(item: IResolveDex) {
        if (item !is BaseFeature) return
        val name = item.displayName
        val version = WePrefs.getString(KEY_HOST_VERSION).orEmpty()
        val items = readSuppressed(version)
        if (!items.add(name)) return
        WePrefs.putString(KEY_SUPPRESSED_VERSION, version)
        WePrefs.putString(KEY_SUPPRESSED_ITEMS, items.joinToString("\n"))
        WeLogger.w(
            TAG,
            "adapted but still incomplete: [$name] (host $version) — will not prompt again until host changes",
        )
    }

    fun isSuppressed(item: IResolveDex): Boolean {
        if (item !is BaseFeature) return false
        val version = WePrefs.getString(KEY_HOST_VERSION).orEmpty()
        return item.displayName in readSuppressed(version)
    }

    fun clearSuppressed() {
        runCatching {
            WePrefs.putString(KEY_SUPPRESSED_ITEMS, "")
            WePrefs.putString(KEY_SUPPRESSED_VERSION, "")
        }.onFailure { WeLogger.w(TAG, "clearSuppressed failed", it) }
    }

    private fun readSuppressed(version: String): MutableSet<String> {
        if (version.isBlank()) return mutableSetOf()
        if (WePrefs.getString(KEY_SUPPRESSED_VERSION).orEmpty() != version) return mutableSetOf()
        return WePrefs.getString(KEY_SUPPRESSED_ITEMS).orEmpty()
            .split('\n')
            .filter { it.isNotBlank() }
            .toMutableSet()
    }

    fun getOutdatedItems(items: List<IResolveDex>): List<IResolveDex> =
        items.filter { !isItemCacheValid(it) }

    // ---------------------------------------------------------------------------

    private fun getCacheFile(path: String): Path =
        cacheDir / (path.replace("/", "_") + CACHE_FILE_SUFFIX)

    /**
     * 获取 resolveDex 方法编译时生成的哈希，用于检测实现变化。
     * 返回 null 表示编译期未注册该 item 的 hash（构建期生成器漏注册）：
     * 调用方必须降级处理（跳过 hash 比对），绝不允许因此抛异常崩微信。
     */
    private fun calculateMethodHash(item: IResolveDex): String? {
        val className = item.javaClass.name
        val hash = GeneratedMethodHashes.HASHES[className]
        if (hash.isNullOrBlank()) {
            WeLogger.e(
                TAG,
                "no method hash registered for item $className; " +
                        "hash-based invalidation disabled for it, falling back to key-completeness check only"
            )
            return null
        }
        return hash
    }
}
