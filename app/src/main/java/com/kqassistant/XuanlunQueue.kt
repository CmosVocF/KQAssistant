package com.kqassistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 镟轮识别队列：原生单线程 FIFO，持久化到 SharedPreferences。
 * 网页只提交任务/读取 snapshot，不再自己维护队列，因此切换页面、刷新、退出再回来都不会丢任务。
 */
object XuanlunQueue {

    private const val PREFS = "xuanlun_queue"
    private const val KEY_TASKS = "tasks"
    private const val KEY_PAUSED = "paused"
    private const val KEY_PAUSED_MSG = "paused_msg"
    private const val MAX_TASK_MS = 210_000L

    private data class Task(
        val jobId: String,
        val section: String,
        val axle: String,
        val path: String,
        var status: String = "queued",
        var error: String = "",
        var data: String = "",
        var model: String = "",
        var startedAt: Long = 0L
    )

    private lateinit var app: Context
    private var ready = false
    private var processor: ((String) -> JSONObject)? = null
    private var onUpdate: ((String) -> Unit)? = null
    private val lock = Any()
    private val tasks = ArrayList<Task>()
    private var paused = false
    private var pausedMsg = ""
    private var running: Task? = null
    private val exec = Executors.newSingleThreadExecutor()
    private val watchdog: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "xuanlun-queue-watchdog").apply { isDaemon = true }
    }

    fun init(context: Context, processor: (String) -> JSONObject, onUpdate: (String) -> Unit) {
        synchronized(lock) {
            app = context.applicationContext
            this.processor = processor
            this.onUpdate = onUpdate
            if (ready) {
                notifyLocked()
                startNextLocked()
                return
            }
            ready = true
            loadLocked()
            // 上次进程被杀时正在跑的任务：标记失败，避免重复调用
            var changed = false
            for (t in tasks) {
                if (t.status == "pending") {
                    t.status = "fail"
                    t.error = "应用重启导致识别中断，请重试"
                    changed = true
                }
            }
            running = null
            if (changed) saveLocked()
            // 看门狗每 5 秒检查一次：HTTP 上行卡死时也不能永远 pending
            watchdog.scheduleWithFixedDelay({ checkTimeout() }, 5, 5, TimeUnit.SECONDS)
            notifyLocked()
            startNextLocked()
        }
    }

    fun enqueue(context: Context, requestJson: String) {
        if (!ready) {
            synchronized(lock) {
                if (!ready) {
                    app = context.applicationContext
                    ready = true
                    loadLocked()
                }
            }
        }
        synchronized(lock) {
            val req = try { JSONObject(requestJson) } catch (e: Exception) { return }
            val jobId = req.optString("jobId")
            val section = req.optString("section")
            val axle = req.optString("axle")
            val path = req.optString("imagePath")
            if (jobId.isEmpty() || section.isEmpty() || axle.isEmpty() || path.isEmpty()) return
            if (running?.let { it.jobId == jobId && it.section == section && it.axle == axle } == true) return
            // 同一轴重复上传：替换旧任务（旧的成功/失败结果不再沿用）
            val existing = tasks.firstOrNull { it.jobId == jobId && it.section == section && it.axle == axle }
            if (existing != null) {
                if (existing.status == "pending") return // 正在识别，忽略重复提交
                tasks.remove(existing)
            }
            tasks.add(0, Task(jobId, section, axle, path))
            saveLocked()
            notifyLocked()
            startNextLocked()
        }
    }

    fun snapshot(): String = synchronized(lock) { snapshotLocked().toString() }

    fun resume() = synchronized(lock) {
        paused = false
        pausedMsg = ""
        saveLocked()
        notifyLocked()
        startNextLocked()
    }

    fun retry(jobId: String, section: String, axle: String) = synchronized(lock) {
        val t = tasks.firstOrNull { it.jobId == jobId && it.section == section && it.axle == axle } ?: return
        t.status = "queued"
        t.error = ""
        t.data = ""
        t.model = ""
        tasks.remove(t)
        tasks.add(0, t)
        paused = false
        pausedMsg = ""
        saveLocked()
        notifyLocked()
        startNextLocked()
    }

    fun removeJob(jobId: String) = synchronized(lock) {
        tasks.removeAll { it.jobId == jobId }
        saveLocked()
        notifyLocked()
    }

    private fun startNextLocked() {
        if (paused || running != null) return
        val t = tasks.firstOrNull { it.status == "queued" } ?: return
        running = t
        t.status = "pending"
        t.error = ""
        t.startedAt = System.currentTimeMillis()
        saveLocked()
        notifyLocked()
        val req = JSONObject()
            .put("jobId", t.jobId).put("section", t.section)
            .put("axle", t.axle).put("imagePath", t.path).toString()
        exec.execute {
            // 任务之间留一点间隔，降低服务商瞬时限流/空响应的概率
            try { Thread.sleep(500) } catch (e: InterruptedException) { }
            val res = try {
                processor?.invoke(req) ?: JSONObject().put("ok", false).put("error", "识别器未初始化")
            } catch (t2: Throwable) {
                JSONObject().put("ok", false).put("error", "识别异常：" + (t2.message ?: t2.javaClass.simpleName))
            }
            synchronized(lock) { finishLocked(t, res) }
        }
    }

    private fun finishLocked(t: Task, res: JSONObject) {
        // 看门狗已判定超时/任务已被替换：迟到结果直接丢弃，不能覆盖新状态
        if (running !== t) return
        // 任务可能已被删除（删除作业），直接丢弃结果
        if (!tasks.contains(t)) {
            running = null
            t.startedAt = 0L
            saveLocked()
            notifyLocked()
            startNextLocked()
            return
        }
        if (res.optBoolean("ok")) {
            t.status = "ok"
            t.error = ""
            t.data = res.opt("data")?.toString() ?: "{}"
            t.model = res.optString("model")
        } else {
            t.status = "fail"
            t.error = res.optString("error", "识别失败")
            t.data = ""
            t.model = ""
            paused = true
            pausedMsg = t.error
        }
        t.startedAt = 0L
        running = null
        saveLocked()
        notifyLocked()
        if (!paused) startNextLocked()
    }

    /** 任务级兜底：即使 HTTP 写/读永远不返回，也不能让整个队列一直卡在“识别中”。 */
    private fun checkTimeout() {
        synchronized(lock) {
            val t = running ?: return
            if (t.startedAt <= 0L) return
            val elapsed = System.currentTimeMillis() - t.startedAt
            if (elapsed <= MAX_TASK_MS) return
            t.status = "fail"
            t.error = "识别超时（" + (elapsed / 1000) + " 秒无结果，可能是图片上传或模型响应卡住），请检查网络后重试"
            t.data = ""
            t.model = ""
            t.startedAt = 0L
            running = null
            paused = true
            pausedMsg = t.error
            saveLocked()
            notifyLocked()
        }
    }

    private fun snapshotLocked(): JSONObject {
        val arr = JSONArray()
        for (t in tasks) {
            val o = JSONObject()
                .put("jobId", t.jobId).put("section", t.section).put("axle", t.axle)
                .put("status", t.status).put("error", t.error).put("model", t.model)
            if (t.data.isNotEmpty()) {
                try { o.put("data", JSONObject(t.data)) } catch (e: Exception) { /* ignore */ }
            }
            arr.put(o)
        }
        return JSONObject().put("ok", true)
            .put("paused", paused).put("pausedMsg", pausedMsg).put("tasks", arr)
    }

    private fun notifyLocked() {
        val cb = onUpdate ?: return
        val s = snapshotLocked().toString()
        cb(s)
    }

    private fun prefs() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun loadLocked() {
        tasks.clear()
        val p = prefs()
        paused = p.getBoolean(KEY_PAUSED, false)
        pausedMsg = p.getString(KEY_PAUSED_MSG, "") ?: ""
        try {
            val arr = JSONArray(p.getString(KEY_TASKS, "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                tasks.add(Task(
                    o.optString("jobId"), o.optString("section"), o.optString("axle"), o.optString("path"),
                    o.optString("status", "queued"), o.optString("error"), o.optString("data"), o.optString("model")
                ))
            }
        } catch (e: Exception) { /* ignore */ }
    }

    private fun saveLocked() {
        val arr = JSONArray()
        for (t in tasks) {
            arr.put(JSONObject()
                .put("jobId", t.jobId).put("section", t.section).put("axle", t.axle)
                .put("path", t.path).put("status", t.status).put("error", t.error)
                .put("data", t.data).put("model", t.model))
        }
        prefs().edit().putString(KEY_TASKS, arr.toString())
            .putBoolean(KEY_PAUSED, paused).putString(KEY_PAUSED_MSG, pausedMsg).apply()
    }
}
