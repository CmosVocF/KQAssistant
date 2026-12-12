package com.kqassistant.watermark

import android.view.Surface

/**
 * B14 拍摄方向的纯映射：把「传感器角度」换算成 ImageCapture.targetRotation。
 * 无状态、不碰 Android 组件，纯函数，便于人肉推演与后续单测。
 *
 * 输入约定（AOSP OrientationEventListener 文档）：
 * sensorAngle 0 = 自然竖屏；90 = **左边朝上**（设备顺时针转过 90°）；
 * 180 = 倒置竖屏；270 = **右边朝上**（设备逆时针转过 90°）。
 *
 * 档位 → targetRotation 的正确对应（修复点，B14）：
 * targetRotation 要等于「屏幕若跟随传感器自动旋转时 Display.getRotation() 的值」。
 * 设备顺时针转 90°（左边朝上）时屏幕会自动转到 ROTATION_270；逆时针转 90°（右边朝上）时是 ROTATION_90。
 * 旧实现写成 90→ROTATION_90 / 270→ROTATION_270，两个横屏常量正好相反 ⇒ JPEG 转正角度差 180，
 * 竖屏（0）不受影响，只有横屏成片上下颠倒。
 *
 * 后置 sensorOrientation=90 时的四方向角度表（JPEG_ORIENTATION = (sensorOrientation + 常量对应角度) % 360）：
 * | 设备姿势          | 档位 | targetRotation    | JPEG_ORIENTATION | decodeAndUpright 旋转 |
 * | 竖屏（自然）      | 0    | ROTATION_0   (0)  | (90+0)%360   = 90  | 转 90  → 正立 |
 * | 左边朝上（顺 90） | 90   | ROTATION_270 (270)| (90+270)%360 = 0   | 不转   → 正立 |
 * | 右边朝上（逆 90） | 270  | ROTATION_90  (90) | (90+90)%360  = 180 | 转 180 → 正立 |
 * | 倒置竖屏（180）   | 0    | ROTATION_0   (0)  | (90+0)%360   = 90  | 转 90  → 按竖屏处理（原实现即如此） |
 * 两个横屏方向分别落到 0 与 180，**互差不再是 180 的错位**（旧实现落到 180 与 0 的反向位置，各差 180）。
 */
internal object CaptureRotation {

    /** 传感器角（0-359，-1=未知）→ 方向档位 0 / 90 / 270；180（倒置竖屏）归并为 0，不处理。 */
    fun quadrantOf(sensorAngle: Int): Int = when {
        sensorAngle < 0 -> 0
        sensorAngle < 50 || sensorAngle >= 310 -> 0
        sensorAngle < 130 -> 90
        sensorAngle < 230 -> 0
        else -> 270
    }

    /**
     * 档位 → ImageCapture.targetRotation（要的是 Surface.ROTATION_* 常量，不是角度）。
     * 返回值恒为 Surface.ROTATION_0 / ROTATION_90 / ROTATION_270 之一（不会返回 ROTATION_180）。
     */
    fun targetRotationOf(quadrant: Int): Int = when (quadrant) {
        90 -> Surface.ROTATION_270
        270 -> Surface.ROTATION_90
        else -> Surface.ROTATION_0
    }
}
