package com.sid_imp.leaf.fastboot

import kotlinx.coroutines.CancellationException
import java.util.Locale

data class FastbootPartitionProbe(
    val mode: FastbootMode,
    val allVars: Map<String, String> = emptyMap(),
    val supportsDynamicPartitions: Boolean? = null,
    val superPartitionName: String? = null,
    val activeSlot: String? = null,
    val maxDownloadSize: Long = 0L,
    val logicalPartitions: Set<String> = emptySet(),
    val physicalPartitions: Set<String> = emptySet(),
    val hasSlotMap: Map<String, Boolean> = emptyMap(),
    val partitionSizes: Map<String, Long> = emptyMap()
) {
    val hasProbeData: Boolean
        get() = allVars.isNotEmpty()

    fun hasSlot(stemOrPartition: String): Boolean? {
        val raw = stemOrPartition.lowercase(Locale.US).trim()
        val stem = OplusMtkProfile.normalizeStem(raw)
        return hasSlotMap[raw]
            ?: hasSlotMap[raw.removeSuffix("_a").removeSuffix("_b")]
            ?: hasSlotMap[stem]
    }

    fun isLogical(partitionOrStem: String): Boolean? {
        val low = partitionOrStem.lowercase(Locale.US).trim()
        val stem = OplusMtkProfile.normalizeStem(low)
        if (low in logicalPartitions || "${stem}_a" in logicalPartitions || "${stem}_b" in logicalPartitions || stem in logicalPartitions) {
            return true
        }
        if (low in physicalPartitions || "${stem}_a" in physicalPartitions || "${stem}_b" in physicalPartitions || stem in physicalPartitions) {
            return false
        }
        val logicalVar = allVars["is-logical:$low"] ?: allVars["is-logical:$stem"]
        if (logicalVar != null) {
            return logicalVar.equals("yes", true) || logicalVar.equals("true", true) || logicalVar == "1"
        }
        return null
    }

    fun isExposedPartition(partitionOrStem: String, preferredSlot: String? = activeSlot): Boolean {
        if (allVars.isEmpty()) return false
        val low = partitionOrStem.lowercase(Locale.US).trim()
        val stem = OplusMtkProfile.normalizeStem(low)
        val slot = preferredSlot?.lowercase(Locale.US)?.takeIf { it == "a" || it == "b" }
        val candidates = buildSet {
            add(low)
            add(stem)
            if (slot != null) add("${stem}_$slot")
            add("${stem}_a")
            add("${stem}_b")
            if (stem == "preloader") {
                add("preloader_raw")
                add("preloader1")
            }
        }
        return candidates.any { c ->
            c in logicalPartitions ||
                c in physicalPartitions ||
                c in partitionSizes ||
                allVars.containsKey("partition-size:$c") ||
                allVars.containsKey("partition-type:$c") ||
                allVars.containsKey("is-logical:$c")
        }
    }
}

/**
 * Capability probes that can be safely run while the device is still in the bootloader or fastbootd.
 *
 * Devices with Android dynamic partitions expose a `super` partition and can boot into
 * userspace fastboot (fastbootd). Older/legacy devices keep `system`, `vendor`, etc. as
 * physical partitions and flash those directly from the bootloader.
 */
object FastbootCapabilities {

    private val SUPER_PARTITION_PROBES = listOf(
        "partition-size:super",
        "partition-type:super"
    )

    private val PHYSICAL_SYSTEM_TYPE_PROBES = listOf(
        "partition-type:system",
        "partition-type:system_a"
    )

    private val PHYSICAL_SYSTEM_SIZE_PROBES = listOf(
        "partition-size:system",
        "partition-size:system_a"
    )

