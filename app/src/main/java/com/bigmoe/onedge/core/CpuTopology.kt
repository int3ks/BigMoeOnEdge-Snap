package com.bigmoe.onedge.core

import java.io.File

/**
 * The phone's CPU cores, and the default core choice for the engine's threads: the first two and the last two cores
 * (on a Snapdragon 8 Elite Gen 5: cpu0, cpu1 and the two prime cores cpu6, cpu7). A stored mask of 0 means that
 * default, so a fresh install and "Reset to default" behave the same.
 */
object CpuTopology {
    /** Number of CPU cores as the kernel counts them (cpu0 ... cpuN-1). */
    val coreCount: Int by lazy {
        File("/sys/devices/system/cpu").listFiles { f -> f.isDirectory && f.name.matches(Regex("cpu\\d+")) }?.size
            ?.takeIf { it > 0 } ?: Runtime.getRuntime().availableProcessors()
    }

    /** Bit i = cpu i: the first two and the last two cores (all of them on a phone with four or fewer). */
    fun defaultMask(cores: Int = coreCount): Long {
        val n = cores.coerceIn(1, 64)
        if (n <= 4) return (1L shl n) - 1
        return 0b11L or (0b11L shl (n - 2))
    }

    /** The mask the engine uses: the stored one, or the default when none is stored. */
    fun effective(mask: Long): Long = if (mask != 0L) mask else defaultMask()

    /** Highest frequency of each core in kHz (0 when unreadable), index = cpu number. */
    fun maxFreqKhz(): List<Long> = (0 until coreCount).map { i ->
        runCatching { File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrDefault(0L)
    }

    /**
     * [cores] from the slowest to the fastest; equal cores: the highest number first. Where Android does not let the
     * app read the frequencies ([freq] all 0) the number decides: phones number their fast cores last.
     */
    private fun slowestFirst(cores: List<Int>, freq: List<Long>): List<Int> =
        if (freq.none { it > 0L }) cores.sorted()
        else cores.sortedWith(compareBy<Int> { freq.getOrElse(it) { 0L } }.thenByDescending { it })

    /** The cores in [allowed] (0 = all), fastest first; equal cores in their numbering order. */
    fun fastestFirst(allowed: Long, freq: List<Long> = maxFreqKhz()): List<Int> =
        slowestFirst((0 until coreCount).filter { allowed == 0L || (allowed shr it) and 1L == 1L }, freq).reversed()

    /**
     * The core of [mask] to give up first when the device throttles: the slowest one, so the prime cores keep decoding
     * (8.19 gave those up first: two performance cores alone decoded slower and the device got no cooler).
     * -1 for an empty mask.
     */
    fun firstToGo(mask: Long, freq: List<Long> = maxFreqKhz()): Int =
        slowestFirst((0 until 64).filter { (mask shr it) and 1L == 1L }, freq).firstOrNull() ?: -1
}
