// SIM Relay host. Copyright (C) 2026 SIM Relay authors. GPL-3.0-or-later.
package dev.simrelay.host

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.util.Log

/**
 * The host's airplane mode. A host in airplane mode has no mobile network: no calls, no texts, no hotspot. Its
 * Bluetooth comes back by itself (BleLink.radioBack), so the phone app still reaches it, was told nothing of the
 * reason and had no way to end it: a host whose screen had come loose was put into airplane mode by a stray touch and
 * could not be got out of it (a tester, 29 Dec 2026). The status says it (HostStatus.airplane_mode) and the phone app
 * may turn it off (SetAirplaneMode). Turning it ON from the phone is not served: where the link is the internet that
 * would be the last thing the host hears.
 */
object Airplane {
    private const val TAG = "SimRelayHost"

    fun isOn(ctx: Context): Boolean = Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0

    /**
     * Off, as root: the connectivity service's own command (Android 11 and later), which changes the setting and tells
     * the radios; where that is refused or missing, the setting and the system's broadcast by hand. True when the
     * setting reads off afterwards. Blocks (a root shell): not for the main thread.
     */
    fun off(ctx: Context): Boolean {
        if (!isOn(ctx)) return true
        val r = Root.sh("cmd connectivity airplane-mode disable", 15_000)
        if (isOn(ctx)) {
            Log.w(TAG, "airplane mode: the connectivity command left it on (${r.code} ${r.last.take(80)}): the setting and the broadcast by hand")
            Root.sh("settings put global airplane_mode_on 0; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state false", 15_000)
        }
        val on = isOn(ctx)
        Log.i(TAG, if (on) "airplane mode: still on, the phone's system took neither way" else "airplane mode off, asked by the phone app")
        return !on
    }

    /** [changed] on every change, by anyone. */
    fun watch(ctx: Context, changed: () -> Unit) {
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                Log.i(TAG, "airplane mode ${if (isOn(c)) "on: no mobile network until it is off" else "off"}")
                changed()
            }
        }, IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED))
    }
}
