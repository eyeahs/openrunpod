package com.openrunpod.pipeline

import kotlin.math.*

/** Support proxies from the last 3328 samples. All offsets match grade_physics.py. */
internal class E22Phase(private val x: Array<FloatArray>) {
    val summary = FloatArray(52)
    val views = arrayOf(FloatArray(75), FloatArray(75), FloatArray(63))
    var count = 0
        private set
    var clip = 0f
        private set

    private val n = x[0].size
    private val gyroSquared = DoubleArray(n)
    private val accelError = DoubleArray(n)
    private val gravity = DoubleArray(3)
    private val samples = Array(19) { DoubleArray(3) }
    private val flags = DoubleArray(18)
    private val events = ArrayList<DoubleArray>()
    private val gyroScale = 32768 * Math.toRadians(.070)
    private val accelScale = 32768 * .000488

    init {
        val energy = DoubleArray(n)
        for (i in 0 until n) {
            var a = 0.0
            for (k in 0..2) {
                val g = x[k][i]*gyroScale
                gyroSquared[i] += g*g
                val v = x[k+3][i]*accelScale
                a += v*v
            }
            val err = sqrt(a)-1
            accelError[i] = err*err
            energy[i] = gyroSquared[i]/9 + accelError[i]/.16
        }
        // 15-sample reflected boxcar. Greedy suppression uses the lowest energy first.
        val smooth = DoubleArray(n)
        for (i in 0 until n) {
            var sum = 0.0
            for (j in i-7..i+7) {
                val p = when { j<0 -> -j-1; j>=n -> 2*n-j-1; else -> j }
                sum += energy[p]
            }
            smooth[i] = sum
        }
        val candidates = ArrayList<Int>()
        var i = 1
        while (i<n-1) {
            if (smooth[i-1]>smooth[i]) {
                var end = i
                while (end+1<n && smooth[end+1]==smooth[i]) end++
                if (end+1<n && smooth[end+1]>smooth[i]) candidates.add((i+end)/2)
                i = end
            }
            i++
        }
        val selected = ArrayList<Int>()
        for (center in candidates.sortedBy { smooth[it] }) {
            if (selected.none { abs(it-center)<186 }) selected.add(center)
        }
        for (center in selected.sorted()) if (center in 88 until n-88) event(center)
        count = events.size
        if (count>=3) finish()
    }

    private fun clipped(axis: Int, i: Int) =
        x[axis][i]+x[axis+1][i]+x[axis+2][i] > 0f

    private fun norm(v: DoubleArray) = sqrt(v.sumOf { it*it })

    private fun event(c: Int) {
        val bands = arrayOf(c-9..c+9, c-88 until c-28, c+29..c+88)
        val g = DoubleArray(3)
        val a = DoubleArray(3)
        val bias = DoubleArray(3)
        val rotation = Array(2) { DoubleArray(3) }
        val pitchRms = DoubleArray(2)
        gravity.fill(0.0)
        for ((b, band) in bands.withIndex()) {
            var ng = 0
            var na = 0
            for (i in band) {
                if (!clipped(6,i)) {
                    ng++
                    g[b] += gyroSquared[i]
                    if (b==0) {
                        for (j in 0..2) bias[j] += x[j][i]*gyroScale
                    } else {
                        for (j in 0..2) rotation[b-1][j] += x[j][i]*gyroScale-bias[j]
                        val rate = x[0][i]*gyroScale-bias[0]
                        pitchRms[b-1] += rate*rate
                    }
                }
                if (!clipped(9,i)) {
                    na++
                    a[b] += accelError[i]
                    if (b==0) for (j in 0..2) gravity[j] += x[j+3][i]*accelScale
                }
            }
            val length = band.last-band.first+1
            if (min(ng,na)<.8*length) return
            g[b] = sqrt(g[b]/ng)
            a[b] = sqrt(a[b]/na)
            if (b==0) {
                for (j in 0..2) {
                    bias[j] = bias[j]/ng
                    gravity[j] = gravity[j]/na
                }
            } else {
                for (j in 0..2) rotation[b-1][j] *= length/(416.0*ng)
                pitchRms[b-1] = sqrt(pitchRms[b-1]/ng)
            }
        }
        if (g[0]>12 || a[0]>.85 || max(g[1],g[2])<max(3.5,1.4*g[0])) return
        val magnitude = norm(gravity)
        if (magnitude !in .55..1.55) return
        val unit = DoubleArray(3) { gravity[it]/magnitude }
        val pitch = atan2(unit[1],unit[2])
        events.add(doubleArrayOf(*unit,magnitude, sin(pitch),cos(pitch),-rotation[0][0],
            rotation[1][0],*pitchRms,*rotation[0],*rotation[1],norm(rotation[0]),norm(rotation[1]),
            *g,*a,(g[1]+g[2])/(2*max(g[0],.15)),(a[1]+a[2])/(2*max(a[0],.03))))
        for (j in 0..2) samples[0][j] += unit[j]
        // Three bins per phase, including the inner edge for landing and propulsion.
        val starts = intArrayOf(-88,-28, -9,9, 28,88)
        for (phase in 0..2) {
            var lo = c+starts[phase*2]
            val length = starts[phase*2+1]-starts[phase*2]+1
            for (bin in 0..2) {
                val size = length/3 + if (bin<length%3) 1 else 0
                val k = phase*3+bin
                for (i in lo until lo+size) for (axis in 0..1) {
                    for (j in 0..2) samples[1+2*k+axis][j] += x[3*axis+j][i].toDouble()/size
                    if (clipped(6+3*axis,i)) flags[2*k+axis] += 1.0/size
                }
                lo += size
            }
        }
    }

    private fun finish() {
        var src = 0
        for (width in intArrayOf(4,6,8,8)) {
            for (j in 0 until width) {
                val sorted = DoubleArray(count) { events[it][src+j] }.apply { sort() }
                fun quantile(q: Double): Double {
                    val p = q*(count-1)
                    val i = p.toInt()
                    return sorted[i]+(p-i)*(sorted[min(i+1,count-1)]-sorted[i])
                }
                summary[2*src+j] = quantile(.5).toFloat()
                summary[2*src+width+j] = (quantile(.75)-quantile(.25)).toFloat()
            }
            src += width
        }
        for (v in samples) for (j in 0..2) v[j] = v[j]/count
        val magnitude = max(1e-12,norm(samples[0]))
        val g = DoubleArray(3) { samples[0][it]/magnitude }
        fun cross(v: DoubleArray) = doubleArrayOf(g[0]*v[2], g[1]*v[2], -g[1]*v[1]-g[0]*v[0])
        for ((k,v) in samples.withIndex()) {
            val first = cross(v)
            val second = cross(first)
            for (j in 0..2) {
                views[0][3*k+j] = v[j].toFloat()
                val aligned = if (g[2]>1-1e-10) (if (j==0) v[j] else -v[j])
                    else v[j]+first[j]+second[j]/(1-g[2])
                views[1][3*k+j] = aligned.toFloat()
            }
        }
        fun dot(a: DoubleArray,b: DoubleArray) = a[0]*b[0]+a[1]*b[1]+a[2]*b[2]
        for (i in 0..8) {
            val gyro = samples[1+2*i]
            val acc = samples[2+2*i]
            val values = doubleArrayOf(norm(gyro), norm(acc), dot(gyro,g), dot(acc,g), dot(gyro,acc))
            for (j in 0..4) views[2][5*i+j] = values[j].toFloat()
        }
        for (v in views) for (i in flags.indices) v[v.size-18+i] = (flags[i]/count).toFloat()
        clip = (flags.average()/count).toFloat()
    }
}
