package com.aura.aura_ui.zara.call

import android.telecom.Call
import android.telecom.CallScreeningService
import android.util.Log

/**
 * Companion [CallScreeningService] that inspects incoming call details cleanly without
 * blocking unknown numbers automatically (preserves emergency and normal calling).
 */
class ZaraCallScreeningService : CallScreeningService() {

    companion object {
        private const val TAG = "ZaraCallScreening"
    }

    override fun onScreenCall(callDetails: Call.Details) {
        val number = callDetails.handle?.schemeSpecificPart.orEmpty()
        Log.d(TAG, "onScreenCall dir=${callDetails.callDirection} hasNumber=${number.isNotBlank()}")

        // Never block or silence incoming calls automatically — allow Telecom to proceed cleanly.
        val response = CallResponse.Builder()
            .setDisallowCall(false)
            .setRejectCall(false)
            .setSilenceCall(false)
            .setSkipCallLog(false)
            .setSkipNotification(false)
            .build()
        respondToCall(callDetails, response)
    }
}
