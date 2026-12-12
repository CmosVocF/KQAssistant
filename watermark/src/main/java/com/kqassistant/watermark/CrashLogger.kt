package com.kqassistant.watermark

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 全局崩溃日志（B4a）：链式接管 Thread.setDefaultUncaughtExceptionHandler。
 *
 * 1) 先把完整堆栈写 getExternalFilesDir(null)/crash/crash_<时间戳>.txt（写不进去回落内部 filesDir/cacheDir）；
 * 2) 再弹对话框显示前 [MAX_CHARS] 字符（真机上用户可直接截图回传）；
 * 3) 最后交还原默认 handler 让系统正常杀进程。
 *
 * 崩溃可能发生在主线程（Looper 已停转）或后台线程（主 Looper 仍在跑），两种情况分别处理；
 * 日志器自身任何异常都被吞掉，绝不因记日志再崩一次或卡住退出。
 */
object CrashLogger {

    private const val TAG = "WmCrash"
    private const val MAX_CHARS = 1500
    private const val DIR_NAME = "crash"
    private const val KEEP_FILES = 15

    private val installed = AtomicBoolean(false)

    /** 重入护栏：日志器内部再崩不再重复弹窗 */
    @Volatile
    private var reporting = false

    private var appContext: Context? = null

    /** 弹窗优先用活着的 Activity（无 Activity token 的对话框在部分 ROM 上会 BadTokenException） */
    private var hostRef: WeakReference<Activity>? = null

