package studio.mpcperformance

import android.app.Application
import studio.mpcperformance.engine.StudioEngine

class StudioApp : Application() {
    val engine: StudioEngine by lazy { StudioEngine(this) }
}
