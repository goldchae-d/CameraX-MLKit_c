// app/src/main/java/com/example/camerax_mlkit/TriggerGate.kt
package com.example.camerax_mlkit

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.example.camerax_mlkit.security.WhitelistManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * 결제 안내 노출의 단일 진입 게이트.
 * 상태 소스: 지오펜스, 비콘, 신뢰 Wi-Fi
 */
object TriggerGate {

    private const val TAG = "TriggerGate"

    // 시연 편의: true면 지오펜스를 만족으로 간주(비콘 위치와 동기화)
    private const val FORCE_GEOFENCE = true

    const val ACTION_PAY_PROMPT = "com.example.camerax_mlkit.ACTION_PAY_PROMPT"
    private const val CH_PAY_PROMPT = "pay_prompt"
    private const val NOTI_ID = 2025

    @Volatile private var onTrustedWifi: Boolean = false
    @Volatile private var inGeofence: Boolean = false
    @Volatile private var nearBeacon: Boolean = false
    @Volatile private var lastFenceId: String? = null

    data class BeaconMeta(
        val uuid: String,
        val major: Int,
        val minor: Int,
        val locationId: String?,
        val merchantId: String?,
        val nonce: String?,
        val rssi: Int
    )

    data class UiStore(
        val locationId: String,
        val storeName: String
    )

    private val currentBeaconRef = AtomicReference<BeaconMeta?>(null)

    private var lastShownAt = 0L
    private const val COOLDOWN_MS = 3000L
    private const val BEACON_NEAR_TIMEOUT_MS = 15_000L
    private var beaconNearUntil = 0L

    // ─────────────────────────────────────────────────────────────
    // A/B 여러 후보를 안정적으로 모으기 위한 맵(최신 RSSI/lastSeen 유지)
    private data class DetectedBeacon(
        val locationId: String,
        val storeName: String,
        val rssi: Int,
        val lastSeen: Long
    )
    private val detectedBeaconMap = ConcurrentHashMap<String, DetectedBeacon>()

    @Synchronized
    fun addOrUpdateDetectedBeacon(locationId: String, storeName: String, rssi: Int) {
        val now = System.currentTimeMillis()
        val prev = detectedBeaconMap[locationId]
        detectedBeaconMap[locationId] = when {
            prev == null -> DetectedBeacon(locationId, storeName, rssi, now)
            rssi > prev.rssi -> DetectedBeacon(locationId, storeName, rssi, now)
            else -> prev.copy(lastSeen = now)
        }
        pruneStaleBeacons()
        Log.d(TAG, "addOrUpdateDetectedBeacon loc=$locationId rssi=$rssi size=${detectedBeaconMap.size}")
    }

    @Synchronized
    fun clearDetectedBeacons() {
        detectedBeaconMap.clear()
    }

    @Synchronized
    fun getUiCandidatesForStoreSelection(): List<UiStore> =
        detectedBeaconMap.values
            .sortedWith(
                compareByDescending<DetectedBeacon> { it.rssi }
                    .thenBy { it.storeName.lowercase() }
                    .thenBy { it.locationId.lowercase() }
            )
            .map { UiStore(it.locationId, it.storeName) }

