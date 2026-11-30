package com.sid_imp.leaf.fastboot

import java.util.Locale

/**
 * Execution strategy governing how Bootloader (fastboot) and userspace Fastbootd transitions
 * are handled during ROM flashing.
 */
enum class FlashModeStrategy(
    val title: String,
    val shortLabel: String,
    val description: String
) {
    AUTO(
        title = "Auto (Smart Probe)",
        shortLabel = "Auto",
        description = "Probes live fastboot/fastbootd capabilities. Stays in Fastbootd when all ROM partitions are supported there, or runs Bootloader -> Fastbootd."
    ),
    TWO_PHASE(
        title = "Bootloader -> Fastbootd",
        shortLabel = "BL -> FD",
        description = "Standard two-phase OPLUS/MTK flow: flashes firmware in Bootloader first, then reboots to Fastbootd for super/my_* partitions."
    ),
    FASTBOOTD_ONLY(
        title = "Fastbootd Only",
        shortLabel = "Fastbootd",
        description = "Never reboots to Bootloader. Flashes logical and fastbootd-exposed images directly, safely skipping bootloader-only partitions like preloader/lk."
    )
}

/**
 * Single source of truth for MediaTek Dimensity + OPLUS (Realme GT Neo 3 / ColorOS / RealmeUI)
 * partition taxonomy, safety guards, and live device classification.
 */
object OplusMtkProfile {

    val CORE_BOOT_STEMS = setOf(
        "boot", "init_boot", "vendor_boot", "vendor_kernel_boot", "dtbo", "recovery"
    )

    val VBMETA_STEMS = setOf(
        "vbmeta", "vbmeta_system", "vbmeta_vendor", "vbmeta_odm"
    )

    val CORE_FLASH_ORDER = listOf(
        "boot", "dtbo", "init_boot", "vendor_boot", "vendor_kernel_boot", "recovery",
        "apusys", "audio_dsp", "cam_vpu1", "cam_vpu2", "cam_vpu3",
        "ccu", "connsys_bt", "connsys_gnss", "connsys_wifi",
        "dpm", "gpueb", "gz", "lk", "lk2", "logo", "splash",
        "mcf_ota", "mcupm", "md1img", "modem", "mvpu_algo",
        "oplusstanvbk", "oplus_sec", "pi_img",
        "scp", "spmfw", "sspm", "tee", "vcp", "preloader"
    )

    val VBMETA_FLASH_ORDER = listOf(
        "vbmeta", "vbmeta_system", "vbmeta_vendor", "vbmeta_odm"
    )

    val FIRMWARE_STEMS = setOf(
        "apusys", "audio_dsp", "cam_vpu1", "cam_vpu2", "cam_vpu3",
        "ccu", "connsys_bt", "connsys_gnss", "connsys_wifi", "dpm",
        "gpueb", "gz", "lk", "lk2", "logo", "mcf_ota", "mcupm",
        "md1img", "modem", "mvpu_algo", "oplusstanvbk", "oplus_sec",
        "pi_img", "scp", "splash", "spmfw", "sspm", "tee", "vcp",
        "preloader", "abl", "xbl", "xbl_config", "xbl_ramdump",
        "tz", "hyp", "aop", "aop_config", "dsp", "bluetooth",
        "qupfw", "devcfg", "keymaster", "uefisecapp", "featenabler",
        "imagefv", "shrm", "cpucp", "spunvm", "storsec", "multiimgoem"
    )

    val AOSP_LOGICAL_STEMS = listOf(
        "odm_dlkm", "odm", "vendor_dlkm", "product", "vendor",
        "system_dlkm", "system_ext", "system"
    )

    val OPLUS_LOGICAL_STEMS = listOf(
        "my_product", "my_stock", "my_heytap", "my_preload",
        "my_bigball", "my_region", "my_manifest", "my_engineering",
        "my_carrier", "my_company", "my_version", "my_custom",
        "special_preload"
    )