    /** 在 onCreate 最前调用（幂等，多次调用只更新 Activity 引用） */
    fun install(context: Context) {
        (context as? Activity)?.let { hostRef = WeakReference(it) }
        if (!installed.compareAndSet(false, true)) return
        appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            handle(thread, error, previous)
        }
    }

    private fun handle(
        thread: Thread,
        error: Throwable,
        previous: Thread.UncaughtExceptionHandler?
    ) {
        if (!reporting) {
            reporting = true
            try {
                val stack = stackOf(thread, error)
                val file = writeLog(stack)
                try {
                    Log.e(TAG, "uncaught on ${thread.name}: $stack", error)
                } catch (t: Throwable) {
                    /* ignore */
                }
                showDialog(stack, file)
            } catch (t: Throwable) {
                /* 记日志/弹窗自身失败：直接走系统退出 */
            }
        }
        try {
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                Process.killProcess(Process.myPid())
            }
        } catch (t: Throwable) {
            try {
                Process.killProcess(Process.myPid())
            } catch (t2: Throwable) {
                /* ignore */
            }
        }
        System.exit(10)
    }

    private fun stackOf(thread: Thread, error: Throwable?): String {
        val sb = StringBuilder(4096)
        try {
            sb.append("time: ")
                .append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date()))
                .append('\n')
            sb.append("thread: ").append(thread.name).append('\n')
            sb.append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append("  android ").append(Build.VERSION.RELEASE)
                .append(" (api ").append(Build.VERSION.SDK_INT).append(")\n\n")
        } catch (t: Throwable) {
            /* ignore */
        }
        try {
            val sw = StringWriter()
            val pw = PrintWriter(sw)
            error?.printStackTrace(pw)
            pw.flush()
            sb.append(sw.toString())
            var cause = error?.cause
            var depth = 0
            while (cause != null && depth < 5) {
                sb.append("\n---- caused by ----\n")
                try {
                    val cw = StringWriter()
                    val cpw = PrintWriter(cw)
                    cause.printStackTrace(cpw)
                    cpw.flush()
                    sb.append(cw.toString())
                } catch (t: Throwable) {
                    /* ignore */
                }
                cause = cause.cause
                depth++
            }
        } catch (t: Throwable) {
            sb.append("<堆栈序列化失败: ").append(t.javaClass.name).append('>')
        }
        return sb.toString()
    }

    /** 写完整日志，返回落盘路径（全失败返回 null） */
    private fun writeLog(text: String): File? {
        val app = appContext ?: return null
        val name = "crash_" +
            SimpleDateFormat("yyyyMMdd_HHmmssSSS", Locale.CHINA).format(Date()) + ".txt"
        val dirs = ArrayList<File>(3)
        try {
            app.getExternalFilesDir(null)?.let { dirs.add(File(it, DIR_NAME)) }
        } catch (t: Throwable) {
            /* ignore */
        }
        dirs.add(File(app.filesDir, DIR_NAME))
        dirs.add(File(app.cacheDir, DIR_NAME))
        for (dir in dirs) {
            try {
                dir.mkdirs()
                val file = File(dir, name)
                FileOutputStream(file).use { it.write(text.toByteArray(Charsets.UTF_8)) }
                prune(dir)
                return file
            } catch (t: Throwable) {
                /* 换下一个目录 */
            }
        }
        return null
    }

    private fun prune(dir: File) {
        try {
            dir.listFiles()?.sortedByDescending { it.lastModified() }
                ?.drop(KEEP_FILES)?.forEach { it.delete() }
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    /** 弹窗并等用户点"确定"；失败静默（日志文件已落盘） */
    private fun showDialog(stack: String, file: File?) {
        // 弹窗末尾明写日志文件路径：用户可直接按路径回传（连拍/无崩溃时也不会吞掉）
        val logPath = file?.absolutePath ?: "内部日志目录"
        val preview = (if (stack.length <= MAX_CHARS) {
            stack
        } else {
            stack.take(MAX_CHARS) + "\n…（完整堆栈见文件）"
        }) + "\n\n日志已存：" + logPath
        val ctx = dialogContext() ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // 主线程崩溃：Looper.loop() 已返回，弹窗后重入 loop，点确定时 quit() 才会返回
            try {
                val dialog = buildDialog(ctx, preview, null)
                dialog.show()
                autoDismiss(dialog)
                Looper.loop()
            } catch (t: Throwable) {
                /* 部分 ROM 禁止重入 loop：放弃弹窗 */
            }
            return
        }
        // 后台线程崩溃：主 Looper 还活着，post 过去并等确认（最多 90s，避免永挂）
        val latch = CountDownLatch(1)
        try {
            Handler(Looper.getMainLooper()).post {
                try {
                    val dialog = buildDialog(ctx, preview, latch)
                    dialog.show()
                    autoDismiss(dialog)
                } catch (t: Throwable) {
                    latch.countDown()
                }
            }
        } catch (t: Throwable) {
            return
        }
        try {
            latch.await(90, TimeUnit.SECONDS)
        } catch (t: InterruptedException) {
            /* ignore */
        }
    }

    private fun buildDialog(
        ctx: Context,
        preview: String,
        latch: CountDownLatch?
    ): AlertDialog {
        val tv = TextView(ctx).apply {
            text = preview
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setTextSize(
                TypedValue.COMPLEX_UNIT_SP,
                10f
            )
            setPadding(
                dp(ctx, 12),
                dp(ctx, 10),
                dp(ctx, 12),
                dp(ctx, 10)
            )
        }
        val scroll = ScrollView(ctx).apply {
            addView(tv)
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                dp(ctx, 280)
            )
        }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.wm_crash_title)
            .setView(scroll)
            .setCancelable(false)
            .setPositiveButton(R.string.wm_ok) { d, _ -> d.dismiss() }
            .create()
        dialog.setOnDismissListener {
            try {
                if (latch != null) {
                    latch.countDown()
                } else {
                    Looper.myLooper()?.quit()
                }
            } catch (t: Throwable) {
                /* ignore */
            }
        }
        return dialog
    }

    private fun dialogContext(): Context? {
        hostRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { return it }
        val app = appContext ?: return null
        return try {
            ContextThemeWrapper(app, R.style.Theme_WatermarkCamera)
        } catch (t: Throwable) {
            app
        }
    }

    /** 用户不点确定也别把手机挂死：25s 后自动关闭（弹窗靠 loop 重入 / 主 Looper 分发，故用同一 Looper 定时） */
    private fun autoDismiss(dialog: AlertDialog) {
        try {
            val looper = Looper.myLooper() ?: Looper.getMainLooper()
            Handler(looper).postDelayed({
                try {
                    if (dialog.isShowing) dialog.dismiss()
                } catch (t: Throwable) {
                    /* ignore */
                }
            }, 25_000L)
        } catch (t: Throwable) {
            /* ignore */
        }
    }

    private fun dp(ctx: Context, value: Int): Int = (value * ctx.resources.displayMetrics.density + 0.5f).toInt()
}
