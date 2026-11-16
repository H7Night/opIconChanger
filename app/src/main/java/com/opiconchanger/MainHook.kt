package com.opiconchanger

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.highcapable.yukihookapi.annotation.xposed.InjectYukiHookWithXposed
import com.highcapable.yukihookapi.hook.factory.configs
import com.highcapable.yukihookapi.hook.factory.encase
import com.highcapable.yukihookapi.hook.xposed.proxy.IYukiHookXposedInit
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.opiconchanger.model.IconAction
import com.opiconchanger.model.IconRequest
import com.opiconchanger.model.RequestAction
import com.opiconchanger.utils.IconPaths
import com.opiconchanger.utils.LogUtils
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.HashMap
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@InjectYukiHookWithXposed
object MainHook : IYukiHookXposedInit {

    const val LAUNCHER_PACKAGE = IconPaths.LAUNCHER_PACKAGE

    private val hookDiagFile = File(IconPaths.DIAG_FILE)

    // 串行处理请求：单个 worker 线程，避免并发重复处理同一请求文件
    private val requestExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    // 已处理请求的去重：path -> "mtime:length"。Launcher 会删除已处理文件，
    // 若删除失败则据指纹跳过重复处理；用户重新应用同一图标（新 mtime）会正常再处理。
    private val processedRequests: MutableMap<String, String> = HashMap()

    private fun timeStamp() = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

    private fun diag(msg: String) {
        Log.i("opIconChanger", msg)
        try { hookDiagFile.appendText("[${timeStamp()}] $msg\n") } catch (_: Exception) {}
    }

    override fun onInit() = configs {
        // 仅 debug 构建开启 YukiHookAPI 详细日志，避免生产环境特权进程日志泄漏
        isDebug = BuildConfig.DEBUG
        @Suppress("DEPRECATION")
        debugTag = "opIconChanger"
    }

    override fun onHook() = encase {
        // 双包名覆盖 OPPO/OnePlus 桌面
        loadApp(IconPaths.LAUNCHER_PACKAGE_ALT, IconPaths.LAUNCHER_PACKAGE) {
            val pid = android.os.Process.myPid()
            diag("onHook PID=$pid PROC=${appInfo.packageName}")

            // Hook Activity.onResume 检测请求文件（部分 Activity 生效）
            "android.app.Activity".toClass().resolve().apply {
                firstMethod { name = "onResume" }.hook {
                    after {
                        processPendingRequest(instance<Activity>())
                    }
                }
            }

            // Hook 桌面主 Activity onResume — 关键：Activity 基类的 onResume 钩子在该 ROM 上
            // 不会拦截桌面 Activity 重写后的 onResume，只有直接挂具体桌面 Activity 才可靠
            // （冷启动 / force-stop 重启 / 返回桌面均触发）
            for (launcherCls in listOf("com.android.launcher.Launcher", "com.android.launcher3.Launcher")) {
                try {
                    launcherCls.toClass().resolve()
                        .firstMethod { name = "onResume" }.hook {
                            after {
                                processPendingRequest(instance<Activity>())
                            }
                        }
                    diag("✅ $launcherCls.onResume Hook 注册成功")
                } catch (e: Exception) {
                    diag("⚠️ $launcherCls.onResume Hook 跳过: ${e.message}")
                }
            }

            // Hook MorphIconLoader.loadMorphUxIcon — 绕过 1×1 图标限制
            try {
                var hookCallCount = 0
                "com.oplus.uxicon.ui.morphicon.MorphIconLoader".toClass().resolve().apply {
                    firstMethod { name = "loadMorphUxIcon" }.hook {
                        after {
                            hookCallCount++
                            val cn = args[1] as? android.content.ComponentName
                            val pkg = cn?.packageName ?: "null"
                            // 每 50 次打印一次状态
                            if (hookCallCount % 50 == 1) {
                                diag("🔍 MorphIconLoader called #$hookCallCount result=${result != null} pkg=$pkg")
                            }
                            if (result != null) return@after
                            if (cn == null) return@after
                            val cfgFile = java.io.File(IconPaths.UX_ICON_DIR, "$pkg.cfg")
                            if (!cfgFile.exists()) return@after
                            try {
                                val props = java.util.Properties()
                                props.load(java.io.FileInputStream(cfgFile))
                                val iconPackPkg = props.getProperty("chosse_icon_pack_name") ?: return@after
                                val drawableName = props.getProperty("choose_drawable_res_name") ?: return@after
                                // 安全校验：拒绝非法包名/资源名，防止伪造 .cfg 加载任意资源
                                if (!IconRequest.isValidPackageName(iconPackPkg)) return@after
                                if (!IconRequest.isValidResourceName(drawableName)) return@after
                                val ctx = args[0] as? android.content.Context ?: return@after
                                val res = ctx.packageManager.getResourcesForApplication(iconPackPkg)
                                val id = res.getIdentifier(drawableName, "drawable", iconPackPkg)
                                if (id == 0) return@after
                                val d = res.getDrawable(id, null) ?: return@after
                                diag("🔧 MorphIconLoader 1×1 fallback: $pkg → $drawableName")
                                result = d
                            } catch (_: Exception) {}
                        }
                    }
                }
                diag("✅ MorphIconLoader Hook 注册成功")
            } catch (e: Exception) {
                diag("❌ MorphIconLoader Hook 失败: ${e.message}")
            }
            diag("✅ Hook 注册成功")
        }
    }