    val LOGICAL_FLASH_ORDER = AOSP_LOGICAL_STEMS + OPLUS_LOGICAL_STEMS

    val KNOWN_LOGICAL_STEMS = LOGICAL_FLASH_ORDER.toSet()

    /**
     * Partitions that typically cannot be flashed from userspace fastbootd and require Bootloader fastboot.
     */
    val BOOTLOADER_ONLY_STEMS = setOf(
        "preloader", "lk", "lk2", "xbl", "xbl_config", "abl", "tz", "hyp", "aop", "shrm", "cpucp"
    )

    /**
     * Unslotted physical partitions on OPLUS / MTK layouts when live device probing is unavailable.
     */
    val KNOWN_UNSLOTTED_STEMS = setOf(
        "splash", "oplusstanvbk", "oplus_sec"
    )

    /**
     * Device-unique calibration, IMEI, DRM, FRP, and OPLUS reserve partitions that must NEVER be
     * blindly auto-flashed when scanning a ROM folder or archive.
     */
    val PROTECTED_PARTITIONS = setOf(
        "nvram", "nvdata", "nvcfg", "proinfo", "protect1", "protect2",
        "seccfg", "sec1", "secro", "persist", "persist_bak",
        "ocdt", "cdt", "engineering_cdt",
        "opporeserve1", "opporeserve2", "opporeserve3",
        "oplusreserve1", "oplusreserve2", "oplusreserve3",
        "efuse", "frp", "para", "misc", "metadata", "userdata", "cache",
        "expdb", "flashinfo", "otp", "devinfo", "param",
        "reserve1", "reserve2", "reserve3", "reserve4", "reserve5",
        "pgpt", "gpt_main", "gpt_backup"
    )

    private val GT_NEO_3_IDENTIFIERS = listOf(
        "rmx3560", "rmx3561", "rmx3562", "rmx3563",
        "re54e4", "re879", "op5557", "mt6895", "ossi"
    )

    /**
     * Canonicalizes a filename or partition target into its base stem without slot suffix or extension.
     */
    fun normalizeStem(name: String): String {
        val noExt = name
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringBeforeLast('.')
            .lowercase(Locale.US)
            .trim()
        val stem = noExt.removeSuffix("_a").removeSuffix("_b")
        return when {
            stem == "super_empty" || stem.startsWith("super_empty") || stem.endsWith("_super_empty") -> "super_empty"
            stem == "preloader_raw" ||
                stem == "preloader_ufs" ||
                stem == "preloader_emmc" ||
                stem.startsWith("preloader") -> "preloader"
            stem in setOf("stock_lk", "lk_stock", "patched_lk", "lk_patched") -> "lk"
            else -> stem
        }
    }

    /**
     * Returns true if [nameOrStem] represents a dynamic logical partition inside `super`
     * (AOSP or OPLUS `my_*` / `special_preload`). Never returns true for `"super"` itself.
     */
    fun isKnownLogicalStem(nameOrStem: String): Boolean {
        val clean = normalizeStem(nameOrStem)
        if (clean == "super" || clean == "super_empty" || clean.isBlank()) return false
        return clean in KNOWN_LOGICAL_STEMS || clean.startsWith("my_")
    }

    /**
     * Returns true if [nameOrStem] is an OPLUS-specific logical partition (`my_*` / `special_preload`).
     */
    fun isOplusLogicalStem(nameOrStem: String): Boolean {
        val clean = normalizeStem(nameOrStem)
        return clean in OPLUS_LOGICAL_STEMS || clean.startsWith("my_")
    }

