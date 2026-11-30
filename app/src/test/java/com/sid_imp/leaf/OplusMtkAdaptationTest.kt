package com.sid_imp.leaf

import com.sid_imp.leaf.fastboot.FastbootCapabilities
import com.sid_imp.leaf.fastboot.FastbootMode
import com.sid_imp.leaf.fastboot.FastbootSimulatedDevice
import com.sid_imp.leaf.fastboot.FlashModeStrategy
import com.sid_imp.leaf.fastboot.OplusMtkProfile
import com.sid_imp.leaf.script.FlashExecutor
import com.sid_imp.leaf.script.FlashScriptParser
import com.sid_imp.leaf.script.FlashingPhase
import com.sid_imp.leaf.script.PartitionImageSource
import com.sid_imp.leaf.script.RomZipExtractor
import com.sid_imp.leaf.script.TaskType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OplusMtkAdaptationTest {

    @Test
    fun testOplusMyLogicalPartitionsRouteToFastbootdActiveSlotOnly() {
        val images = listOf(
            "boot.img", "dtbo.img", "vbmeta.img", "lk.img", "md1img.img",
            "preloader_raw.img", "splash.img", "oplusstanvbk.img",
            "system.img", "vendor.img", "product.img", "odm.img",
            "my_product.img", "my_stock.img", "my_heytap.img",
            "my_bigball.img", "my_preload.img", "my_region.img", "my_manifest.img",
            "my_custom_vendor.img"
        ).map { PartitionImageSource(it, null, 1024L * 1024L) }

        val tasksBoth = RomZipExtractor.generateSequenceFromImages(
            images = images,
            targetSlot = "both",
            wipeSuper = false
        )

        // Core & firmware go to Bootloader phase
        val lkTargets = tasksBoth.filter { it.partition.startsWith("lk_") }.map { it.partition }
        assertEquals(listOf("lk_a", "lk_b"), lkTargets)
        val md1imgTargets = tasksBoth.filter { it.partition.startsWith("md1img_") }.map { it.partition }
        assertEquals(listOf("md1img_a", "md1img_b"), md1imgTargets)

        // Known unslotted OPLUS partitions stay unslotted even for A+B selection
        val splashTasks = tasksBoth.filter { it.partition.startsWith("splash") }
        assertEquals(1, splashTasks.size)
        assertEquals("splash", splashTasks.first().partition)
        assertEquals(FlashingPhase.FIRMWARE_BOOTLOADER, splashTasks.first().phase)

        val stanvbkTasks = tasksBoth.filter { it.partition.startsWith("oplusstanvbk") }
        assertEquals(1, stanvbkTasks.size)
        assertEquals("oplusstanvbk", stanvbkTasks.first().partition)

        // All my_* partitions MUST be in LOGICAL_DYNAMIC after REBOOT_FASTBOOT on active slot only
        val rebootIdx = tasksBoth.indexOfFirst { it.type == TaskType.REBOOT_FASTBOOT }
        assertTrue(rebootIdx >= 0)

        val oplusLogicalTasks = tasksBoth.filter {
            it.type == TaskType.FLASH && OplusMtkProfile.isOplusLogicalStem(it.partition)
        }
        assertEquals(8, oplusLogicalTasks.size)
        assertTrue(oplusLogicalTasks.all { it.phase == FlashingPhase.LOGICAL_DYNAMIC })
        assertTrue(oplusLogicalTasks.all { it.partition.endsWith("_a") })
        assertFalse(oplusLogicalTasks.any { it.partition.endsWith("_b") })
        assertTrue(oplusLogicalTasks.all { tasksBoth.indexOf(it) > rebootIdx })
        assertTrue(FlashExecutor.isLogicalPartitionTarget("my_bigball_a"))
        assertTrue(FlashExecutor.isLogicalPartitionTarget("my_custom_vendor"))
        assertFalse("monolithic super must never be marked as logical sub-partition", FlashExecutor.isLogicalPartitionTarget("super"))
    }

    @Test
    fun testProtectedMtkOplusPartitionsExcludedFromAutoFlash() {
        val images = listOf(
            "boot.img", "dtbo.img", "system.img",
            "nvram.bin", "nvdata.img", "proinfo.bin", "protect1.img", "protect2.img",
            "seccfg.img", "persist.img", "ocdt.img", "cdt.bin", "opporeserve2.img"
        ).map { PartitionImageSource(it, null, 512L * 1024L) }

        val tasks = RomZipExtractor.generateSequenceFromImages(images, targetSlot = "a")
        val flashedStems = tasks
            .filter { it.type == TaskType.FLASH }
            .map { FlashScriptParser.normalizePartitionStem(it.partition) }
            .toSet()

        assertTrue("boot" in flashedStems)
        assertTrue("dtbo" in flashedStems)
        assertTrue("system" in flashedStems)

        for (protectedStem in listOf("nvram", "nvdata", "proinfo", "protect1", "protect2", "seccfg", "persist", "ocdt", "cdt", "opporeserve2")) {
            assertFalse("$protectedStem must not be auto-flashed", protectedStem in flashedStems)
        }

        val inventory = RomZipExtractor.buildExtractedPartitionInventory(images, tasks)
        val nvramItem = inventory.first { it.stem == "nvram" }
        assertEquals("Protected", nvramItem.category)
        assertFalse(nvramItem.isIncludedInFlashPlan)
        assertEquals("Safety Guard", nvramItem.phaseLabel)
    }

    @Test
    fun testGetvarAllParsingAndDeviceProbeForRealmeGtNeo3() = runBlocking {
        assertEquals("partition-size:my_product_a" to "0x40000000", OplusMtkProfile.parseGetvarAllLine("partition-size:my_product_a: 0x40000000"))
        assertEquals("is-logical:my_stock_a" to "yes", OplusMtkProfile.parseGetvarAllLine("INFOis-logical:my_stock_a: yes"))
        assertEquals("has-slot:splash" to "no", OplusMtkProfile.parseGetvarAllLine("has-slot:splash:no"))
        assertNull(OplusMtkProfile.parseGetvarAllLine("   "))

        val sim = FastbootSimulatedDevice(
            hasDynamicPartitions = true,
            isOplusMtk = true,
            maxDownloadSizeBytes = 32L * 1024 * 1024
        )
        val blProbe = FastbootCapabilities.probeDevice(sim)
        assertEquals(FastbootMode.BOOTLOADER, blProbe.mode)
        assertEquals(true, blProbe.supportsDynamicPartitions)
        assertEquals(32L * 1024 * 1024, blProbe.maxDownloadSize)
        assertEquals(false, blProbe.hasSlot("splash"))
        assertEquals(true, blProbe.hasSlot("boot"))
        assertTrue(blProbe.isExposedPartition("lk_a"))
        assertTrue(blProbe.isExposedPartition("md1img_a"))

        sim.simulateRebootToFastbootd()
        val fdProbe = FastbootCapabilities.probeDevice(sim)
        assertEquals(FastbootMode.FASTBOOTD, fdProbe.mode)
        assertEquals(true, fdProbe.isLogical("my_product_a"))
        assertTrue("my_bigball_b" in fdProbe.logicalPartitions)
        assertTrue(fdProbe.isExposedPartition("boot_a"))
        assertFalse(fdProbe.isExposedPartition("lk_a"))

        val info = sim.fetchDeviceInfo()
        assertEquals("Realme GT Neo 3 • OPLUS MTK", OplusMtkProfile.detectDeviceProfileLabel(info))
        sim.close()
    }

    @Test
    fun testScriptParserHandlesOplusMyPartitionsAndExtraFlags() {
        val script = """
            fastboot --force --skip-reboot flash boot_a boot.img
            fastboot flash md1img_a md1img.img
            fastboot reboot fastboot
            fastboot flash my_product_a my_product.img
            fastboot flash my_bigball_a my_bigball.img
            fastboot reboot
        """.trimIndent()

        val tasks = FlashScriptParser.parseScript(script)
        assertEquals(6, tasks.size)
        assertEquals("boot_a", tasks[0].partition)
        assertEquals("boot.img", tasks[0].fileName)
        assertEquals("md1img_a", tasks[1].partition)
        assertEquals("my_product_a", tasks[3].partition)
        assertEquals(FlashingPhase.LOGICAL_DYNAMIC, tasks[3].phase)
        assertEquals("my_bigball_a", tasks[4].partition)
        assertEquals(FlashingPhase.LOGICAL_DYNAMIC, tasks[4].phase)

        // Even without explicit reboot fastboot line, my_* classifies as LOGICAL_DYNAMIC
        val noRebootScript = """
            fastboot flash boot_a boot.img
            fastboot flash my_stock_a my_stock.img
        """.trimIndent()
        val noRebootTasks = FlashScriptParser.parseScript(noRebootScript)
        assertEquals(FlashingPhase.FIRMWARE_BOOTLOADER, noRebootTasks[0].phase)
        assertEquals(FlashingPhase.LOGICAL_DYNAMIC, noRebootTasks[1].phase)
        assertTrue(FlashExecutor.requiresFastbootd(noRebootTasks))
        assertEquals(3, FlashModeStrategy.entries.size)
    }
}
