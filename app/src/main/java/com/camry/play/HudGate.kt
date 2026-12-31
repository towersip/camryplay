package com.camry.play

/**
 * 按车速决定一个转向提前多远开始显示到 HUD。
 * 车速分四档：40 以下、40–80、80–120、120 以上（km/h），档位边界带 5 km/h 回差，
 * 车速在边界上抖的时候提示不会忽隐忽现。一旦开始显示，就不因为车速降下来而收回。
 *
 * 看的是现在的车速和最近 [WINDOW] 秒平均车速里大的那个：
 * - 转弯、等红灯那一会儿慢，平均值掉得少，下一个转向不会先空一段、提速了才出来；一直开得慢才算慢。
 * - 提速不等平均值跟上，上高速马上就按快的提前。
 * [CRAWL] 以下（停着、挪车、转弯）不算进平均值。
 */
class HudGate {
    private var band = -1
    private var shown = false
    private var average = 0f            // 0 是还没有够快的车速
    private var last = 0L

    /** 车速落在第几档（0–3）。 */
    fun band(speed: Int): Int {
        if (band < 0) {
            band = if (speed < EDGE[0]) 0 else if (speed < EDGE[1]) 1 else if (speed < EDGE[2]) 2 else 3
            return band
        }
        while (band < 3 && speed >= EDGE[band] + SLACK) band++
        while (band > 0 && speed < EDGE[band - 1] - SLACK) band--
        return band
    }

    /** 记一次车速。平均值用滑动平均算，不用存这 30 秒的每个数。[now] 是开机以来的毫秒数。 */
    fun pace(speed: Int, now: Long) {
        if (speed >= CRAWL) {
            val dt = (now - last).coerceAtLeast(0L) / 1000f
            average = if (average == 0f) speed.toFloat() else average + (speed - average) * dt / (WINDOW + dt)
        }
        last = now
    }

    /** 到路口还有 [distance] 米、车速 [speed] 时，这个转向该不该显示。[lead] 是四档各自的提前距离。 */
    fun show(distance: Int, speed: Int, lead: IntArray): Boolean {
        if (!shown && distance <= lead[band(maxOf(speed, average.toInt()))]) shown = true
        return shown
    }

    /** 换到下一个转向，或导航结束。 */
    fun next() {
        shown = false
    }

    private companion object {
        val EDGE = intArrayOf(40, 80, 120)
        const val SLACK = 5
        const val CRAWL = 15
        const val WINDOW = 30f
    }
}