    /**
     * Returns true if [nameOrStem] is a calibration/NVRAM/reserve partition protected from auto-flashing.
     */
    fun isProtectedPartition(nameOrStem: String): Boolean {
        val clean = normalizeStem(nameOrStem)
        if (clean.isBlank()) return false
        return clean in PROTECTED_PARTITIONS ||
            clean.startsWith("opporeserve") ||
            clean.startsWith("oplusreserve") ||
            clean.startsWith("protect") ||
            clean.startsWith("nvram") ||
            clean.startsWith("nvdata") ||
            clean.startsWith("proinfo") ||
            clean.startsWith("seccfg")
    }

    fun isBootloaderOnlyStem(nameOrStem: String): Boolean {
        return normalizeStem(nameOrStem) in BOOTLOADER_ONLY_STEMS
    }

    /**
     * Parses a single `INFO` / `OKAY` line emitted by `fastboot getvar all` into `(key, value)`.
     * Handles both `"partition-size:my_product_a: 0x1000"` and `"is-userspace:yes"` formats.
     */
    fun parseGetvarAllLine(rawLine: String): Pair<String, String>? {
        var line = rawLine.trim()
        if (line.isEmpty()) return null
        if (line.startsWith("INFO") && line.length > 4) {
            line = line.substring(4).trimStart(' ', ':')
        } else if (line.startsWith("info", ignoreCase = true) && line.length > 4 && (line[4] == ' ' || line[4] == ':')) {
            line = line.substring(4).trimStart(' ', ':')
        }
        val colonSpaceIdx = line.indexOf(": ")
        if (colonSpaceIdx > 0) {
            val key = line.substring(0, colonSpaceIdx).trim().lowercase(Locale.US)
            val value = line.substring(colonSpaceIdx + 2).trim()
            return if (key.isNotEmpty()) key to value else null
        }
        val lastColon = line.lastIndexOf(':')
        if (lastColon <= 0) return null
        val key = line.substring(0, lastColon).trim().lowercase(Locale.US)
        val value = line.substring(lastColon + 1).trim()
        return if (key.isNotEmpty() && !key.contains(' ')) key to value else null
    }

    /**
     * Identifies whether the connected device or loaded ROM matches Realme GT Neo 3 / OPLUS MTK.
     */
    fun detectDeviceProfileLabel(
        deviceInfo: DeviceInfo?,
        romStems: Collection<String> = emptyList()
    ): String? {
        val deviceTokens = buildString {
            if (deviceInfo != null) {
                append(deviceInfo.productName).append(' ')
                append(deviceInfo.hardwarePlatform).append(' ')
                append(deviceInfo.bootloaderVersion).append(' ')
                append(deviceInfo.superPartitionName).append(' ')
                deviceInfo.partitionVars.keys.take(40).forEach { append(it).append(' ') }
            }
        }.lowercase(Locale.US)

        val lowerStems = romStems.map { normalizeStem(it) }.toSet()

        val hasGtNeo3Match = GT_NEO_3_IDENTIFIERS.any { deviceTokens.contains(it) }
        val hasOplusSignal = deviceTokens.contains("oplus") ||
            deviceTokens.contains("realme") ||
            deviceTokens.contains("oppo") ||
            deviceTokens.contains("my_product") ||
            deviceTokens.contains("my_stock") ||
            lowerStems.any { isOplusLogicalStem(it) || it == "oplusstanvbk" || it == "oplus_sec" }
        val hasMtkSignal = deviceTokens.contains("mt6") ||
            deviceTokens.contains("mediatek") ||
            deviceTokens.contains("preloader") ||
            deviceTokens.contains("md1img") ||
            deviceTokens.contains("apusys") ||
            lowerStems.any { it in setOf("preloader", "md1img", "apusys", "scp", "sspm", "lk", "dpm", "gpueb") }

        return when {
            hasGtNeo3Match -> "Realme GT Neo 3 • OPLUS MTK"
            hasOplusSignal && hasMtkSignal -> "OPLUS MTK A/B"
            hasOplusSignal -> "OPLUS / Realme"
            hasMtkSignal -> "MediaTek A/B"
            else -> null
        }
    }
}
