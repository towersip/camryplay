package com.camry.play

import android.os.Handler
import android.os.SystemClock

/**
 * 把手机的导航送去 HUD 和仪表：补上设置和车速交给 [HudFeed]，它说要等新转向稳定的话，到时候再来一次。
 * 一次投屏会话一个，只在 [on] 这条线程上用。
 */
internal class Guide(
    private val on: Handler,
    out: HudFeed.Out = Car,
    private val alive: () -> Boolean = { true },
) {
    private val hud = HudFeed(out)
    private val lead = IntArray(4)
    private val settled = Runnable { feed() }
    private var active = false
    private var step = -1
    private var maneuver = -1
    private var distance = -1
    private var road = ""

    /** 手机的导航信息变了。各项的意思见 [HudFeed.update]。 */
    fun update(active: Boolean, step: Int, maneuver: Int, distance: Int, road: String) {
        this.active = active
        this.step = step
        this.maneuver = maneuver
        this.distance = distance
        this.road = road
        feed()
    }

    private fun feed() {
        if (!alive()) return
        for (i in lead.indices) lead[i] = Prefs[Prefs.LEAD[i]]
        // 取不到车速时按设置里的默认车速算
        val speed = Car.speed.let { if (it >= 0) it else Prefs.SPEEDS[Prefs[Prefs.SPEED].coerceIn(0, 2)] }
        val wantCompass = active && Prefs.on(Prefs.COMPASS)
        if (wantCompass) Car.compass(true)
        val wait = hud.update(active && Prefs.on(Prefs.HUD), step, maneuver, distance, road, speed, lead, SystemClock.uptimeMillis(), Prefs.on(Prefs.HUD_ALWAYS))
        if (!wantCompass && alive()) Car.compass(false)
        on.removeCallbacks(settled)
        if (wait > 0 && alive()) on.postDelayed(settled, wait)
    }

    /** 投屏断了。只清定时器；若 [clearCar] 为真再一并收回车辆侧的 HUD 与指南针。 */
    fun stop(clearCar: Boolean = true) {
        on.removeCallbacks(settled)
        if (clearCar) {
            hud.stop("投屏断了")
            Car.compass(false)
        }
    }
}
