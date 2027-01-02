package com.camry.play

import android.location.Location

/**
 * 从 GPS 定位和车机的陀螺仪得出车头方向，给仪表的指南针用。不是线程安全的：只在一个线程上用。
 *
 * - 车没在走就保持原来的方向：停着时 GPS 给的方向是乱的。若车速源异常卡在 0，GPS 明确在行车（>= 15 km/h）时仍采信。
 * - 定位 1 秒才一次，中间由陀螺仪补上（1 秒 10 次），指针一格一格走。没有陀螺仪时只靠定位，照样能用。
 * - 定位的方向在转弯时慢半拍，拿来校正指针会往回跳：转弯时只信陀螺仪，走直了才用定位校正。
 * - 陀螺仪报的度数和实际转的可能差一截：转完一个大弯，拿前后两次走直时 GPS 的方向比出比例（[scale]），以后照它算。
 *   零点偏差不管：台架上每秒 0.015 度，走直了又有定位校正，模拟路线上学了也看不出差别。
 * - 定位里带方向就用它；不带（车机的 GPS 时有时无）或固件错误恒报正北 0° 时，用前后两个相隔够远的位置算。
 */
class Heading {
    /** 正北 0，顺时针，不到 360；还不知道是 -1。 */
    var dir = -1f; private set

    /** 最近一次采信的方向是否来自 GPS 自带航向（false 表示按两点位置推算）。 */
    var fromBearing = false; private set

    /** 是否识别到 GPS 固件恒报假 0° 航向。车不换就不变，[reset] 不清它，收到非零航向时自动恢复。 */
    var bogusZero = false; private set

    private var sector = -1
    private var from: Location? = null
    private var turned = 0f       // 上次定位以后陀螺仪转过的度数
    private var straight = CALM   // 连续几次定位之间没有转弯

    /** 陀螺仪报 1 度，实际转了多少度。车不换就不变，[reset] 不清它。 */
    var scale = 1f; private set
    private var base = -1f        // 上次走直而且够快时 GPS 的方向
    private var sum = 0f          // 从那以后陀螺仪报的度数

    /** 来了一次定位。[speed] 是车速（km/h），取不到是 -1。返回仪表上的指针要不要动。 */
    fun fix(l: Location, speed: Int): Boolean {
        straight = if (Math.abs(turned) > TURNING) 0 else straight + 1
        turned = 0f
        val gpsKmh = if (l.hasSpeed() && l.speed.isFinite()) l.speed * 3.6f else -1f
        val moving = if (speed >= 0) speed >= MOVING || gpsKmh >= GPS_MOVING else gpsKmh < 0f || gpsKmh >= MOVING
        if (!moving) {
            from = null
            return false
        }
        val f = validAnchor(l)
        val hasBearing = l.hasBearing() && l.bearing.isFinite()
        val bearing = if (hasBearing) norm(l.bearing) else -1f
        val d: Float
        val trustedBearing: Boolean
        if (hasBearing && bearing != 0f) {
            bogusZero = false
            if (f == null || f.distanceTo(l) >= APART) from = l
            d = bearing
            trustedBearing = true
        } else if (hasBearing) {
            // 部分车机 GPS 固件无有效航向时仍置位 hasBearing 并填 0°（正北）：一旦位移够远且与正北冲突，改用两点算方向
            if (f != null && f.distanceTo(l) >= APART) {
                val twoPoint = norm(f.bearingTo(l))
                from = l
                if (angleDiff(0f, twoPoint) > BOGUS_DIFF) bogusZero = true
                d = if (bogusZero) twoPoint else 0f
                trustedBearing = !bogusZero
            } else {
                if (f == null) from = l
                if (bogusZero) return false
                d = 0f
                trustedBearing = true
            }
        } else {
            if (f == null) {
                from = l
                return false
            }
            if (f.distanceTo(l) < APART) return false
            from = l
            d = f.bearingTo(l)                // -180 到 180
            trustedBearing = false
        }
        if (dir >= 0 && straight < CALM) return false
        fromBearing = trustedBearing
        if (trustedBearing && speed >= SURE) learn(d)
        return point(d)
    }

    private fun validAnchor(l: Location): Location? {
        val f = from ?: return null
        val dt = l.elapsedRealtimeNanos - f.elapsedRealtimeNanos
        return if (dt in 0L..STALE) f else null
    }

    /** 走直了，GPS 的方向是 [d]：上次走直到现在转过一个大弯的话，校一次比例。差得离谱的（倒过车、GPS 乱跳）不算。 */
    private fun learn(d: Float) {
        if (base >= 0 && Math.abs(sum) in 45f..200f) {
            var off = (d - base - sum) % 360f
            if (off > 180f) off -= 360f else if (off < -180f) off += 360f
            val q = 1f + off / sum
            if (q in 0.7f..1.4f) scale += (q - scale) / 2
        }
        base = d
        sum = 0f
    }

    /** 陀螺仪来了一次：[rate] 是每秒往右转多少度，[ms] 是离上一次多久。返回仪表上的指针要不要动。 */
    fun gyro(rate: Float, ms: Int, speed: Int): Boolean {
        if (!rate.isFinite() || dir < 0 || speed == 0) return false          // 停着时不累加，免得零点偏差让指针慢慢漂
        val raw = rate * ms.coerceIn(0, 500) / 1000f
        sum += raw
        val d = raw * scale
        turned += d
        return point(dir + d)
    }

    private fun point(d: Float): Boolean {
        if (!d.isFinite()) return false
        dir = norm(d)
        // 多过一点才换格，免得在两格的交界上来回跳
        if (sector >= 0) {
            if (angleDiff(dir, sector * SECTOR) < SECTOR / 2 + 1f) return false
        }
        sector = (dir / SECTOR + 0.5f).toInt() % 32
        return true
    }

    private fun norm(d: Float): Float = ((d % 360f) + 360f) % 360f

    private fun angleDiff(a: Float, b: Float): Float {
        val off = Math.abs(norm(a) - norm(b))
        return Math.min(off, 360f - off)
    }

    fun reset() {
        dir = -1f
        fromBearing = false
        sector = -1
        from = null
        turned = 0f
        straight = CALM
        base = -1f
        sum = 0f
    }

    private companion object {
        /** 仪表把一圈分成 32 格。 */
        const val SECTOR = 11.25f
        const val MOVING = 5
        /** 车速源卡在 0 时，GPS 速度达到该值（km/h）以上视为在行车，既避开停车漂移又防车速回调异常。 */
        const val GPS_MOVING = 15f
        const val SURE = 20           // 再慢 GPS 的方向就晃得厉害，不拿来校比例
        const val APART = 5f
        const val BOGUS_DIFF = 25f    // 航向报 0° 但实际两点位移方向偏离正北超过此角度时，判定为固件假 0°
        const val TURNING = 3f
        const val CALM = 2
        const val STALE = 15_000_000_000L
    }
}
