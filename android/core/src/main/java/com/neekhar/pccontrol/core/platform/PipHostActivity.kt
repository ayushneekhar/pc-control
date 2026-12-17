package com.neekhar.pccontrol.core.platform

import android.graphics.Rect

/**
 * Capability interface for host activities that manage automatic Picture-in-Picture params,
 * source rect hints, remote Play/Pause PiP actions, and on-demand PiP entry.
 *
 * Implemented by `MainActivity` in `:app` and by standalone host activities (e.g. `:watch-app`)
 * so players in library modules stay decoupled from concrete app activities.
 */
interface PipHostActivity {
    fun updateAutoPip(
        enabled: Boolean,
        aspectWidth: Int = 16,
        aspectHeight: Int = 9,
        isPlaying: Boolean? = null,
        sourceRectHint: Rect? = null,
        onTogglePlayPause: (() -> Unit)? = null,
    )

    fun enterPipNow(): Boolean
}
