package com.sven.cardesk.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Process
import android.os.SystemClock
import com.google.gson.Gson
import com.sven.cardesk.core.log.AppLog
import com.sven.cardesk.utils.IconUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.Collator
import java.util.Locale

class AppRepository private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val packageManager: PackageManager = appContext.packageManager
    private val gson = Gson()
    private val cacheDir = File(appContext.filesDir, CACHE_DIR)
    private val iconDir = File(cacheDir, ICON_DIR)
    private val cacheFile = File(cacheDir, CACHE_FILE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()

    @Volatile
    private var memoryCache: List<AppInfo>? = null

    @Volatile
    private var lastRefreshAt = 0L

    private var warmUpJob: Job? = null

    /**
     * 在后台开始加载已安装应用列表，并刷新磁盘缓存。
     * 隐私协议流程结束后调用一次，使下次冷启动可以直接从缓存渲染快捷启动栏。
     */
    fun warmUp() {
        if (warmUpJob?.isActive == true) return
        AppLog.logI("AppRepository 开始后台预热应用缓存")
        warmUpJob = scope.launch { refreshIfStale() }
    }

    suspend fun loadCachedApps(): List<AppInfo> = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val cached = memoryCache ?: readCache().also { loaded ->
                if (loaded.isNotEmpty()) memoryCache = loaded
            }
            if (cached.isEmpty()) {
                AppLog.logW("AppRepository 缓存为空，等待重新扫描")
            } else {
                AppLog.logI("AppRepository 缓存加载完成：${cached.size} 个应用")
            }
            cached
        }
    }

    suspend fun refreshIfStale(): List<AppInfo> = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val cached = memoryCache ?: readCache().also { loaded ->
                // 先放入内存缓存，扫描时 loadOrCreateIcon 才能复用已解码的图标。
                if (loaded.isNotEmpty()) memoryCache = loaded
            }
            if (cached.isNotEmpty() &&
                SystemClock.elapsedRealtime() - lastRefreshAt < MIN_REFRESH_INTERVAL_MS
            ) {
                AppLog.logI("AppRepository 命中缓存，跳过重新扫描：${cached.size} 个应用")
                memoryCache = cached
                return@withLock cached
            }
            scanAndPersist()
        }
    }

    suspend fun refreshApps(): List<AppInfo> = withContext(Dispatchers.IO) {
        refreshMutex.withLock { scanAndPersist() }
    }

    private fun scanAndPersist(): List<AppInfo> {
        AppLog.logI("AppRepository 开始扫描已安装应用")
        cacheDir.mkdirs()
        iconDir.mkdirs()
        val previous = readCacheEntries().associateBy { it.packageName }
        // 冷启动时已从磁盘解码过一轮图标，扫描时直接复用，避免同一批图标在内存里存在两份。
        val reusableIcons = memoryCache.orEmpty().associateBy { it.packageName }
        val updateTimes = HashMap<String, Long>()
        val apps = LinkedHashMap<String, AppInfo>()

        fun add(
            packageName: String,
            label: CharSequence,
            isSystem: Boolean,
            lastUpdateTime: Long,
            iconProvider: () -> Drawable
        ) {
            if (packageName == appContext.packageName || apps.containsKey(packageName)) {
                return
            }
            val resolvedLabel = label.toString().ifBlank { packageName }
            val previousEntry = previous[packageName]
            val resolvedUpdateTime = lastUpdateTime
                .takeIf { it > 0 }
                ?: previousEntry?.lastUpdateTime
                ?: 0L
            updateTimes[packageName] = resolvedUpdateTime
            apps[packageName] = AppInfo(
                packageName = packageName,
                label = resolvedLabel,
                icon = loadOrCreateIcon(
                    packageName,
                    previousEntry,
                    resolvedUpdateTime,
                    reusableIcons[packageName]?.icon,
                    iconProvider
                ),
                isSystem = isSystem,
                popularity = PopularApps.rankFor(packageName, resolvedLabel)
            )
        }

        // 1. 带有启动 Intent 的已安装应用。PackageInfo 还能提供
        //    lastUpdateTime，可在应用未变更时复用已缓存的图标。
        @Suppress("DEPRECATION")
        runCatching {
            packageManager.getInstalledPackages(PackageManager.GET_META_DATA)
        }.getOrDefault(emptyList()).forEach { packageInfo ->
            val info = packageInfo.applicationInfo ?: return@forEach
            val packageName = packageInfo.packageName
            updateTimes[packageName] = packageInfo.lastUpdateTime
            if (packageName == appContext.packageName) return@forEach
            if (runCatching {
                    packageManager.getLaunchIntentForPackage(packageName)
                }.getOrNull() == null
            ) {
                return@forEach
            }
            add(
                packageName,
                runCatching { packageManager.getApplicationLabel(info) }
                    .getOrDefault(packageName),
                isSystemApp(info),
                packageInfo.lastUpdateTime
            ) {
                runCatching { packageManager.getApplicationIcon(info) }
                    .getOrDefault(ColorDrawable(0))
            }
        }

        // 2. 标准桌面启动 Activity。
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        runCatching {
            packageManager.queryIntentActivities(intent, 0)
        }.getOrDefault(emptyList()).forEach { resolved ->
            val info = resolved.activityInfo ?: return@forEach
            if (info.packageName == appContext.packageName) return@forEach
            add(
                info.packageName,
                runCatching { resolved.loadLabel(packageManager) }
                    .getOrDefault(info.packageName),
                isSystemApp(info.applicationInfo),
                updateTimes[info.packageName]
                    ?: previous[info.packageName]?.lastUpdateTime
                    ?: 0L
            ) {
                runCatching { resolved.loadIcon(packageManager) }
                    .getOrDefault(ColorDrawable(0))
            }
        }

        // 3. LauncherApps 是获取桌面可见 Activity 的标准来源。
        runCatching {
            appContext.getSystemService(LauncherApps::class.java)
                ?.getActivityList(null, Process.myUserHandle())
        }.getOrNull().orEmpty().forEach { activityInfo ->
            val info = activityInfo.applicationInfo
            add(
                info.packageName,
                activityInfo.label,
                isSystemApp(info),
                updateTimes[info.packageName]
                    ?: previous[info.packageName]?.lastUpdateTime
                    ?: 0L
            ) {
                runCatching { activityInfo.getBadgedIcon(0) }
                    .getOrDefault(ColorDrawable(0))
            }
        }

        val collator = Collator.getInstance(Locale.CHINA)
        val sorted = apps.values.sortedWith { first, second ->
            collator.compare(first.label, second.label)
        }
        val entries = sorted.map { app ->
            CachedAppEntry(
                packageName = app.packageName,
                label = app.label,
                isSystem = app.isSystem,
                popularity = app.popularity,
                lastUpdateTime = updateTimes[app.packageName] ?: 0L
            )
        }
        writeCache(entries)
        cleanupIcons(sorted.map { it.packageName }.toSet())
        memoryCache = sorted
        lastRefreshAt = SystemClock.elapsedRealtime()
        AppLog.logI("AppRepository 应用扫描完成：${sorted.size} 个应用")
        return sorted
    }

    private fun loadOrCreateIcon(
        packageName: String,
        previous: CachedAppEntry?,
        lastUpdateTime: Long,
        cachedIcon: Drawable?,
        iconProvider: () -> Drawable
    ): Drawable {
        val file = iconFile(packageName)
        if (previous != null && previous.lastUpdateTime == lastUpdateTime) {
            cachedIcon?.let {
                if (!file.exists() && it is BitmapDrawable) {
                    runCatching { saveIcon(it.bitmap, file) }
                }
                return it
            }
            loadIcon(file)?.let { return it }
        }
        val raw = runCatching { iconProvider() }.getOrDefault(ColorDrawable(0))
        val bitmap = runCatching { IconUtils.originalBitmap(raw) }.getOrNull()
            ?: return raw
        runCatching { saveIcon(bitmap, file) }
        return BitmapDrawable(appContext.resources, bitmap)
    }

    private fun readCache(): List<AppInfo> {
        val entries = readCacheEntries()
        if (entries.isEmpty()) return emptyList()
        val apps = entries.mapNotNull { entry ->
            val icon = loadIcon(iconFile(entry.packageName)) ?: return@mapNotNull null
            AppInfo(
                packageName = entry.packageName,
                label = entry.label,
                icon = icon,
                isSystem = entry.isSystem,
                popularity = entry.popularity
            )
        }
        if (apps.isEmpty() || apps.size != entries.size) {
            // 图标缓存缺失时不值得信任，交由一次重新扫描重建。
            AppLog.logW("AppRepository 图标缓存不完整，回退到重新扫描")
            return emptyList()
        }
        val collator = Collator.getInstance(Locale.CHINA)
        return apps.sortedWith { first, second ->
            collator.compare(first.label, second.label)
        }
    }

    private fun readCacheEntries(): List<CachedAppEntry> {
        if (!cacheFile.exists()) return emptyList()
        return runCatching {
            val envelope = gson.fromJson(cacheFile.readText(), CacheEnvelope::class.java)
                ?: return@runCatching emptyList()
            if (envelope.version != CACHE_VERSION) {
                emptyList()
            } else {
                envelope.apps.orEmpty()
            }
        }.getOrDefault(emptyList())
    }

    private fun writeCache(entries: List<CachedAppEntry>) {
        runCatching {
            cacheDir.mkdirs()
            val temp = File(cacheDir, "$CACHE_FILE.tmp")
            temp.writeText(gson.toJson(CacheEnvelope(CACHE_VERSION, entries)))
            if (cacheFile.exists() && !cacheFile.delete()) {
                temp.copyTo(cacheFile, overwrite = true)
                temp.delete()
            } else if (!temp.renameTo(cacheFile)) {
                temp.copyTo(cacheFile, overwrite = true)
                temp.delete()
            }
        }
    }

    private fun saveIcon(bitmap: Bitmap, file: File) {
        iconDir.mkdirs()
        FileOutputStream(file).use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        }
    }

    private fun loadIcon(file: File): Drawable? {
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sampleSize = calculateInSampleSize(
            bounds.outWidth,
            bounds.outHeight,
            IconUtils.MAX_ICON_SIZE
        )
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bitmap = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
        if (bitmap.width > IconUtils.MAX_ICON_SIZE || bitmap.height > IconUtils.MAX_ICON_SIZE) {
            val scaled = IconUtils.scaleToMax(bitmap, IconUtils.MAX_ICON_SIZE) ?: bitmap
            if (scaled !== bitmap) {
                bitmap.recycle()
                bitmap = scaled
            }
        }
        return BitmapDrawable(appContext.resources, bitmap)
    }

    private fun calculateInSampleSize(
        width: Int,
        height: Int,
        targetSize: Int
    ): Int {
        var sample = 1
        var halfWidth = width / 2
        var halfHeight = height / 2
        while (halfWidth / sample > targetSize || halfHeight / sample > targetSize) {
            sample *= 2
        }
        return sample
    }

    private fun cleanupIcons(keepPackages: Set<String>) {
        val keepNames = keepPackages.mapTo(HashSet()) { iconFile(it).name }
        iconDir.listFiles()?.forEach { file ->
            if (file.name !in keepNames) {
                runCatching { file.delete() }
            }
        }
    }

    private fun iconFile(packageName: String): File =
        File(iconDir, packageName.replace('/', '_') + ".png")

    private fun isSystemApp(info: ApplicationInfo?): Boolean {
        if (info == null) return false
        val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        return info.flags and systemFlags != 0
    }

    private data class CacheEnvelope(
        val version: Int,
        val apps: List<CachedAppEntry>?
    ) : BaseBean()

    private data class CachedAppEntry(
        val packageName: String,
        val label: String,
        val isSystem: Boolean,
        val popularity: Int,
        val lastUpdateTime: Long
    ) : BaseBean()

    companion object {
        private const val CACHE_DIR = "app_cache"
        private const val ICON_DIR = "icons"
        private const val CACHE_FILE = "apps.json"
        private const val CACHE_VERSION = 4
        private const val MIN_REFRESH_INTERVAL_MS = 30_000L

        @Volatile
        private var instance: AppRepository? = null

        fun get(context: Context): AppRepository =
            instance ?: synchronized(this) {
                instance ?: AppRepository(context.applicationContext).also {
                    instance = it
                }
            }
    }
}