    /**
     * Collects live partition & capability variables via a single `getvar:all` query,
     * falling back gracefully when a bootloader omits `getvar:all`.
     */
    suspend fun probeDevice(device: FastbootDevice): FastbootPartitionProbe {
        val vars = try {
            device.getAllVariables()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyMap()
        }

        val logical = linkedSetOf<String>()
        val physical = linkedSetOf<String>()
        val hasSlotMap = linkedMapOf<String, Boolean>()
        val sizes = linkedMapOf<String, Long>()
        val seenPartitionNames = linkedSetOf<String>()

        for ((rawKey, rawVal) in vars) {
            val key = rawKey.lowercase(Locale.US).trim()
            val value = rawVal.trim()
            when {
                key.startsWith("is-logical:") -> {
                    val part = key.removePrefix("is-logical:")
                    seenPartitionNames.add(part)
                    if (value.equals("yes", true) || value.equals("true", true) || value == "1") {
                        logical.add(part)
                    } else if (value.equals("no", true) || value.equals("false", true) || value == "0") {
                        physical.add(part)
                    }
                }
                key.startsWith("has-slot:") -> {
                    val stem = key.removePrefix("has-slot:")
                    if (value.equals("yes", true) || value.equals("true", true) || value == "1") {
                        hasSlotMap[stem] = true
                    } else if (value.equals("no", true) || value.equals("false", true) || value == "0") {
                        hasSlotMap[stem] = false
                    }
                }
                key.startsWith("partition-size:") -> {
                    val part = key.removePrefix("partition-size:")
                    seenPartitionNames.add(part)
                    parseHexOrDecSize(value)?.let { sz ->
                        if (sz >= 0L) sizes[part] = sz
                    }
                }
                key.startsWith("partition-type:") -> {
                    val part = key.removePrefix("partition-type:")
                    if (value.isNotBlank()) seenPartitionNames.add(part)
                }
            }
        }

        // Infer slot presence and logical/physical sets for partitions exposed without explicit is-logical/has-slot lines
        for (part in seenPartitionNames) {
            if (part !in logical && part !in physical) {
                if (OplusMtkProfile.isKnownLogicalStem(part)) {
                    logical.add(part)
                } else {
                    physical.add(part)
                }
            }
            if (part != "super") {
                if (part.endsWith("_a") || part.endsWith("_b")) {
                    val unslotted = part.removeSuffix("_a").removeSuffix("_b")
                    hasSlotMap.putIfAbsent(unslotted, true)
                } else if (!seenPartitionNames.contains("${part}_a") && !seenPartitionNames.contains("${part}_b")) {
                    hasSlotMap.putIfAbsent(part, false)
                }
            }
        }

        val superName = vars["super-partition-name"]?.takeIf { it.isNotBlank() }
        val activeSlot = vars["current-slot"]
            ?.lowercase(Locale.US)
            ?.removePrefix("_")
            ?.takeIf { it == "a" || it == "b" }
        val maxDownload = vars["max-download-size"]?.let { parseHexOrDecSize(it) } ?: 0L

        val dynamicSupport = when {
            device.currentMode == FastbootMode.FASTBOOTD -> true
            vars["is-userspace"].equals("yes", true) -> true
            superName != null -> true
            vars["partition-size:super"]?.isNotBlank() == true -> true
            vars["partition-type:super"]?.isNotBlank() == true -> true
            logical.isNotEmpty() -> true
            vars.isNotEmpty() && (vars["partition-type:system"]?.isNotBlank() == true ||
                vars["partition-type:system_a"]?.isNotBlank() == true ||
                parsePositiveSize(vars["partition-size:system"]) ||
                parsePositiveSize(vars["partition-size:system_a"])) -> false
            else -> supportsDynamicPartitions(device)
        }

        return FastbootPartitionProbe(
            mode = device.currentMode,
            allVars = vars,
            supportsDynamicPartitions = dynamicSupport,
            superPartitionName = superName,
            activeSlot = activeSlot,
            maxDownloadSize = maxDownload,
            logicalPartitions = logical,
            physicalPartitions = physical,
            hasSlotMap = hasSlotMap,
            partitionSizes = sizes
        )
    }

    /**
     * Detects whether the connected device needs (and supports) fastbootd for logical
     * partitions.
     *
     * @return `true` when a dynamic `super` partition or fastbootd is available,
     *         `false` when physical system partitions were found (legacy layout), or
     *         `null` when the bootloader did not answer any capability probe.
     */
    suspend fun supportsDynamicPartitions(device: FastbootDevice): Boolean? {
        try {
            if (device.currentMode == FastbootMode.FASTBOOTD) return true

            val userspace = device.getVariable("is-userspace")
            if (userspace.equals("yes", ignoreCase = true)) return true

            // Strongest positive signal: the bootloader exposes the super partition name.
            if (device.getVariable("super-partition-name")?.isNotBlank() == true) return true

            // Some bootloaders omit super-partition-name but still expose the super partition itself.
            for (probe in SUPER_PARTITION_PROBES) {
                if (device.getVariable(probe)?.isNotBlank() == true) return true
            }

            // Logical partitions inside super are not addressable from the bootloader, so a
            // readable physical system partition means the legacy bootloader path applies.
            for (probe in PHYSICAL_SYSTEM_TYPE_PROBES) {
                if (device.getVariable(probe)?.isNotBlank() == true) return false
            }
            for (probe in PHYSICAL_SYSTEM_SIZE_PROBES) {
                if (parsePositiveSize(device.getVariable(probe))) return false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Treat USB hiccups as unknown so the existing fastbootd flow can still try.
        }
        return null
    }

    private fun parseHexOrDecSize(raw: String?): Long? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        return if (value.startsWith("0x", ignoreCase = true)) {
            value.substring(2).toLongOrNull(16)
        } else {
            value.toLongOrNull()
        }
    }

    private fun parsePositiveSize(raw: String?): Boolean {
        val size = parseHexOrDecSize(raw)
        return size != null && size > 0L
    }
}
