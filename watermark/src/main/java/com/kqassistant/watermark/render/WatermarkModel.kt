package com.kqassistant.watermark.render

/**
 * 水印数据模型（DESIGN.md 5.1 契约，签名不得擅改）。
 * 工程记录模板用 title/workArea/workContent/location/remark；
 * 经典时间地点模板用 location（定位文本）+ captureTime + showWeek。
 */
data class WatermarkModel(
    val templateId: String,
    val title: String,
    val workArea: String,
    val workContent: String,
    val location: String,
    val remark: String,
    val showWeek: Boolean = true,
    val captureTime: Long = System.currentTimeMillis(),
    /** B3 追加（放末尾带默认值，保持既有调用兼容）：true=24小时制 HH:mm，false=12小时制 h:mm a */
    val show24h: Boolean = true,
    /**
     * B8a 追加（放末尾带默认值，保持既有调用兼容）：动态字段表。
     * **数组顺序即渲染顺序（自上而下）**；只渲染 enabled 的字段。
     * 为空时渲染器回退老版式（工程记录固定 4 行 workArea/workContent/location/remark；
     * 经典模板 time/date/week/location 全开），保证老调用方（只给 Intent extras）行为不变。
     */
    val fields: List<WatermarkField> = emptyList(),
    /**
     * B16 追加（放末尾带默认值，保持既有调用兼容）：「作业项目」行的值（如"钢丝绳"）。
     * 与 workContent（「作业内容」，如"起重机月检"）分列两行，只用于工程记录模板。
     */
    val itemName: String = "",
    /**
     * 追加（放末尾带默认值，保持既有调用兼容）：「设备编号」（宿主 app 传入）。
     * 空串时 buildFields 不生成该行、水印里完全不出现，只用于工程记录模板。
     */
    val deviceNo: String = ""
)

/**
 * B8a：水印单个可开关字段。
 * @param key 约定见 [WatermarkFieldKeys]
 * @param label 行标签（工程记录左列文字，如"施工区域"）
 * @param value 行值（渲染用文本）
 * @param enabled false 时该行/该元素整体不画，面板高度随之收缩
 */
data class WatermarkField(
    val key: String,
    val label: String,
    val value: String,
    val enabled: Boolean
)

/** B8a 字段 key 约定 + 默认字段表（顺序即渲染顺序，自上而下）。 */
object WatermarkFieldKeys {
    const val TIME = "time"
    const val WORK_AREA = "workArea"
    const val WORK_CONTENT = "workContent"
    /** 追加：「设备编号」（紧跟在「作业内容」下面；值为空时整行不渲染，宿主 app 传入） */
    const val DEVICE_NO = "device_no"
    /** B16 追加：「作业项目」（紧跟在「作业内容」下面，如"起重机月检" / "钢丝绳" 分两行） */
    const val ITEM_NAME = "itemName"
    const val PERSON = "person"
    const val LOCATION = "location"
    const val REMARK = "remark"
    const val DATE = "date"
    const val WEEK = "week"
    /** B9 追加：蓝头标题（值=标题文字，enabled=是否画标题） */
    const val TITLE = "title"
    /** B9 追加：蓝头左侧图标（enabled=true 画菱形，false 不画；值仅用于编辑页展示"菱形/无"） */
    const val ICON = "icon"

    /** 工程记录默认 10 字段：标题/图标(蓝头) + 时间(蓝头行)/作业区域/作业内容/设备编号/作业项目/作业人/地点/备注 */
    val PROJECT = arrayOf(TITLE, ICON, TIME, WORK_AREA, WORK_CONTENT, DEVICE_NO, ITEM_NAME, PERSON, LOCATION, REMARK)

    /** 经典时间地点默认 4 字段：时间(大字)/日期/星期/地点 */
    val CLASSIC = arrayOf(TIME, DATE, WEEK, LOCATION)
}
