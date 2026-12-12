package com.workcam.maintenance.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kqassistant.R
import com.workcam.maintenance.data.Job
import com.workcam.maintenance.data.JobStore
import com.workcam.maintenance.data.WorkItemData
import com.kqassistant.databinding.ActivityWorkcamMainBinding
import com.kqassistant.databinding.ItemJobBinding

/** 作业实例列表主页 */
class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityWorkcamMainBinding
    private var jobs: List<Job> = emptyList()
    private lateinit var adapter: RecyclerView.Adapter<*>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityWorkcamMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        adapter = JobAdapter(
            onClick = { job ->
                startActivity(Intent(this, JobDetailActivity::class.java)
                    .putExtra(JobDetailActivity.EXTRA_JOB_ID, job.id))
            },
            onLongClick = { job -> showJobMenu(job) }
        )
        b.rvJobs.layoutManager = LinearLayoutManager(this)
        b.rvJobs.adapter = adapter

        b.btnNewJob.setOnClickListener {
            startActivity(Intent(this, NewJobActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        WorkItemData.load(this) { refresh() } // 预热类别数据后刷新（进度列需要类别）
        refresh()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, R.string.menu_category_library)
        menu.add(0, 2, 1, "清理无用数据")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == 1) {
            startActivity(Intent(this, CategoryLibraryActivity::class.java))
            return true
        }
        if (item.itemId == 2) {
            confirmSweep()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    /** 手动"清理无用数据"：只清已删作业残留的归档目录 + 旧的导出中转件，
     *  不碰现存作业的照片、不碰系统相册（Pictures/WatermarkCamera） */
    private fun confirmSweep() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("清理无用数据")
            .setMessage("清理以下内容：\n" +
                "· 已删除作业残留的照片归档目录\n" +
                "· 旧的导出中转文件（同表只留最新一份）\n" +
                "· 30 分钟前的相机缓存\n\n" +
                "不会影响：现存作业的照片、系统相册 Pictures/WatermarkCamera 里的备份。")
            .setPositiveButton("清理") { _, _ ->
                android.widget.Toast.makeText(this, "正在清理…", android.widget.Toast.LENGTH_SHORT).show()
                Thread {
                    val freed = JobStore.sweepOrphans(this)
                    runOnUiThread {
                        val msg = if (freed <= 0) "没有需要清理的数据"
                        else if (freed < 1024 * 1024) "已清理，回收 ${freed / 1024} KB"
                        else String.format(java.util.Locale.CHINA, "已清理，回收 %.1f MB", freed / 1048576.0)
                        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 长按：编辑 / 删除 */
    private fun showJobMenu(job: Job) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(job.workName)
            .setItems(arrayOf("编辑", "删除")) { _, which ->
                if (which == 0) {
                    startActivity(Intent(this, NewJobActivity::class.java)
                        .putExtra(NewJobActivity.EXTRA_EDIT_JOB_ID, job.id))
                } else {
                    confirmDelete(job)
                }
            }
            .show()
    }

    private fun confirmDelete(job: Job) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("删除作业")
            .setMessage(job.workName + "\n该作业的全部照片也将被删除")
            .setPositiveButton("删除") { _, _ ->
                // 连带删除：照片文件 + archives 归档目录 + JSON（JobStore 内部逐项 try/catch）
                JobStore.deleteJobData(this, job, jobs.filter { it.id != job.id })
                refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refresh() {
        jobs = JobStore.loadAll(this)
        b.tvEmpty.visibility = if (jobs.isEmpty()) View.VISIBLE else View.GONE
        b.tvEmpty.text = if (WorkItemData.isLoaded && !WorkItemData.hasData)
            getString(R.string.no_data) else "暂无作业，点击下方新建"
        (adapter as JobAdapter).submit(jobs)
    }

    private class JobAdapter(
        val onClick: (Job) -> Unit,
        val onLongClick: (Job) -> Unit
    ) : RecyclerView.Adapter<JobAdapter.VH>() {

        private var items: List<Job> = emptyList()

        fun submit(list: List<Job>) {
            items = list
            notifyDataSetChanged()
        }

        class VH(val vb: ItemJobBinding) : RecyclerView.ViewHolder(vb.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemJobBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val job = items[position]
            holder.vb.tvWorkName.text = job.workName
            holder.vb.tvInfo.text = "作业人：${job.worker}    区域：${job.workArea}    地点：${job.location}\n日期：${job.planTime}"
            val cat = WorkItemData.getCategory(job.tableIndex)
            val total = cat?.let { job.totalSlots(it) } ?: 0
            val done = job.doneSlots()
            holder.vb.tvProgress.text = if (total > 0) "拍照进度 $done/$total" else "拍照进度 $done 张"
            holder.itemView.setOnClickListener { onClick(job) }
            holder.itemView.setOnLongClickListener { onLongClick(job); true }
        }
    }
}
