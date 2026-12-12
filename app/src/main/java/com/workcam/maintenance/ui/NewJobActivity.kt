package com.workcam.maintenance.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kqassistant.watermark.ui.LocationPickerActivity
import com.kqassistant.watermark.ui.LocationProvider
import com.workcam.maintenance.data.Job
import com.workcam.maintenance.data.JobStore
import com.workcam.maintenance.data.WorkCategory
import com.workcam.maintenance.data.WorkItemData
import com.kqassistant.databinding.ActivityNewJobBinding
import com.kqassistant.databinding.DialogCategoryPickerBinding
import com.kqassistant.databinding.ItemCategoryPickBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 新建/编辑作业实例。
 * 编辑模式：intent 带 EXTRA_EDIT_JOB_ID 时回填 作业人/区域/地点/备注，作业内容（类别）不可改
 * （改了类别 item 索引会失效），保存更新原 Job。
 * 时间简化：不再手选详细时间，planTime 只存创建当天日期（水印时间由相机自动取）。
 */
class NewJobActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_EDIT_JOB_ID = "edit_job_id"
    }

    private lateinit var b: ActivityNewJobBinding
    private var selected: WorkCategory? = null
    private var editJob: Job? = null
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA)
    private var planTime: String = ""

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (LocationProvider.hasPermission(this)) openLocationPicker()
        // 未授权：地点留空/手填
    }

    private val locationPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK) {
            val text = res.data?.getStringExtra(LocationPickerActivity.EXTRA_PICKED_LOCATION)
            if (!text.isNullOrBlank()) b.etLocation.setText(text)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityNewJobBinding.inflate(layoutInflater)
        setContentView(b.root)

        val editId = intent.getStringExtra(EXTRA_EDIT_JOB_ID)
        if (editId != null) {
            val job = JobStore.findById(this, editId)
            if (job == null) {
                Toast.makeText(this, "作业不存在", Toast.LENGTH_SHORT).show()
                finish(); return
            }
            editJob = job
            title = "编辑作业"
            // 类别不可改：只显示，不提供选择入口
            val cat = WorkItemData.getCategory(job.tableIndex)
            selected = cat
            b.tvCategory.text = if (cat != null) "${cat.equipment} · ${cat.workName}" else job.workName
            b.tvCategory.setTextColor(0xFF212121.toInt())
            b.tvCategory.isClickable = false
            // 回填
            b.etWorker.setText(job.worker)
            b.etWorkArea.setText(job.workArea)
            b.etDeviceNo.setText(job.deviceNo)
            b.etLocation.setText(job.location)
            b.etNote.setText(job.note)
            planTime = job.planTime
            b.etPlanTime.setText(planTime)
        } else {
            title = "新建作业"
            planTime = dateFmt.format(Date())   // 只存当天日期，无时间输入
            b.etPlanTime.setText(planTime)
            // 标签+下划线风格：点击横线（tvCategory）弹出带搜索的类别选择列表
            b.tvCategory.setOnClickListener { pickCategory() }
        }
        // 新建/编辑都用同一套地点选择：附近地点列表手动选，也可直接手输
        b.btnLocate.setOnClickListener {
            if (LocationProvider.hasPermission(this)) openLocationPicker()
            else permLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
        }
        b.btnSave.setOnClickListener { save() }
    }

    private fun openLocationPicker() {
        val i = Intent(this, LocationPickerActivity::class.java)
        i.putExtra(LocationPickerActivity.EXTRA_FOR_RESULT, true)
        locationPicker.launch(i)
    }

    private fun pickCategory() {
        if (!WorkItemData.hasData) {
            Toast.makeText(this, "数据未导入", Toast.LENGTH_SHORT).show()
            return
        }
        val db = DialogCategoryPickerBinding.inflate(layoutInflater)
        val all = WorkItemData.getCategories()
        val shown = ArrayList(all)
        val dialog = AlertDialog.Builder(this).setView(db.root).create()
        db.rvPick.layoutManager = LinearLayoutManager(this)
        db.rvPick.adapter = PickAdapter(shown) { c ->
            selected = c
            b.tvCategory.text = "${c.equipment} · ${c.workName}"
            b.tvCategory.setTextColor(0xFF212121.toInt())
            dialog.dismiss()
        }
        db.etFilter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim().orEmpty()
                shown.clear()
                shown.addAll(if (q.isEmpty()) all else all.filter {
                    it.equipment.contains(q, true) || it.workName.contains(q, true)
                })
                db.rvPick.adapter?.notifyDataSetChanged()
            }
        })
        dialog.show()
    }

    private fun save() {
        val worker = b.etWorker.text.toString().trim()
        if (worker.isEmpty()) {
            Toast.makeText(this, "请填写作业人", Toast.LENGTH_SHORT).show()
            return
        }
        val workArea = b.etWorkArea.text.toString().trim()
        if (workArea.isEmpty()) {
            Toast.makeText(this, "请填写作业区域（如：检修库/洗车库）", Toast.LENGTH_SHORT).show()
            return
        }
        val editing = editJob
        if (editing != null) {
            editing.worker = worker
            editing.workArea = workArea
            editing.deviceNo = b.etDeviceNo.text.toString().trim()
            editing.location = b.etLocation.text.toString().trim()
            editing.note = b.etNote.text.toString().trim()
            JobStore.save(this, editing)
            finish()
            return
        }
        val cat = selected
        if (cat == null) {
            Toast.makeText(this, "请选择作业内容", Toast.LENGTH_SHORT).show()
            return
        }
        val job = Job(
            id = JobStore.newId(),
            tableIndex = cat.tableIndex,
            workName = cat.workName,
            worker = worker,
            workArea = workArea,
            deviceNo = b.etDeviceNo.text.toString().trim(),
            location = b.etLocation.text.toString().trim(),
            planTime = planTime,
            note = b.etNote.text.toString().trim()
        )
        JobStore.save(this, job)
        startActivity(Intent(this, JobDetailActivity::class.java)
            .putExtra(JobDetailActivity.EXTRA_JOB_ID, job.id))
        finish()
    }
}

/** 类别搜索选择弹窗列表适配器 */
private class PickAdapter(
    private val items: List<com.workcam.maintenance.data.WorkCategory>,
    private val onClick: (com.workcam.maintenance.data.WorkCategory) -> Unit
) : RecyclerView.Adapter<PickAdapter.VH>() {

    inner class VH(val vb: ItemCategoryPickBinding) : RecyclerView.ViewHolder(vb.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        VH(ItemCategoryPickBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val c = items[position]
        holder.vb.tvEquip.text = c.equipment
        holder.vb.tvName.text = c.workName
        holder.itemView.setOnClickListener { onClick(c) }
    }
}
