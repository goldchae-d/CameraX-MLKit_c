// app/src/main/java/com/example/camerax_mlkit/StoreSelectRouterActivity.kt
package com.example.camerax_mlkit

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 결제 플로우 단일 진입점(알림/QR 공통).
 * 짧은 폴링으로 후보를 모아 2개 이상 모이거나 타임아웃 시 결제창으로 전달.
 */
class StoreSelectRouterActivity : AppCompatActivity() {

    private val DEADLINE_MS = 2500L      // 최대 대기
    private val TICK_MS = 250L           // 폴링 간격
    private val handler = Handler(Looper.getMainLooper())
    private var startAt = 0L
    private var finished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startAt = android.os.SystemClock.uptimeMillis()
        tick()
    }

    private fun tick() {
        if (finished) return
        val cands = TriggerGate.getUiCandidatesForStoreSelection()
        Log.d("StoreSelectRouter", "snapshot=" + cands.joinToString { it.storeName })

        val enough = cands.size >= 2
        val timeout = (android.os.SystemClock.uptimeMillis() - startAt) >= DEADLINE_MS

        if (enough || timeout) {
            finished = true
            if (cands.isEmpty()) {
                Toast.makeText(this, "주변 매장을 찾지 못했습니다.", Toast.LENGTH_SHORT).show()
                finish(); return
            }

            val names = ArrayList(cands.map { it.storeName })
            val locs  = ArrayList(cands.map { it.locationId })

            startActivity(Intent(this, PaymentPromptActivity::class.java).apply {
                putExtra(PaymentPromptActivity.EXTRA_TRIGGER, intent.getStringExtra(PaymentPromptActivity.EXTRA_TRIGGER) ?: "USER")
                putExtra("geo", intent.getBooleanExtra("geo", false))
                putExtra("beacon", intent.getBooleanExtra("beacon", false))
                putExtra("wifi", intent.getBooleanExtra("wifi", false))
                putExtra("fenceId", intent.getStringExtra("fenceId") ?: "unknown")

                putStringArrayListExtra("extra_store_names", names)
                putStringArrayListExtra("extra_locations",  locs)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
            finish()
        } else {
            handler.postDelayed({ tick() }, TICK_MS)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