    /**
     * 处理挂起请求。安全要点：
     * 1. 只信任本模块自己写出的请求文件（校验属主 UID == com.opiconchanger UID）；
     * 2. 请求文件内容不得超过上限，防止伪造超大文件拖垮 Launcher 进程；
     * 3. 处理串行化 + 去重，避免重复执行 saveEditDrawableToDir / 广播刷新。
     */
    private fun processPendingRequest(context: Context) {
        val file = locateOwnRequestFile(context) ?: return
        if (file.length() > IconRequest.MAX_REQUEST_BYTES) {
            diag("⚠️ 请求文件超限(${file.length()}B)，忽略并删除")
            file.delete()
            return
        }

        requestExecutor.execute {
            try {
                val json = file.readText()
                val key = "${file.lastModified()}:${file.length()}"
                synchronized(processedRequests) {
                    if (processedRequests[file.path] == key) return@execute
                    processedRequests[file.path] = key
                }
                diag("🎯 处理请求文件: ${file.path} (${file.length()}B)")

                val req = IconRequest.fromJson(json)
                    ?: run { diag("  ❌ JSON 解析/校验失败"); file.delete(); return@execute }

                diag("  批量请求: action=${req.action} items=${req.items.size}")

                var ok = 0
                var skip = 0
                val touched = ArrayList<String>()
                when (req.action) {
                    RequestAction.APPLY -> req.items.forEach { item ->
                        if (applyOne(context, item)) { ok++; touched.add(item.targetPkg) } else skip++
                    }
                    RequestAction.RESTORE -> req.items.forEach { item ->
                        if (restoreOne(context, item.targetPkg)) { ok++; touched.add(item.targetPkg) } else skip++
                    }
                }
                diag("  批量处理完成: 成功=$ok 跳过=$skip")
                if (touched.isNotEmpty()) triggerIconRefresh(context, touched)
            } catch (e: Exception) {
                diag("  ❌ 异常: ${e.javaClass.simpleName}: ${e.message}")
                Log.e("opIconChanger", "processPendingRequest 异常", e)
            } finally {
                file.delete()
                processPendingRequest(context)
            }
        }
    }

