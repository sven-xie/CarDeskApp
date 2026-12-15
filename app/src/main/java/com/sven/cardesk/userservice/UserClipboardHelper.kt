package com.sven.cardesk.userservice

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.IBinder
import android.os.Process

/**
 * MySuperServer（shell / root 进程）内的系统剪贴板读写。
 *
 * <p>把剪贴板相关的隐藏 API 调用集中在这里，[MyUserService] 只负责转发。
 * 这里有三个容易踩的坑：</p>
 *
 * <ol>
 *   <li><b>不能用 ClipboardManager 直接写。</b>UserService 的 Context 由
 *       `ActivityThread.systemMain()` 派生，`getOpPackageName()` 是 "android"，
 *       而进程 uid 是 shell(2000) / root(0)。`ClipboardService` 会做
 *       `AppOpsManager.checkPackage(uid, "android")`，非 root 下直接抛
 *       `Package android does not belong to 2000`。</li>
 *   <li><b>必须显式传 callingPackage。</b>绕过 ClipboardManager，直接调用隐藏的
 *       `IClipboard`，`callingPackage` 固定为 `com.android.shell`。不同 Android
 *       版本的 AIDL 参数个数不同，这里按参数类型自动适配。</li>
 *   <li><b>root 下不能读回。</b>`getPrimaryClip("com.android.shell")` 在
 *       uid=0 时会走 `ClipboardService.addActiveOwnerLocked` 的包名归属校验，
 *       抛 `Calling uid 0 does not own package com.android.shell` 后系统会
 *       <b>主动清空剪贴板</b>，导致后续 `input keyevent 279` 粘贴为空。
 *       因此只有 shell uid 才做读回校验。</li>
 * </ol>
 */
object UserClipboardHelper {

    private const val TAG = "xie"

    /** 调用 IClipboard 时使用的包名（shell 进程 uid=2000 拥有该包）。 */
    private const val SHELL_PACKAGE = "com.android.shell"

    /** 独立 SuperServer APP 包名：该进程 uid 拥有自己的包名。 */
    private const val SUPERSERVER_PACKAGE = "com.sven.cardesk.superserver"

    /** com.android.shell 的 uid。只有该 uid 才能安全读回剪贴板。 */
    private const val SHELL_UID = 2000

    /** 剪贴板默认设备 id（虚拟屏不是 VirtualDevice，使用默认剪贴板）。 */
    private const val DEVICE_ID_DEFAULT = 0

    /** 缓存的 IClipboard 代理；服务进程常驻，只反射一次。 */
    @Volatile
    private var clipboardProxy: Any? = null

    /**
     * 写入系统剪贴板。
     *
     * @param context 服务进程的 Context（仅用于 ClipboardManager 兜底路径，可为 null）
     * @param text 要写入的文本
     * @param userId 目标 APP 所在 user（多用户设备上 shell 进程默认在 user 0）
     * @return true 表示至少有一条写入路径成功
     */
    fun write(context: Context?, text: String, userId: Int): Boolean {
        val targetUserId = userId.coerceAtLeast(0)
        val uid = Process.myUid()
        val callingPackage = resolveCallingPackage(context)
        val binderWritten = writeViaBinder(text, targetUserId, callingPackage)

        if (uid == SHELL_UID) {
            // shell 进程读回是安全的：callingPackage 与 uid 一致，
            // ClipboardService.addActiveOwnerLocked 的包名校验能通过。
            val readBack = if (binderWritten) readViaBinder(targetUserId, callingPackage) else null
            val match = readBack == text
            UserMyLogUtils.logI(
                TAG,
                "UserClipboardHelper write uid=$uid userId=$targetUserId " +
                        "length=${text.length} binderWritten=$binderWritten " +
                        "readBack=${readBack?.length ?: -1} match=$match"
            )
            if (binderWritten && match) return true
            // 读回不可用（部分 ROM 不允许 shell 读取）或内容不符时，再用
            // ClipboardManager 补写一次。两者写的是同一份内容，成功一次即可。
            val contextWritten = writeViaContext(context, text)
            return contextWritten || (binderWritten && readBack == null)
        }

        // root / 其它 uid：绝对不能调用 getPrimaryClip("com.android.shell")，
        // 否则系统会清空剪贴板（详见类注释）。只写不读。
        val contextWritten = writeViaContext(context, text)
        UserMyLogUtils.logI(
            TAG,
            "UserClipboardHelper write uid=$uid userId=$targetUserId " +
                    "length=${text.length} binderWritten=$binderWritten " +
                    "contextWritten=$contextWritten (skip read-back for non-shell uid)"
        )
        return binderWritten || contextWritten
    }

