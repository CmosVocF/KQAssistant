package com.kqassistant.watermark.render

/** 模板 ID 注册表（DESIGN.md 5.1 契约）。 */
object WatermarkTemplates {
    const val ID_CLASSIC = "classic_time_location"
    const val ID_PROJECT = "engineering_record"

    /** B3：抽屉左上"禁选"= 无水印。Renderer 遇此 id 不画任何东西。 */
    const val ID_NONE = "none"

    fun isKnown(id: String?): Boolean =
        id == ID_CLASSIC || id == ID_PROJECT || id == ID_NONE
}
