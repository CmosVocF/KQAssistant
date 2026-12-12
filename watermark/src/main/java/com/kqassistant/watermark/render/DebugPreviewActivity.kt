package com.kqassistant.watermark.render

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.widget.ImageView
import android.widget.LinearLayout

/**
 * B1 渲染自证页（exported=false，adb am start -n <applicationId>/.render.DebugPreviewActivity 调起）。
 * 生成两张 720×1280 预览图，分别用工程记录/经典时间地点模板烧水印，竖排放两个 ImageView。
 */
class DebugPreviewActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WatermarkRenderer.preload(this)
        // 本页 canvas 是 720×1280 离屏图，不是取景画框：退出画框制，回退等比版式
        WatermarkRenderer.exitFrameBox()

        val models = listOf(
            WatermarkModel(
                templateId = WatermarkTemplates.ID_PROJECT,
                title = "工程记录",
                workArea = "检修库",
                workContent = "存储地面设备季检",
                location = "长沙市·沙河停车场",
                remark = "主控柜检查"
            ),
            WatermarkModel(
                templateId = WatermarkTemplates.ID_CLASSIC,
                title = "",
                workArea = "",
                workContent = "",
                location = "长沙市·沙河停车场",
                remark = ""
            )
        )

        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (m in models) {
            val bmp = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(0xFF808080.toInt()) // 中灰底便于看清水印
            WatermarkRenderer.draw(Canvas(bmp), 720, 1280, m)
            layout.addView(ImageView(this).apply { setImageBitmap(bmp) },
                LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(layout)
    }
}