    /** 通过 Context 的 ClipboardManager 写剪贴板（兼容个别 ROM 的兜底路径）。 */
    private fun writeViaContext(context: Context?, text: String): Boolean {
        if (context == null) {
            UserMyLogUtils.logI(TAG, "UserClipboardHelper write context=null, skip")
            return false
        }
        return try {
            val manager = context.getSystemService(ClipboardManager::class.java)
                ?: return false
            manager.setPrimaryClip(ClipData.newPlainText(null, text))
            UserMyLogUtils.logI(
                TAG,
                "UserClipboardHelper write via ClipboardManager uid=${Process.myUid()} " +
                        "length=${text.length}"
            )
            true
        } catch (throwable: Throwable) {
            UserMyLogUtils.logI(
                TAG,
                "UserClipboardHelper write ClipboardManager error: ${throwable.message}"
            )
            false
        }
    }

    /**
     * 直接调用 `IClipboard.setPrimaryClip`。
     *
     * <p>不同 Android 版本的 AIDL 参数个数不同（实测同一款车机的 Android 12 与
     * Android 16 也不一致），因此按参数类型组装参数、逐个重载尝试：</p>
     * <pre>
     *   (ClipData, pkg)
     *   (ClipData, pkg, userId)
     *   (ClipData, pkg, attributionTag, userId)
     *   (ClipData, pkg, attributionTag, userId, deviceId)
     * </pre>
     */
    private fun writeViaBinder(text: String, userId: Int, callingPackage: String): Boolean {
        val service = clipboardProxy() ?: return false
        val clip = ClipData.newPlainText(null, text)
        for (method in service.javaClass.methods) {
            if (method.name != "setPrimaryClip") continue
            val args = buildArgs(method.parameterTypes, clip, userId, callingPackage) ?: continue
            val result = runCatching { method.invoke(service, *args) }
            val error = result.exceptionOrNull()
            if (error == null) {
                UserMyLogUtils.logI(
                    TAG,
                    "UserClipboardHelper writeViaBinder ok params=${method.parameterCount}"
                )
                return true
            }
            UserMyLogUtils.logI(
                TAG,
                "UserClipboardHelper writeViaBinder failed params=${method.parameterCount} " +
                        "error=${(error.cause ?: error).message}"
            )
        }
        return false
    }

    /** 通过 IClipboard 读回剪贴板文本（调用方必须先确认是 shell uid）。 */
    private fun readViaBinder(userId: Int, callingPackage: String): String? {
        val service = clipboardProxy() ?: return null
        for (method in service.javaClass.methods) {
            if (method.name != "getPrimaryClip") continue
            val args = buildArgs(method.parameterTypes, null, userId, callingPackage) ?: continue
            val result = runCatching { method.invoke(service, *args) }
            val error = result.exceptionOrNull()
            if (error != null) {
                UserMyLogUtils.logI(
                    TAG,
                    "UserClipboardHelper readViaBinder failed params=${method.parameterCount} " +
                            "error=${(error.cause ?: error).message}"
                )
                continue
            }
            val clip = result.getOrNull() as? ClipData ?: continue
            return clip.getItemAt(0)?.text?.toString()
        }
        UserMyLogUtils.logI(TAG, "UserClipboardHelper readViaBinder unavailable")
        return null
    }

    /** 反射获取常驻的 IClipboard 代理（按本机 framework 的 AIDL 版本）。 */
    private fun clipboardProxy(): Any? {
        clipboardProxy?.let { return it }
        val proxy = runCatching {
            val binder = Class.forName("android.os.ServiceManager")
                .getDeclaredMethod("getService", String::class.java)
                .invoke(null, "clipboard") as? IBinder ?: return@runCatching null
            Class.forName("android.content.IClipboard\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        }.onFailure {
            UserMyLogUtils.logI(TAG, "UserClipboardHelper clipboardProxy failed: ${it.message}")
        }.getOrNull()
        if (proxy != null) clipboardProxy = proxy
        return proxy
    }

    /**
     * 按 AIDL 参数类型组装 IClipboard 调用参数：
     * 第一个 String = callingPackage，第二个 String = attributionTag，
     * 第一个 int = userId，第二个 int = deviceId。
     */
    /**
     * 独立 SuperServer APP 进程使用自己的包名调用 IClipboard（系统按 uid 校验
     * 包名归属）；app_process shell/root 模式继续使用 com.android.shell。
     */
    private fun resolveCallingPackage(context: Context?): String {
        val pkg = context?.packageName
        return if (pkg == SUPERSERVER_PACKAGE) pkg else SHELL_PACKAGE
    }

    private fun buildArgs(
        types: Array<Class<*>>,
        clip: ClipData?,
        userId: Int,
        callingPackage: String
    ): Array<Any?>? {
        val args = arrayOfNulls<Any?>(types.size)
        var stringIndex = 0
        var intIndex = 0
        for (index in types.indices) {
            when (types[index]) {
                ClipData::class.java -> {
                    if (clip == null) return null
                    args[index] = clip
                }

                String::class.java -> {
                    args[index] = if (stringIndex++ == 0) callingPackage else null
                }

                Int::class.javaPrimitiveType -> {
                    args[index] = if (intIndex++ == 0) userId else DEVICE_ID_DEFAULT
                }

                else -> return null
            }
        }
        return args
    }
}