    private fun pruneStaleBeacons() {
        val cutoff = System.currentTimeMillis() - BEACON_NEAR_TIMEOUT_MS
        val it = detectedBeaconMap.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value.lastSeen < cutoff) it.remove()
        }
    }
    // ─────────────────────────────────────────────────────────────

    fun getCurrentBeacon(): BeaconMeta? = currentBeaconRef.get()

    // QR 경로에서도 동일 정책 사용
    fun allowedForQr(): Boolean = evaluatePolicy().first

    // ─── 지오펜스 ───────────────────────────
    fun onGeofenceChanged(ctx: Context, inZone: Boolean, fenceId: String?) {
        inGeofence = inZone
        lastFenceId = fenceId?.lowercase()
        val beaconLoc = currentBeaconRef.get()?.locationId?.lowercase()
        Log.d(TAG, "Geofence → in=$inGeofence fenceId=$lastFenceId beaconNear=$nearBeacon beaconLoc=$beaconLoc wifi=$onTrustedWifi")
        maybeShow(ctx, reason = "GEOFENCE")
        if (!inZone) cancelHeadsUp(ctx)
    }

    // ─── 비콘 ───────────────────────────────
    fun setBeaconMeta(
        ctx: Context,
        uuid: String,
        major: Int,
        minor: Int,
        nonce: String?,
        rssi: Int
    ) {
        val entry = WhitelistManager.findBeacon(uuid, major, minor)
        nearBeacon = entry != null

        if (entry != null) {
            currentBeaconRef.set(
                BeaconMeta(
                    uuid = uuid,
                    major = major,
                    minor = minor,
                    locationId = entry.locationId,
                    merchantId = entry.merchantId,
                    nonce = nonce,
                    rssi = rssi
                )
            )
            // 후보 집계 맵에도 반영
            entry.locationId?.let { loc ->
                val name = entry.storeName ?: loc
                addOrUpdateDetectedBeacon(loc, name, rssi)
            }
            markBeaconNearForAWhile(ctx)
        } else {
            currentBeaconRef.set(null)
            nearBeacon = false
            cancelHeadsUp(ctx)
        }

        val fenceLoc = lastFenceId?.lowercase()
        val beaconLoc = entry?.locationId?.lowercase()
        Log.d(TAG, "Beacon → near=$nearBeacon uuid=$uuid major=$major minor=$minor rssi=$rssi beaconLoc=$beaconLoc fenceLoc=$fenceLoc")
    }

    private fun markBeaconNearForAWhile(ctx: Context) {
        beaconNearUntil = System.currentTimeMillis() + BEACON_NEAR_TIMEOUT_MS
        maybeShow(ctx, reason = "BEACON")
        Handler(Looper.getMainLooper()).postDelayed({
            if (System.currentTimeMillis() >= beaconNearUntil) {
                nearBeacon = false
                currentBeaconRef.set(null)
                cancelHeadsUp(ctx)
                Log.d(TAG, "Beacon near timeout → near=false")
            }
        }, BEACON_NEAR_TIMEOUT_MS)
    }

    // ─── Wi-Fi ─────────────────────────────
    fun setTrustedWifi(ok: Boolean, ctx: Context) {
        onTrustedWifi = ok
        if (!ok) cancelHeadsUp(ctx) else maybeShow(ctx, reason = "WIFI")
        Log.d(TAG, "TrustedWiFi → $onTrustedWifi")
    }

    fun onAppResumed(ctx: Context) {
        val (allow, beaconLoc, fenceLoc) = evaluatePolicy()
        Log.d(TAG, "onAppResumed → allow=$allow beaconLoc=$beaconLoc fenceLoc=$fenceLoc")
    }

    // ─── 정책 평가 ─────────────────────────
    fun evaluatePolicy(): Triple<Boolean, String?, String?> {
        val beaconLoc = currentBeaconRef.get()?.locationId?.lowercase()
        val fenceLocRaw = lastFenceId?.lowercase()
        val fenceLoc = if (FORCE_GEOFENCE) (beaconLoc ?: fenceLocRaw) else fenceLocRaw
        val geoOk = if (FORCE_GEOFENCE) true else inGeofence
        // 시연 정책: 비콘 근접 또는 신뢰 Wi-Fi
        val allow = (nearBeacon && geoOk) || onTrustedWifi
        return Triple(allow, beaconLoc, fenceLoc)
    }

    // ─── 팝업 노출 ─────────────────────────
    @Synchronized
    private fun maybeShow(ctx: Context, reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastShownAt <= COOLDOWN_MS) return

        val (allow, beaconLoc, fenceLoc) = evaluatePolicy()
        val locMatch = (beaconLoc != null && fenceLoc != null && beaconLoc == fenceLoc)

        if (!allow) {
            Log.d(TAG, "Popup BLOCK → geo=$inGeofence beacon=$nearBeacon wifi=$onTrustedWifi beaconLoc=$beaconLoc fenceLoc=$fenceLoc locMatch=$locMatch")
            return
        }

        if (detectedNotiShown) {
            Log.d(TAG, "Popup skipped (already shown once)")
            return
        }

        detectedNotiShown = true
        lastShownAt = now

        val message = when (reason) {
            "WIFI", "BEACON" -> "정상 매장이 감지되었습니다."
            "GEOFENCE" -> "매장 반경에 진입했습니다."
            else -> "결제 안내"
        }

        postHeadsUp(ctx, title = "결제 안내", message = message, reason = reason)

        if (isAppForeground()) {
            ctx.sendBroadcast(Intent(ACTION_PAY_PROMPT).apply {
                putExtra("reason", reason)
                putExtra("geo", inGeofence)
                putExtra("beacon", nearBeacon)
                putExtra("wifi", onTrustedWifi)
                putExtra("fenceId", fenceLoc ?: "unknown")
            })
        }
    }

    @Volatile private var detectedNotiShown = false

    // ─── 알림 유틸 ─────────────────────────
    private fun postHeadsUp(ctx: Context, title: String, message: String, reason: String) {
        ensureHighChannel(ctx)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "POST_NOTIFICATIONS not granted; skip notification")
            return
        }

        val intent = Intent(ctx, StoreSelectRouterActivity::class.java).apply {
            putExtra(PaymentPromptActivity.EXTRA_TRIGGER, reason)
            putExtra("geo", inGeofence)
            putExtra("beacon", nearBeacon)
            putExtra("wifi", onTrustedWifi)
            putExtra("fenceId", lastFenceId ?: "unknown")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }

        val pi = PendingIntent.getActivity(
            ctx,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        NotificationCompat.Builder(ctx, CH_PAY_PROMPT)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(message)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .build()
            .also { NotificationManagerCompat.from(ctx).notify(NOTI_ID, it) }
    }

    fun cancelHeadsUp(ctx: Context) =
        NotificationManagerCompat.from(ctx).cancel(NOTI_ID)

    private fun ensureHighChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    CH_PAY_PROMPT,
                    "결제 안내",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
    }

    private fun isAppForeground(): Boolean =
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
}
