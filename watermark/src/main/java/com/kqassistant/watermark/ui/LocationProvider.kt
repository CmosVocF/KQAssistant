package com.kqassistant.watermark.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.kqassistant.watermark.WatermarkCamera
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 定位（DESIGN.md 第 6 节）：系统 LocationManager，lastKnown 优先，
 * 无新鲜值时单次更新最多等 10s；Geocoder(zh-CN) 反查；失败回退经纬度/占位。
 * 全部耗时在自有单线程后台执行，回调走主线程，调用方永不阻塞（DESIGN 5.2 第 2 条）。
 */
object LocationProvider {

    fun interface Callback {
        fun onLocation(text: String)
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** 单轮去重：同一时刻只有一个定位任务在跑（onResume 反复刷新不会叠加） */
    @Volatile
    private var running = false

    private const val STALE_MS = 120_000L

    /** B4b：最近一次逆地理的 Address/坐标缓存——切地址级别时无需重新定位即可重组地点文本 */
    @Volatile
    var lastAddress: Address? = null
        private set

    @Volatile
    var lastLat = Double.NaN
        private set

    @Volatile
    var lastLng = Double.NaN
        private set

    private val PROVIDERS = arrayOf(
        LocationManager.GPS_PROVIDER,
        LocationManager.NETWORK_PROVIDER,
        LocationManager.PASSIVE_PROVIDER
    )

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** 异步取定位文本，主线程回调。权限被拒时回调占位文案，不阻塞拍照。 */
    fun request(context: Context, callback: Callback) {
        val app = context.applicationContext
        if (!hasPermission(app)) {
            main.post { callback.onLocation(placeholder(app)) }
            return
        }
        if (running) return
        running = true
        worker.execute {
            val text = locate(app)
            running = false
            main.post { callback.onLocation(text) }
        }
    }

    /**
     * B8b 首启专用：定位一次并取「离当前坐标最近的地点名称」，主线程回调（成功/失败都回调）。
     * 名称取值 featureName → thoroughfare → addressLine(0)；Geocoder 为空/异常则回调 null，
     * 由调用方静默保持现有地址合成逻辑（绝不抛异常、绝不阻塞主线程）。
     */
    fun requestNearestName(context: Context, onDone: (String?) -> Unit) {
        val app = context.applicationContext
        if (!hasPermission(app)) {
            main.post { onDone(null) }
            return
        }
        worker.execute {
            val name = try {
                nearestName(app)
            } catch (t: Throwable) {
                null
            }
            main.post { onDone(name) }
        }
    }

    /** 后台线程：定位 + Geocoder 取 10 条，按 haversine 选最近一条的短名称（失败 null） */
    @SuppressLint("MissingPermission")
    private fun nearestName(app: Context): String? {
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        var loc = bestLastKnown(lm)
        if (loc == null || System.currentTimeMillis() - loc.time > STALE_MS) {
            val fresh = singleUpdate(lm)
            if (fresh != null && (loc == null || fresh.time > loc.time)) loc = fresh
        }
        if (loc == null) return null
        lastLat = loc.latitude
        lastLng = loc.longitude
        val list = Geocoder(app, Locale.CHINA).getFromLocation(loc.latitude, loc.longitude, 10)
        if (list.isNullOrEmpty()) return null
        lastAddress = list[0]
        var best: Address? = null
        var bestD = Double.MAX_VALUE
        for (a in list) {
            if (a.latitude == 0.0 && a.longitude == 0.0) continue
            val d = haversine(loc.latitude, loc.longitude, a.latitude, a.longitude)
            if (d < bestD) {
                bestD = d
                best = a
            }
        }
        val pick = best ?: list[0]
        return pickName(pick)
    }

    /**
     * B9 名称取值优先级：featureName → premises → thoroughfare(+subThoroughfare) → addressLine(0)。
     * **跳过**与 adminArea / locality / subAdminArea / subLocality 完全相同的候选 ——
     * 国产 ROM 的 Geocoder 常把 featureName 直接填成"开福区"这类区名，导致水印只显示笼统区名；
     * 全部候选都被跳过时仍回落 addressLine(0) 全串（比"开福区"具体）。
     */
    private fun pickName(a: Address): String? {
        val admin = HashSet<String>(4)
        for (s in arrayOf(a.adminArea, a.locality, a.subAdminArea, a.subLocality)) {
            val t = s?.trim()
            if (!t.isNullOrEmpty()) admin.add(t)
        }
        fun ok(v: String?): String? {
            val t = v?.trim()
            if (t.isNullOrEmpty() || admin.contains(t)) return null
            return t
        }
        return ok(a.featureName)
            ?: ok(a.premises)
            ?: ok(streetOf(a))
            ?: ok(if (a.maxAddressLineIndex >= 0) a.getAddressLine(0) else null)
    }

    /** 街道全名：门牌号 + 路名（有门牌号时拼在前面，如"128号XX路"） */
    private fun streetOf(a: Address): String? {
        val road = a.thoroughfare?.trim()
        val num = a.subThoroughfare?.trim()
        return when {
            road.isNullOrEmpty() && num.isNullOrEmpty() -> null
            road.isNullOrEmpty() -> num
            num.isNullOrEmpty() -> road
            else -> num + road
        }
    }

    /** 球面距离（米）：Geocoder 返回的 POI 坐标与当前坐标比对，选最近的一条 */
    private fun haversine(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2) * sin(dLng / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    @SuppressLint("MissingPermission")
    private fun locate(app: Context): String {
        try {
            val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                ?: return placeholder(app)
            var loc = bestLastKnown(lm)
            if (loc == null || System.currentTimeMillis() - loc.time > STALE_MS) {
                val fresh = singleUpdate(lm)
                if (fresh != null && (loc == null || fresh.time > loc.time)) loc = fresh
            }
            if (loc == null) return placeholder(app)
            lastLat = loc.latitude
            lastLng = loc.longitude
            return reverse(app, loc) ?: coordinate(loc)
        } catch (t: Throwable) {
            return placeholder(app)
        }
    }

    @SuppressLint("MissingPermission")
    private fun bestLastKnown(lm: LocationManager): Location? {
        var best: Location? = null
        for (p in PROVIDERS) {
            try {
                val l = lm.getLastKnownLocation(p) ?: continue
                if (best == null || l.time > best.time ||
                    (l.time == best.time && l.accuracy < best.accuracy)
                ) {
                    best = l
                }
            } catch (t: Throwable) {
                /* provider 不可用则跳过 */
            }
        }
        return best
    }

    /** 单次更新（GPS/NETWORK），后台线程最多等 10s；超时返回 null */
    @SuppressLint("MissingPermission")
    private fun singleUpdate(lm: LocationManager): Location? {
        val enabled = ArrayList<String>(2)
        for (p in PROVIDERS) {
            if (p == LocationManager.PASSIVE_PROVIDER) continue
            try {
                if (lm.isProviderEnabled(p)) enabled.add(p)
            } catch (t: Throwable) {
                /* ignore */
            }
        }
        if (enabled.isEmpty()) return null

        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<Location>(1)
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                holder[0] = location
                latch.countDown()
            }

            override fun onStatusChanged(provider: String, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        try {
            for (p in enabled) lm.requestSingleUpdate(p, listener, Looper.getMainLooper())
        } catch (t: Throwable) {
            return bestLastKnown(lm)
        }
        latch.await(10, TimeUnit.SECONDS)
        try {
            lm.removeUpdates(listener)
        } catch (t: Throwable) {
            /* ignore */
        }
        return holder[0]
    }

    private fun reverse(app: Context, loc: Location): String? {
        return try {
            val geocoder = Geocoder(app, Locale.CHINA)
            val list = geocoder.getFromLocation(loc.latitude, loc.longitude, 1)
            if (list == null || list.isEmpty()) return null
            lastAddress = list[0]
            compose(list[0], level(app)) ?: formatAddress(list[0])
        } catch (t: Throwable) {
            null
        }
    }

    // ---------------- B4b 地址显示级别（地点选择页与取景页共用） ----------------

    /** 地址显示级别：0省 / 1市（默认，市·区） / 2区（+街道门牌） / 3镇·街道 */
    fun level(app: Context): Int =
        app.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(WatermarkCamera.PREF_LOC_LEVEL, 1)

    fun setLevel(app: Context, level: Int) {
        app.getSharedPreferences(WatermarkCamera.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(WatermarkCamera.PREF_LOC_LEVEL, level).apply()
    }

    /** 用缓存的最近逆地理结果按当前级别重组地点文本（无缓存返回 null） */
    fun recomposeLast(app: Context): String? =
        lastAddress?.let { compose(it, level(app)) }

    /** 当前城市名（地点选择页城市行用；取不到 null） */
    fun lastCity(app: Context): String? =
        lastAddress?.let { firstNonEmpty(it.locality, it.subAdminArea, it.adminArea) }

    /**
     * 按级别组成地址文本（"·"连接、去重、缺位降级）。
     * 诚实说明：国产机 Geocoder 后端（高德/腾讯等）字段映射不统一——这里把 adminArea 当省级、
     * 市名按 locality→subAdminArea→adminArea 顺序取第一个非空、区=subLocality、街道=thoroughfare；
     * 全空时回退旧版 formatAddress 拼法，保证永远有内容。
     */
    fun compose(a: Address, level: Int): String? {
        val city = firstNonEmpty(a.locality, a.subAdminArea, a.adminArea)
        val district = a.subLocality
        val street = if (!a.subThoroughfare.isNullOrEmpty())
            a.subThoroughfare.toString() + a.thoroughfare.orEmpty() else a.thoroughfare
        val sb = StringBuilder()
        when (level) {
            0 -> {
                append(sb, a.adminArea)
                if (sb.isEmpty()) append(sb, city)
            }
            2, 3 -> {
                append(sb, city); append(sb, district); append(sb, street)
                if (a.maxAddressLineIndex >= 0) append(sb, a.getAddressLine(0))
            }
            else -> {
                append(sb, city); append(sb, district)
            }
        }
        if (sb.isEmpty()) return formatAddress(a)
        return sb.toString()
    }

    private fun firstNonEmpty(vararg parts: String?): String? {
        for (p in parts) if (!p.isNullOrEmpty()) return p
        return null
    }

    private fun formatAddress(a: Address): String? {
        val sb = StringBuilder()
        append(sb, a.adminArea)
        append(sb, a.subLocality)
        append(sb, a.locality)
        if (a.maxAddressLineIndex >= 0) append(sb, a.getAddressLine(0))
        if (sb.isEmpty()) append(sb, a.featureName)
        return if (sb.isEmpty()) null else sb.toString()
    }

    private fun append(sb: StringBuilder, part: String?) {
        if (part.isNullOrEmpty() || sb.contains(part)) return
        sb.append(part)
    }

    private fun coordinate(loc: Location): String =
        String.format(Locale.CHINA, "%.2f, %.2f", loc.latitude, loc.longitude)

    private fun placeholder(app: Context): String = WatermarkCamera.PLACEHOLDER_LOCATION
}
