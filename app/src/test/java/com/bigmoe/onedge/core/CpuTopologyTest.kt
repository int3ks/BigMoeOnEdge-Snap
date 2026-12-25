package com.bigmoe.onedge.core

import org.junit.Assert.assertEquals
import org.junit.Test

class CpuTopologyTest {
    @Test
    fun defaultIsTheFirstTwoAndTheLastTwoCores() {
        assertEquals(0b11000011L, CpuTopology.defaultMask(8))
        assertEquals(0b110011L, CpuTopology.defaultMask(6))
        assertEquals(0b11011L, CpuTopology.defaultMask(5))
    }

    @Test
    fun smallPhonesUseEveryCore() {
        assertEquals(0b1111L, CpuTopology.defaultMask(4))
        assertEquals(0b1L, CpuTopology.defaultMask(1))
    }

    /** Six performance cores and two prime cores (cpu6, cpu7), as on a Snapdragon 8 Elite. */
    private val freq = List(6) { 3_500_000L } + List(2) { 4_400_000L }

    @Test
    fun heatTakesTheSlowestCoresFirstAndLeavesThePrimeCores() {
        var mask = 0b11001101L // cores 0, 2, 3, 6, 7
        val gone = List(3) { CpuTopology.firstToGo(mask, freq).also { mask = mask and (1L shl it).inv() } }
        assertEquals(listOf(3, 2, 0), gone)
        assertEquals(0b11000000L, mask)
    }

    @Test
    fun unreadableFrequenciesGoByTheCoreNumber() {
        assertEquals(0, CpuTopology.firstToGo(0b11001101L, List(8) { 0L }))
    }

    @Test
    fun noCoreToGiveUpInAnEmptyMask() {
        assertEquals(-1, CpuTopology.firstToGo(0L, freq))
    }
}
