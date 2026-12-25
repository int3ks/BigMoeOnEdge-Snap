package com.bigmoe.onedge.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which engine library is loaded hangs on this: the i8mm one crashes on a CPU without the feature. */
class CpuFeatureTest {
    private val with = "Features\t: fp asimd aes fphp asimdhp asimddp i8mm bf16"
    private val without = "Features\t: fp asimd aes fphp asimdhp asimddp"

    @Test
    fun everyCoreMustReportIt() {
        assertTrue(cpuHasI8mm("processor\t: 0\n$with\nprocessor\t: 1\n$with\n"))
        assertFalse(cpuHasI8mm("processor\t: 0\n$with\nprocessor\t: 1\n$without\n"))
        assertFalse(cpuHasI8mm("processor\t: 0\n$without\n"))
    }

    @Test
    fun unknownCpuGetsThePlainEngine() {
        assertFalse(cpuHasI8mm(""))
        assertFalse(cpuHasI8mm("Hardware\t: something with i8mm in its name\n"))
        assertFalse(cpuHasI8mm("Features\t: svei8mm\n"))
    }
}
