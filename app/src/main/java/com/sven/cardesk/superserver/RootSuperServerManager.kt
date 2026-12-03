package com.sven.cardesk.superserver

import android.content.Context
import android.os.Process
import com.sven.cardesk.BuildConfig
import com.sven.cardesk.R
import com.sven.cardesk.core.log.AppLog
import java.io.File
import java.security.MessageDigest

/**
 * root 环境下的 MySuperServer 部署器。
 *
 * <p>目标：模拟定制平板 / 车机的固定环境，让 MySuperServer 以 root(uid=0)
 * 的 `app_process` 进程常驻。APP 启动时不再通过 ADB 推 Jar、拼 app_process
 * 命令，而是：</p>
 *
 * <ol>
 *   <li>把 `res/raw/superserver.jar` 写到 `/data/adb/mycardesk/superserver.jar`；</li>
 *   <li>安装看护脚本 `/data/adb/mycardesk/run_superserver.sh`；</li>
 *   <li>安装开机脚本 `/data/adb/service.d/mycardesk-superserver.sh`；</li>
 *   <li>只等待 MySuperServer 通过 ContentProvider 回传 Binder。</li>
 * </ol>
 *
 * <p>APP 升级导致 Jar 内容变化时，看护脚本会被重启，服务端自动加载新 Jar。
 * 所有 root 命令都来自本类常量，不接受外部输入拼接。</p>
 */
internal object RootSuperServerManager {

    private const val TAG = "RootSuperServer"

    private const val SERVER_DIR = "/data/adb/mycardesk"
    private const val SERVER_JAR = "$SERVER_DIR/superserver.jar"
    private const val RUN_SCRIPT = "$SERVER_DIR/run_superserver.sh"
    private const val CONFIG_FILE = "$SERVER_DIR/config.sh"
    private const val VERSION_FILE = "$SERVER_DIR/version"
    private const val WATCHDOG_SCRIPT = "$SERVER_DIR/watchdog.sh"
    private const val LOG_DIR = "/storage/emulated/0/Android/data/com.sven.cardesk/files/log"
    private const val BOOT_SCRIPT = "/data/adb/service.d/mycardesk-superserver.sh"
    private const val MODULE_MARKER = "/data/local/tmp/mycardesk_superserver_module"

    private val lock = Any()

    /**
     * 服务端是否由 Magisk 模块托管。
     *
     * <p>模块会把 superserver.jar / 看护脚本内置到 /data/adb/mycardesk，
     * 并写入该标记。APP 检测到标记后只等待 Binder，不再用自己的 raw jar
     * 覆盖模块服务端；这样 APP 可以随时卸载 / 重装，服务端始终可用。</p>
     */
    fun isModuleManaged(): Boolean {
        return runCatching { File(MODULE_MARKER).exists() }.getOrDefault(false)
    }

    @Volatile
    private var cachedJar: ByteArray? = null

    @Volatile
    private var cachedJarHash: String? = null

    @Volatile
    private var cachedRunScript: String? = null

    /**
     * 确保 root 服务端已经部署并启动。
     *
     * @return true 表示 root 命令成功执行；Binder 是否已经注册由调用方继续等待。
     */
    fun ensureStarted(context: Context): Boolean {
        synchronized(lock) {
            if (isModuleManaged()) {
                // 模块内置模式：Jar 和脚本由 Magisk 模块维护，APP 不覆盖，
                // 只在服务端确实没运行时尝试用 root 拉起看护脚本。
                AppLog.logI("$TAG 检测到 Magisk 内置 MySuperServer，跳过 APP 部署")
                return startSupervisor()
            }
            if (!RootShell.isAvailable()) {
                return false
            }
            val jar = readServerJar(context) ?: return false
            val version = versionTag(context, jar)
            val currentVersion = RootShell.exec("cat $VERSION_FILE 2>/dev/null")
                .output
                .trim()
            if (currentVersion != version) {
                AppLog.logI("$TAG 部署 MySuperServer：$currentVersion -> $version")
                if (!deploy(context, jar, version)) {
                    return false
                }
            }
            return startSupervisor()
        }
    }

    private fun readServerJar(context: Context): ByteArray? {
        cachedJar?.let { return it }
        return runCatching {
            context.resources.openRawResource(R.raw.superserver).use { it.readBytes() }
        }.onSuccess {
            cachedJar = it
        }.onFailure {
            AppLog.logW("$TAG 读取 superserver.jar 失败：${it.message}")
        }.getOrNull()
    }

    private fun versionTag(context: Context, jar: ByteArray): String {
        val jarHash = cachedJarHash ?: sha256(jar).also { cachedJarHash = it }
        val script = readRunScript(context)
        val scriptHash = script?.let { sha256(it.toByteArray(Charsets.UTF_8)) } ?: "unknown"
        // APP 每次覆盖安装都会更新 lastUpdateTime。把它写进版本号，
        // 保证重装后服务端一定重新部署 / 重启，避免常驻进程继续使用
        // 旧 APK 加载出来的 UserService ClassLoader。
        val apkStamp = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        val userId = Process.myUid() / 100000
        return "${BuildConfig.VERSION_CODE}-$apkStamp-$jarHash-$scriptHash-" +
                "${LOG_DIR.hashCode()}-u$userId-a${Process.myUid()}"
    }

