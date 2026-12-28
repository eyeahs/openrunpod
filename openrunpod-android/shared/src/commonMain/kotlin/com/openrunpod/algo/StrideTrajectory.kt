package com.openrunpod.algo

import kotlin.math.hypot

/** Belt-relative trajectory in meters. Align horizontal stride displacement with +x. Heading is arbitrary. */
data class StrideTrajectory(
    val stride: Stride,
    val points: List<Vec3>,
) {
    /** Foot travel in the vertical direction after removing belt slope. Torso oscillation is a separate metric. */
    val footVerticalExcursionM: Double get() {
        val end = points.last()
        val heights = points.map { it.z - if (end.x > 1e-9) end.z * it.x / end.x else 0.0 }
        return (heights.maxOrNull() ?: 0.0) - (heights.minOrNull() ?: 0.0)
    }

    val footVerticalRatioPct: Double get() = footVerticalExcursionM / (stride.lengthM / 2.0) * 100.0

    companion object {
        internal fun aligned(
            stride: Stride,
            points: List<Vec3>,
        ): StrideTrajectory {
            val end = points.last()
            val horizontal = hypot(end.x, end.y)
            val forwardX = if (horizontal > 1e-9) end.x / horizontal else 1.0
            val forwardY = if (horizontal > 1e-9) end.y / horizontal else 0.0
            return StrideTrajectory(
                stride,
                points.map { Vec3(it.x * forwardX + it.y * forwardY, -it.x * forwardY + it.y * forwardX, it.z) },
            )
        }
    }
}

data class StridePlotBounds(
    val minX: Double = -0.10,
    val maxX: Double = 1.00,
    val minZ: Double = -0.10,
    val maxZ: Double = 0.30,
)

/** Bound both stride and point counts for display. Mutate only on the pipeline thread. */
class TrajectoryHistory {
    var snapshot: List<StrideTrajectory> = emptyList()
        private set
    var plotBounds = StridePlotBounds()
        private set

    fun add(trajectory: StrideTrajectory) {
        val source = trajectory.points
        if (source.isNotEmpty()) {
            plotBounds = StridePlotBounds(
                minX = minOf(plotBounds.minX, source.minOf { it.x }),
                maxX = maxOf(plotBounds.maxX, source.maxOf { it.x }),
                minZ = minOf(plotBounds.minZ, source.minOf { it.z }),
                maxZ = maxOf(plotBounds.maxZ, source.maxOf { it.z }),
            )
        }
        val count = minOf(source.size, MAX_POINTS)
        val points = if (count < 2) source else List(count) { source[it * (source.size - 1) / (count - 1)] }
        snapshot = (snapshot + trajectory.copy(points = points)).takeLast(MAX_STRIDES)
    }

    fun clear(resetScale: Boolean = true) {
        snapshot = emptyList()
        if (resetScale) plotBounds = StridePlotBounds()
    }

    companion object {
        const val MAX_STRIDES = 8
        const val MAX_POINTS = 96
    }
}
