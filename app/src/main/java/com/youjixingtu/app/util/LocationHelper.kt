package com.youjixingtu.app.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.amap.api.location.AMapLocationClient
import com.amap.api.location.AMapLocationClientOption
import com.amap.api.location.AMapLocationListener
import com.amap.api.services.core.LatLonPoint
import com.amap.api.services.core.ServiceSettings
import com.amap.api.services.geocoder.GeocodeSearch
import com.amap.api.services.geocoder.RegeocodeAddress
import com.amap.api.services.geocoder.RegeocodeQuery
import com.amap.api.services.geocoder.RegeocodeResult
import com.youjixingtu.app.YouJiApp
import com.youjixingtu.app.data.Repository

/**
 * v1.21：单次定位 + 逆地理编码，得到「当前坐标 + 当前位置名称」。
 * 供记录页打开时自动推荐目的地使用。所有回调都在主线程执行。
 * 逆地理编码失败时仍回传坐标（name 为空），保证记录能带上位置。
 */
object LocationHelper {

    data class Place(
        val lat: Double,
        val lng: Double,
        /** 当前位置名称（优先最近 POI，其次格式化地址），可能为空 */
        val name: String
    )

    interface Callback {
        fun onResult(place: Place)
        fun onError(reason: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 定位并逆地理编码。调用方需确保已授予 ACCESS_FINE_LOCATION。 */
    fun locateAndReverse(context: Context, timeoutMs: Long = 12000L, callback: Callback) {
        val app = context.applicationContext
        // 隐私合规必须早于任何高德接口（含 setApiKey 与构造客户端）
        YouJiApp.applyAmapPrivacy(app)
        val key = Repository.amapKey
        if (key.isBlank()) {
            mainHandler.post { callback.onError("未配置高德 Key，无法定位。请到设置页填写 Key") }
            return
        }
        runCatching { AMapLocationClient.setApiKey(key) }
        runCatching { ServiceSettings.getInstance().setApiKey(key) }

        var finished = false
        var client: AMapLocationClient? = null

        fun releaseClient() {
            try { client?.stopLocation(); client?.onDestroy() } catch (_: Exception) {}
            client = null
        }

        fun dispatchResult(place: Place) {
            if (finished) return
            finished = true
            mainHandler.removeCallbacksAndMessages(null)
            Repository.lastLocation = Triple(place.lat, place.lng, System.currentTimeMillis())
            mainHandler.post { callback.onResult(place) }
        }

        fun dispatchError(reason: String) {
            if (finished) return
            finished = true
            mainHandler.removeCallbacksAndMessages(null)
            releaseClient()
            mainHandler.post { callback.onError(reason) }
        }

        // 逆地理编码：成功取名称，失败也回传坐标
        fun reverseGeocode(lat: Double, lng: Double) {
            try {
                val geo = GeocodeSearch(app)
                geo.setOnGeocodeSearchListener(object : GeocodeSearch.OnGeocodeSearchListener {
                    override fun onRegeocodeSearched(result: RegeocodeResult?, rCode: Int) {
                        val name = if (rCode == 1000 && result != null) bestPlaceName(result.regeocodeAddress) else ""
                        dispatchResult(Place(lat, lng, name))
                    }

                    override fun onGeocodeSearched(p0: com.amap.api.services.geocoder.GeocodeResult?, p1: Int) {}
                })
                val query = RegeocodeQuery(LatLonPoint(lat, lng), 200f, GeocodeSearch.AMAP)
                geo.getFromLocationAsyn(query)
            } catch (e: Exception) {
                dispatchResult(Place(lat, lng, ""))
            }
        }

        try {
            client = AMapLocationClient(app).apply {
                setLocationListener(AMapLocationListener { location ->
                    if (finished) return@AMapLocationListener
                    if (location != null && location.errorCode == 0) {
                        val lat = location.latitude
                        val lng = location.longitude
                        releaseClient()
                        reverseGeocode(lat, lng)
                    } else {
                        val code = location?.errorCode ?: -1
                        val raw = location?.errorInfo.orEmpty()
                        val reason = when {
                            raw.contains("INVALID_USER_KEY") -> "高德 Key 无效或与签名不匹配"
                            raw.contains("隐私") || raw.contains("Privacy") -> "高德隐私合规未就绪，请重启 App"
                            raw.isBlank() -> "定位失败[$code]"
                            else -> raw.take(60)
                        }
                        dispatchError(reason)
                    }
                })
            }
            val option = AMapLocationClientOption().apply {
                locationMode = AMapLocationClientOption.AMapLocationMode.Hight_Accuracy
                isOnceLocation = true
                isOnceLocationLatest = true
                httpTimeOut = 8000
            }
            client?.setLocationOption(option)
            client?.startLocation()
            mainHandler.postDelayed({
                if (!finished) dispatchError("定位超时，请检查网络或稍后重试")
            }, timeoutMs)
        } catch (e: Exception) {
            dispatchError("定位不可用：${e.message?.take(60) ?: "未知错误"}")
        }
    }

    /** 从逆地理结果里挑一个最适合作为「目的地」的名称 */
    private fun bestPlaceName(address: RegeocodeAddress?): String {
        if (address == null) return ""
        address.pois?.firstOrNull()?.title?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        address.aois?.firstOrNull()?.aoiName?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        val road = address.roads?.firstOrNull()?.name?.trim().orEmpty()
        val number = address.streetNumber?.number?.trim().orEmpty()
        if (road.isNotBlank()) {
            return if (number.isNotBlank()) "$road${number}号" else road
        }
        return address.formatAddress?.trim().orEmpty()
    }
}