    private fun applyOne(context: Context, item: IconAction): Boolean {
        return try {
            val pm = context.packageManager
            if (!isPackageInstalled(pm, item.iconPackPkg!!)) {
                diag("  ❌ iconPack 未安装: ${item.iconPackPkg}")
                return false
            }
            if (!isPackageInstalled(pm, item.targetPkg)) {
                diag("  ❌ target 未安装: ${item.targetPkg}")
                return false
            }
            val iconRes = pm.getResourcesForApplication(item.iconPackPkg)
            val resId = iconRes.getIdentifier(item.drawableResName, "drawable", item.iconPackPkg)
            if (resId == 0) { diag("  ❌ drawable 不存在: ${item.drawableResName}"); return false }
            val drawable = iconRes.getDrawable(resId, null)
                ?: run { diag("  ❌ getDrawable=null"); return false }
            val clazz = findUxFileUtilsClass(context) ?: run {
                diag("  ❌ UxFileUtils 类未找到"); return false
            }
            val method = clazz.getMethod(
                "saveEditDrawableToDir",
                android.graphics.drawable.Drawable::class.java,
                String::class.java, String::class.java, String::class.java
            )
            val success = method.invoke(
                null, drawable, item.targetPkg, item.iconPackPkg, item.drawableResName
            ) as? Boolean ?: false
            if (success) diag("  ✅ apply: ${item.targetPkg} → ${item.drawableResName}")
            else diag("  ❌ saveEditDrawableToDir 返回 false: ${item.targetPkg}")
            success
        } catch (e: Exception) {
            diag("  ❌ apply 异常 [${item.targetPkg}]: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun restoreOne(context: Context, pkg: String): Boolean {
        try {
            val clazz = findUxFileUtilsClass(context)
            if (clazz != null) {
                val m = clazz.getMethod("deleteEditDrawable", String::class.java)
                val r = m.invoke(null, pkg) as? Boolean ?: false
                if (r) { diag("  ✅ restore(反射): $pkg"); return true }
            }
        } catch (e: Exception) {
            diag("  ⚠️ restore 反射失败 [$pkg]: ${e.message}，回退直接删除")
        }
        val cfg = File(IconPaths.UX_ICON_DIR, "$pkg.cfg")
        val png = File(IconPaths.UX_ICON_DIR, "$pkg.png")
        val cfgOk = if (cfg.exists()) cfg.delete() else true
        val pngOk = if (png.exists()) png.delete() else true
        val success = cfgOk && pngOk
        diag(if (success) "  ✅ restore(直接删除): $pkg" else "  ❌ restore 失败: $pkg")
        return success
    }

    private fun findUxFileUtilsClass(context: Context): Class<*>? {
        val name = "com.oplus.uxicon.ui.util.UxFileUtils"
        for (cl in listOfNotNull(
            context.classLoader, Activity::class.java.classLoader,
            ClassLoader.getSystemClassLoader()
        ).distinct()) {
            try { return cl.loadClass(name) } catch (_: Exception) {}
        }
        return null
    }

    /**
     * 只返回由本模块（com.opiconchanger）写出的请求文件，伪造文件一律忽略。
     * 首选 UX 目录请求文件（App 直接写入，属主 = App UID，须校验属主）；
     * 兜底 /data/local/tmp（仅 root/shell 可写，普通应用无法伪造，免属主校验但内容仍须通过 fromJson）。
     */
    private fun locateOwnRequestFile(context: Context): File? {
        val appUid = getAppUid(context)
        val primary = File(IconPaths.REQUEST_FILE)
        if (primary.exists()) {
            val uid = primary.ownerUid()
            if (appUid != null && uid == appUid) return primary
            diag("⚠️ 忽略伪造请求: ${primary.path} (uid=$uid, expect=$appUid)")
            primary.delete()
            return null
        }
        File(IconPaths.UX_ICON_DIR).listFiles()
            ?.asSequence()
            ?.filter { it.isFile && it.name.startsWith(IconPaths.REQUEST_QUEUE_PREFIX) && it.name.endsWith(".json") }
            ?.sortedBy { it.name }
            ?.firstOrNull { appUid != null && it.ownerUid() == appUid }
            ?.let { return it }
        val fallback = File(IconPaths.REQUEST_FILE_ROOT)
        if (fallback.exists()) return fallback
        return null
    }

    private fun getAppUid(context: Context): Int? = try {
        context.packageManager.getApplicationInfo(IconPaths.APP_PACKAGE, 0).uid
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun File.ownerUid(): Int? = try {
        android.system.Os.stat(this.absolutePath).st_uid
    } catch (_: Exception) { null }

    private fun isPackageInstalled(pm: PackageManager, pkg: String): Boolean = try {
        pm.getPackageInfo(pkg, 0); true
    } catch (_: PackageManager.NameNotFoundException) { false }

    private fun triggerIconRefresh(context: Context, pkgs: List<String>) {
        val action = "com.oplus.uxdesign.action.ICON_UPDATED"
        val extra = "android.intent.extra.PACKAGES"
        try {
            val appStateCls = context.classLoader.loadClass("com.android.launcher3.LauncherAppState")
            val appState = appStateCls.getMethod("getInstance", Context::class.java)
                .invoke(null, context)
                ?: run { diag("  ⚠️ LauncherAppState 为空，跳过刷新"); return }
            val model = appStateCls.getMethod("getModel").invoke(appState)
                ?: run { diag("  ⚠️ model 为空，跳过刷新"); return }
            val intent = android.content.Intent(action)
            intent.putStringArrayListExtra(extra, ArrayList(pkgs))
            model.javaClass.getMethod("onBroadcastIntent", android.content.Intent::class.java)
                .invoke(model, intent)
            diag("  ✅ 已触发桌面刷新 (onBroadcastIntent): ${pkgs.size} 个")
        } catch (e: Exception) {
            diag("  ❌ 反射刷新失败: ${e.message}")
            try {
                val intent = android.content.Intent(action)
                intent.putStringArrayListExtra(extra, ArrayList(pkgs))
                context.sendBroadcast(intent)
                diag("  ✅ 已发送 ICON_UPDATED 广播兜底: ${pkgs.size} 个")
            } catch (e2: Exception) {
                diag("  ❌ 广播兜底失败: ${e2.message}")
            }
        }
    }
}
