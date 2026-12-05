package com.freedesk.compatlab

import android.os.Build
import android.os.SystemClock
import org.json.JSONObject

/** Reads the platform's cached network clock; does not refresh it or modify system time. */
internal object LabClock {
    fun observe(): JSONObject {
        val result = JSONObject().put("deviceEpochMs", System.currentTimeMillis()).put("elapsedRealtimeMs", SystemClock.elapsedRealtime())
            .put("cachedNetworkClockSupported", Build.VERSION.SDK_INT >= 33).put("systemTimeChanged", false)
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                val before = System.currentTimeMillis()
                val network = SystemClock.currentNetworkTimeClock().millis()
                val after = System.currentTimeMillis()
                result.put("cachedNetworkClockAvailable", true).put("networkEpochMs", network)
                    .put("deviceMinusNetworkLowerMs", before - network).put("deviceMinusNetworkUpperMs", after - network)
            } catch (failure: Exception) { result.put("cachedNetworkClockAvailable", false).put("failureType", failure.javaClass.name) }
        }
        return result
    }
}