    private fun readRunScript(context: Context): String? {
        cachedRunScript?.let { return it }
        return runCatching {
            context.resources.openRawResource(R.raw.run_superserver)
                .use { it.readBytes().toString(Charsets.UTF_8) }
        }.onSuccess {
            cachedRunScript = it
        }.onFailure {
            AppLog.logW("$TAG 读取 run_superserver.sh 失败：${it.message}")
        }.getOrNull()
    }

    private fun sha256(bytes: ByteArray): String {
        return runCatching {
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                .take(16)
        }.getOrDefault("unknown")
    }

    private fun deploy(context: Context, jar: ByteArray, version: String): Boolean {
        val runScript = readRunScript(context) ?: return false

        if (!stopExistingSupervisor()) {
            AppLog.logW("$TAG 停止旧 MySuperServer 失败，继续尝试覆盖部署")
        }
        if (!RootShell.writeFile(SERVER_JAR, jar, "644").success) {
            return false
        }
        if (!RootShell.writeTextFile(RUN_SCRIPT, runScript, "755").success) {
            return false
        }
        if (!RootShell.writeTextFile(CONFIG_FILE, buildConfig(context), "600").success) {
            return false
        }
        if (!RootShell.writeTextFile(BOOT_SCRIPT, BOOT_SCRIPT_CONTENT, "755").success) {
            return false
        }
        val markVersion = RootShell.exec(
            "mkdir -p $SERVER_DIR && printf '%s\\n' '$version' > $VERSION_FILE"
        )
        if (!markVersion.success) {
            return false
        }
        AppLog.logI("$TAG MySuperServer root 部署完成：$version")
        return true
    }

    private fun buildConfig(context: Context): String {
        val userId = Process.myUid() / 100000
        return buildString {
            appendLine("PKG=${context.packageName}")
            appendLine("TOKEN=${SuperServerConstants.BINDER_TOKEN}")
            appendLine("USER_ID=$userId")
            // 固定 0：服务端按包名动态解析 APP 当前 UID。APP 卸载重装后
            // UID 会变化，写死旧 UID 会导致 RemoteBinderSender 不再下发 Binder。
            appendLine("APP_UID=0")
            appendLine("LOG_DIR=$LOG_DIR")
        }
    }

    private fun stopExistingSupervisor(): Boolean {
        // 先杀掉所有旧 watchdog / supervisor，再清理锁和 MySuperServer。
        // 不能只按 pidfile 杀：旧版本 supervisor 退出时会误删别人的 pidfile，
        // 现场可能残留多个看护进程。
        val command = buildString {
            append("for p in /proc/[0-9]*; do ")
            append("c=\$(tr '\\0' ' ' < \"\$p/cmdline\" 2>/dev/null) || continue; ")
            append("case \"\$c\" in ")
            append("*\"/data/adb/mycardesk/run_superserver.sh\"*|")
            append("*\"/data/adb/mycardesk/watchdog.sh\"*) ")
            append("case \"\$c\" in *\" -c \"*) continue;; esac; ")
            append("kill -9 \"\${p#/proc/}\" 2>/dev/null;; ")
            append("esac; ")
            append("done; ")
            append("rm -rf $SERVER_DIR/watchdog.lock $SERVER_DIR/supervisor.lock; ")
            append("rm -f $SERVER_DIR/watchdog.pid $SERVER_DIR/supervisor.pid; ")
            append("killall -9 MySuperServer 2>/dev/null; true")
        }
        return RootShell.exec(command).success
    }

    private fun startSupervisor(): Boolean {
        // SKIP_BOOT_WAIT=1：APP 已经在前台，不必等 sys.boot_completed。
        // setsid + 重定向让看护进程脱离 su / APP，APP 退出后仍继续运行。
        // 优先启动 watchdog（如果模块已部署），由 watchdog 保证
        // run_superserver.sh 和 app_process 常驻。
        val command = buildString {
            append("if [ -x '$WATCHDOG_SCRIPT' ]; then ")
            append("SKIP_BOOT_WAIT=1 setsid /system/bin/sh '$WATCHDOG_SCRIPT' ")
            append(">/dev/null 2>&1 </dev/null & ")
            append("else ")
            append("SKIP_BOOT_WAIT=1 setsid /system/bin/sh '$RUN_SCRIPT' ")
            append(">/dev/null 2>&1 </dev/null & ")
            append("fi")
        }
        val result = RootShell.exec(command)
        if (!result.success) {
            AppLog.logW("$TAG 启动 root 看护脚本失败：${result.output.trim()}")
        }
        return result.success
    }

    private val BOOT_SCRIPT_CONTENT = """
        #!/system/bin/sh
        # 由 MyCarDesk APP 安装：开机自动启动 MySuperServer root 看护进程。
        DIR=/data/adb/mycardesk
        if [ -x "${'$'}DIR/watchdog.sh" ]; then
            setsid /system/bin/sh "${'$'}DIR/watchdog.sh" >/dev/null 2>&1 &
        else
            [ -f "${'$'}DIR/run_superserver.sh" ] || exit 0
            setsid /system/bin/sh "${'$'}DIR/run_superserver.sh" >/dev/null 2>&1 &
        fi
    """.trimIndent() + "\n"
}
