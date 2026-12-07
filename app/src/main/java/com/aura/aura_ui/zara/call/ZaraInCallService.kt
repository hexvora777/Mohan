package com.aura.aura_ui.zara.call

import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.InCallService
import android.util.Log

/**
 * Genuine Android Telecom [InCallService] for ZARA AI Call Assistant.
 *
 * Registered with `BIND_INCALL_SERVICE` + `IN_CALL_SERVICE_UI=true` + `IN_CALL_SERVICE_RINGING=true`
 * so when the owner grants ZARA AI the Default Phone role (`RoleManager.ROLE_DIALER`), Android routes
 * live cellular calls (incoming & outgoing), call controls (`answer`, `reject`, `disconnect`,
 * `setAudioRoute`, `setMuted`), and call state callbacks directly here.
 */
class ZaraInCallService : InCallService() {

    companion object {
        private const val TAG = "ZaraInCallService"
    }

    override fun onBind(intent: Intent?): IBinder? {
        ZaraCallSessionManager.attachInCallService(this)
        Log.i(TAG, "ZaraInCallService bound by Telecom")
        return super.onBind(intent)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        ZaraCallSessionManager.detachInCallService(this)
        Log.i(TAG, "ZaraInCallService unbound")
        return super.onUnbind(intent)
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        Log.i(TAG, "onCallAdded state=${call.state} dir=${call.details?.callDirection}")
        ZaraCallSessionManager.attachInCallService(this)
        ZaraCallSessionManager.onCallAdded(applicationContext, call)
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        Log.i(TAG, "onCallRemoved")
        ZaraCallSessionManager.onCallRemoved(applicationContext, call)
    }

    @Deprecated("Deprecated in API 34 in favor of CallEndpoint, retained for OEM Telecom compatibility")
    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        super.onCallAudioStateChanged(audioState)
        ZaraCallSessionManager.onCallAudioStateChanged(audioState)
    }

    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) {
        super.onCallEndpointChanged(callEndpoint)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ZaraCallSessionManager.onCallEndpointChanged(callEndpoint)
        }
    }

    override fun onAvailableCallEndpointsChanged(availableEndpoints: MutableList<CallEndpoint>) {
        super.onAvailableCallEndpointsChanged(availableEndpoints)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ZaraCallSessionManager.onAvailableCallEndpointsChanged(availableEndpoints)
        }
    }
}
