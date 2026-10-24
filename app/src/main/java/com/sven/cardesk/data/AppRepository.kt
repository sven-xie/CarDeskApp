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
     * Starts loading the installed app list in the background and refreshes the on-disk cache.
     * Called once the privacy flow completes so the next cold start can render the quick launch
     * row directly from cache.
     */
    fun warmUp() {
        if (warmUpJob?.isActive == true) return
        warmUpJob = scope.launch { refreshIfStale() }
    }

    suspend fun loadCachedApps(): List<AppInfo> = withContext(Dispatchers.IO) {
        memoryCache ?: readCache().also { cached ->
            if (cached.isNotEmpty()) memoryCache = cached
        }
    }

    suspend fun ensureAppsLoaded(): List<AppInfo> {
        val cached = loadCachedApps()
        return cached.ifEmpty { refreshIfStale() }
    }

    suspend fun refreshIfStale(): List<AppInfo> = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val cached = memoryCache ?: readCache()
            if (cached.isNotEmpty() &&
                SystemClock.elapsedRealtime() - lastRefreshAt < MIN_REFRESH_INTERVAL_MS
            ) {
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
        cacheDir.mkdirs()
        iconDir.mkdirs()
        val previous = readCacheEntries().associateBy { it.packageName }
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
                    iconProvider
                ),
                isSystem = isSystem,
                popularity = PopularApps.rankFor(packageName, resolvedLabel)
            )
        }

        // 1. Installed packages that expose a launch intent. PackageInfo also gives us
        //    lastUpdateTime, which lets us reuse the cached icon until the app changes.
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

        // 2. Standard launcher activities.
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

        // 3. LauncherApps is the canonical source for launcher-visible activities.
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
        return sorted
    }

    private fun loadOrCreateIcon(
        packageName: String,
        previous: CachedAppEntry?,
        lastUpdateTime: Long,
        iconProvider: () -> Drawable
    ): Drawable {
        val file = iconFile(packageName)
        if (previous != null && previous.lastUpdateTime == lastUpdateTime && file.exists()) {
            loadIcon(file)?.let { return it }
        }
        val raw = runCatching { iconProvider() }.getOrDefault(ColorDrawable(0))
        val bitmap = runCatching { IconUtils.roundedBitmap(raw) }.getOrNull()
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
            // A partially missing icon cache is not trustworthy; let a refresh rebuild it.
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
        val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: return null
        return BitmapDrawable(appContext.resources, bitmap)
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
    )

    private data class CachedAppEntry(
        val packageName: String,
        val label: String,
        val isSystem: Boolean,
        val popularity: Int,
        val lastUpdateTime: Long
    )

    companion object {
        private const val CACHE_DIR = "app_cache"
        private const val ICON_DIR = "icons"
        private const val CACHE_FILE = "apps.json"
        private const val CACHE_VERSION = 1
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
