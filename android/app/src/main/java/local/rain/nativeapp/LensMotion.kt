package local.rain.nativeapp

import kotlin.math.*

// Closed form of the damped slide used by Rain's LeiBox GlassLens adaptation.
// See assets/LeiBox-LICENSE.txt. The end position is exact even on slow devices.
internal fun lensTravel(fraction:Float):Float {
    if(fraction<=0f) return 0f
    if(fraction>=1f) return 1f
    val damping=.83
    val phase=22.0*.375*fraction
    val oscillation=sqrt(1.0-damping*damping)
    return (1.0-exp(-damping*phase)*(cos(phase*oscillation)+damping/oscillation*sin(phase*oscillation))).toFloat()
}
