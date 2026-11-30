package com.sid_imp.leaf.script

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.sid_imp.leaf.fastboot.*
import com.sid_imp.leaf.util.LeafLogger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

enum class FlashExecutionState {
    IDLE,
    RUNNING,
    WAITING_FOR_RECONNECT,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class ExecutionProgress(
    val currentStep: Int = 0,
    val totalSteps: Int = 0,
    val currentTaskName: String = "",
    val stepPercent: Int = 0,
    val overallPercent: Int = 0,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val transferSpeedMbPerSec: Double = 0.0,
    val state: FlashExecutionState = FlashExecutionState.IDLE,
    val statusMessage: String = "Ready"
)

class FlashExecutor(
    private val context: Context,
    private val usbManager: FastbootUsbManager
) {

    private data class ResolvedSource(
        val sizeBytes: Long,
        val openStream: () -> InputStream?
    )

    private val _progressFlow = MutableStateFlow(ExecutionProgress())
    val progressFlow: StateFlow<ExecutionProgress> = _progressFlow.asStateFlow()

    private val _logFlow = MutableStateFlow<List<String>>(emptyList())
    val logFlow: StateFlow<List<String>> = _logFlow.asStateFlow()

    private val logLock = Any()
    private var executionJob: Job? = null
    @Volatile private var isPaused = false
    @Volatile private var isCancelled = false

    companion object {
        private const val MAX_LOG_LINES = 5000
        private const val PROGRESS_EMIT_INTERVAL_MS = 65L
        fun isLogicalPartitionTarget(target: String): Boolean {
            return OplusMtkProfile.isKnownLogicalStem(target)
        }

        fun requiresFastbootd(tasks: List<FlashTask>): Boolean = tasks.any {
            it.type == TaskType.REBOOT_FASTBOOT ||
                it.phase == FlashingPhase.LOGICAL_DYNAMIC ||
                it.type == TaskType.DELETE_LOGICAL ||
                it.type == TaskType.CREATE_LOGICAL ||
                it.type == TaskType.RESIZE_LOGICAL ||
                (it.type == TaskType.FLASH && isLogicalPartitionTarget(it.partition))
        }

        /**
         * Legacy devices (physical system/vendor, no super partition) have no fastbootd.
         * Their logical-looking partitions are flashed directly from the bootloader.
         */
        fun applyLegacyBootloaderLayout(tasks: List<FlashTask>) {
            for (task in tasks) {
                if (task.phase == FlashingPhase.LOGICAL_DYNAMIC) {
                    task.phase = FlashingPhase.FIRMWARE_BOOTLOADER
                }
            }
        }
    }

    private val fileResolverMap = ConcurrentHashMap<String, Uri>()

    fun setFileMap(map: Map<String, Uri>) {
        fileResolverMap.clear()
        fileResolverMap.putAll(map)
    }

    fun addLog(message: String) {
        val clean = message
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return
        LeafLogger.log(clean)
        synchronized(logLock) {
            val current = _logFlow.value
            if (current.lastOrNull() == clean) return
            val trimmed = if (current.size >= MAX_LOG_LINES) current.drop(current.size - (MAX_LOG_LINES - 1)) else current
            _logFlow.value = trimmed + clean
        }
    }

    fun clearLogs() {
        synchronized(logLock) {
            _logFlow.value = emptyList()
        }
    }

    fun resetProgress() {
        val currentState = _progressFlow.value.state
        if (currentState != FlashExecutionState.RUNNING &&
            currentState != FlashExecutionState.WAITING_FOR_RECONNECT &&
            currentState != FlashExecutionState.PAUSED) {
            _progressFlow.value = ExecutionProgress()
        }
    }

    fun cancel() {
        isCancelled = true
        executionJob?.cancel()
        _progressFlow.value = _progressFlow.value.copy(
            state = FlashExecutionState.CANCELLED,
            statusMessage = "Flash cancelled"
        )
        addLog("✗ Flash cancelled")
    }

    fun pause() {
        isPaused = true
        _progressFlow.value = _progressFlow.value.copy(
            state = FlashExecutionState.PAUSED,
            statusMessage = "Paused"
        )
        addLog("Flashing paused")
    }

    fun resume() {
        isPaused = false
        _progressFlow.value = _progressFlow.value.copy(
            state = FlashExecutionState.RUNNING,
            statusMessage = "Resuming..."
        )
        addLog("Flashing resumed")
    }

    private suspend fun deleteOppositeSlotLogicalPartitions(
        device: FastbootDevice,
        oppSlot: String,
        probe: FastbootPartitionProbe
    ) {
        val targets = linkedSetOf<String>()
        for (stem in OplusMtkProfile.KNOWN_LOGICAL_STEMS) {
            targets.add("${stem}_$oppSlot")
        }
        for (livePart in probe.logicalPartitions) {
            if (livePart.endsWith("_$oppSlot", ignoreCase = true)) {
                targets.add(livePart.lowercase())
            }
        }
        for (part in targets) {
            device.sendCommand("delete-logical-partition:$part")
        }
    }

    private suspend fun preResetLogicalPartitions(
        device: FastbootDevice,
        tasks: List<FlashTask>,
        activeSlot: String,
        probe: FastbootPartitionProbe
    ) {
        val oppSlot = if (activeSlot == "a") "b" else "a"
        device.sendCommand("snapshot-update:cancel")

        deleteOppositeSlotLogicalPartitions(device, oppSlot, probe)

        val scriptLogicalStems = tasks.asSequence()
            .filter {
                it.type == TaskType.FLASH &&
                    !FlashScriptParser.isWipeSuperTask(it) &&
                    !it.partition.equals("super", ignoreCase = true) &&
                    (it.phase == FlashingPhase.LOGICAL_DYNAMIC ||
                        isLogicalPartitionTarget(it.partition.ifBlank { it.fileName }))
            }
            .map { FlashScriptParser.normalizePartitionStem(it.partition.ifBlank { it.fileName }) }
            .filter { it.isNotBlank() && it != "super" && it != "super_empty" }
            .distinct()
            .toSet()

        // Remove stale logical partitions on the active slot (e.g. OPLUS my_* when switching to AOSP)
        for (livePart in probe.logicalPartitions) {
            val low = livePart.lowercase()
            if (low.endsWith("_$activeSlot")) {
                val liveStem = FlashScriptParser.normalizePartitionStem(low)
                if (liveStem !in scriptLogicalStems) {
                    device.sendCommand("delete-logical-partition:$low")
                }
            }
        }

        for (stem in scriptLogicalStems) {
            val target = "${stem}_$activeSlot"
            val r = device.sendCommand("resize-logical-partition:$target:0")
            if (!r.isSuccess) {
                val p = r.payload.lowercase()
                if (p.contains("not found") || p.contains("does not exist") || p.contains("no such")) {
                    device.sendCommand("create-logical-partition:$target:0")
                }
            }
        }
    }

    private suspend fun resizeOrCreateLogicalPartition(
        device: FastbootDevice,
        partition: String,
        targetSize: Long,
        probe: FastbootPartitionProbe
    ): FastbootResponse {
        var resizeResp = device.sendCommand("resize-logical-partition:$partition:$targetSize")
        if (resizeResp.isSuccess) return resizeResp

        val oppSlot = if (partition.endsWith("_a", ignoreCase = true)) "b" else "a"
        val payload = resizeResp.payload.lowercase()
        return when {
            payload.contains("lock") || payload.contains("not allowed") -> resizeResp
            payload.contains("not found") ||
                payload.contains("does not exist") ||
                payload.contains("no such") ||
                payload.contains("unknown partition") ||
                payload.contains("failed to find") -> {
                var createResp = device.sendCommand("create-logical-partition:$partition:$targetSize")
                if (!createResp.isSuccess) {
                    val cPayload = createResp.payload.lowercase()
                    if (cPayload.contains("no space") || cPayload.contains("not enough space")) {
                        deleteOppositeSlotLogicalPartitions(device, oppSlot, probe)
                        createResp = device.sendCommand("create-logical-partition:$partition:$targetSize")
                    }
                }
                createResp
            }
            payload.contains("no space") || payload.contains("not enough space") -> {
                deleteOppositeSlotLogicalPartitions(device, oppSlot, probe)
                resizeResp = device.sendCommand("resize-logical-partition:$partition:$targetSize")
                if (!resizeResp.isSuccess) {
                    device.sendCommand("delete-logical-partition:$partition")
                    resizeResp = device.sendCommand("create-logical-partition:$partition:$targetSize")
                }
                resizeResp
            }
            else -> resizeResp
        }
    }

    fun executeTasks(
        tasks: List<FlashTask>,
        scope: CoroutineScope,
        strategy: FlashModeStrategy = FlashModeStrategy.AUTO,
        onComplete: (Boolean) -> Unit = {}
    ) {
        if (tasks.isEmpty()) {
            addLog("No tasks queued")
            return
        }
        if (executionJob?.isActive == true) {
            return
        }

        isCancelled = false
        isPaused = false

        executionJob = scope.launch(Dispatchers.IO) {
            val initialDevice = usbManager.deviceFlow.value
            val initialMode = usbManager.modeFlow.value
            if (initialDevice == null || !initialDevice.isConnected || !initialMode.isBootloaderOrFastbootd) {
                addLog("✗ Bootloader or Fastbootd not detected")
                _progressFlow.value = _progressFlow.value.copy(
                    state = FlashExecutionState.FAILED,
                    statusMessage = "Bootloader or Fastbootd required"
                )
                onComplete(false)
                return@launch
            }
            var activeDevice: FastbootDevice = initialDevice
            var currentProbe = FastbootCapabilities.probeDevice(activeDevice)

            val romStems = tasks.asSequence()
                .filter { it.type == TaskType.FLASH && !FlashScriptParser.isWipeSuperTask(it) }
                .map { FlashScriptParser.normalizePartitionStem(it.partition.ifBlank { it.fileName }) }
                .toList()
            val profileLabel = OplusMtkProfile.detectDeviceProfileLabel(usbManager.deviceInfoFlow.value, romStems)
            if (profileLabel != null) {
                addLog("Profile: $profileLabel • Mode Strategy: ${strategy.shortLabel}")
            }

            val firmwareFlashTasks = tasks.filter {
                it.phase == FlashingPhase.FIRMWARE_BOOTLOADER && it.type == TaskType.FLASH
            }
            val hasBootloaderPhaseFlash = firmwareFlashTasks.isNotEmpty()
            var stayInFastbootdSession = false

            if (initialMode == FastbootMode.FASTBOOTD && hasBootloaderPhaseFlash) {
                when (strategy) {
                    FlashModeStrategy.FASTBOOTD_ONLY -> {
                        stayInFastbootdSession = true
                        addLog("Fastbootd Only mode — staying in Fastbootd (skipping Bootloader reboot)")
                    }
                    FlashModeStrategy.AUTO -> {
                        val allExposedInFastbootd = currentProbe.hasProbeData && firmwareFlashTasks.all { ft ->
                            val stem = FlashScriptParser.normalizePartitionStem(ft.partition.ifBlank { ft.fileName })
                            !OplusMtkProfile.isBootloaderOnlyStem(stem) &&
                                currentProbe.isExposedPartition(ft.partition.ifBlank { stem }, currentProbe.activeSlot)
                        }
                        if (allExposedInFastbootd) {
                            stayInFastbootdSession = true
                            addLog("✓ Fastbootd supports all queued images — staying in Fastbootd")
                        }
                    }
                    FlashModeStrategy.TWO_PHASE -> Unit
                }

                if (!stayInFastbootdSession) {
                    addLog("Rebooting Fastbootd -> Bootloader...")
                    _progressFlow.value = _progressFlow.value.copy(
                        state = FlashExecutionState.WAITING_FOR_RECONNECT,
                        statusMessage = "Switching to Bootloader..."
                    )
                    activeDevice.reboot("bootloader")
                    val blDev = usbManager.waitForReconnection(
                        expectedMode = FastbootMode.BOOTLOADER,
                        onStatusUpdate = { status ->
                            _progressFlow.value = _progressFlow.value.copy(statusMessage = status)
                        }
                    )
                    if (blDev == null) {
                        addLog("✗ Bootloader reconnect timed out (if OPLUS/Realme bootloader is restricted, switch to Fastbootd Only)")
                        _progressFlow.value = _progressFlow.value.copy(
                            state = FlashExecutionState.FAILED,
                            statusMessage = "Bootloader reconnect failed"
                        )
                        onComplete(false)
                        return@launch
                    }
                    activeDevice = blDev
                    currentProbe = FastbootCapabilities.probeDevice(activeDevice)
                    addLog("✓ Connected to Bootloader")
                }
            }

            var liveSlotCache: String? = (currentProbe.activeSlot
                ?: usbManager.deviceInfoFlow.value?.currentSlot)
                ?.takeIf { it.equals("a", true) || it.equals("b", true) }
                ?.lowercase()

            val flashCount = FlashScriptParser.countUniquePartitions(tasks).takeIf { it > 0 } ?: tasks.size
            addLog("Flashing $flashCount partitions...")

            // Legacy devices keep system/vendor as physical partitions and have no fastbootd.
            // Detect that early so we never send "reboot fastboot" (which lands in recovery on
            // those bootloaders) and flash their partitions directly from the bootloader.
            val fastbootdSupported = if (!requiresFastbootd(tasks) ||
                activeDevice.currentMode == FastbootMode.FASTBOOTD
            ) {
                true
            } else {
                val detected = currentProbe.supportsDynamicPartitions
                    ?: FastbootCapabilities.supportsDynamicPartitions(activeDevice)
                if (detected == false) {
                    addLog("Legacy partition layout detected — flashing in bootloader (no fastbootd)")
                    applyLegacyBootloaderLayout(tasks)
                }
                detected != false
            }

            _progressFlow.value = ExecutionProgress(
                currentStep = 0,
                totalSteps = tasks.size,
                state = FlashExecutionState.RUNNING,
                statusMessage = "Starting flash..."
            )

            var success = true
            var logicalPartitionsPreResetDone = false
            val flashedUnslottedStems = mutableSetOf<String>()

            for (index in tasks.indices) {
                if (isCancelled) {
                    addLog("✗ Flash cancelled")
                    success = false
                    break
                }

                while (isPaused) {
                    delay(250)
                    if (isCancelled) break
                }
                if (isCancelled) {
                    success = false
                    break
                }

                val task = tasks[index]
                task.status = TaskStatus.RUNNING

                val stepNum = index + 1
                val baseOverallPercent = ((index * 100) / tasks.size).coerceIn(0, 99)

                _progressFlow.value = _progressFlow.value.copy(
                    currentStep = stepNum,
                    totalSteps = tasks.size,
                    currentTaskName = task.displayName,
                    stepPercent = 0,
                    overallPercent = baseOverallPercent,
                    transferSpeedMbPerSec = 0.0,
                    state = FlashExecutionState.RUNNING,
                    statusMessage = "${task.displayName} ($stepNum/${tasks.size})"
                )

                val startTime = System.currentTimeMillis()

                try {
                    when (task.type) {
                        TaskType.FLASH -> {
                            if (!activeDevice.isConnected) {
                                task.status = TaskStatus.FAILED
                                task.errorMessage = "Device disconnected"
                                addLog("✗ Fastboot device disconnected")
                                success = false
                                break
                            }

                            val stem = FlashScriptParser.normalizePartitionStem(task.partition.ifBlank { task.fileName })
                            val isPreloader = stem == "preloader" ||
                                task.partition.startsWith("preloader", ignoreCase = true) ||
                                task.fileName.startsWith("preloader", ignoreCase = true)
                            val isSuperWipe = FlashScriptParser.isWipeSuperTask(task)
                            val isMonolithicSuper = stem == "super" && !isSuperWipe

                            if (activeDevice.currentMode == FastbootMode.FASTBOOTD &&
                                strategy == FlashModeStrategy.FASTBOOTD_ONLY &&
                                (isPreloader || OplusMtkProfile.isBootloaderOnlyStem(stem)) &&
                                (!currentProbe.hasProbeData || !currentProbe.isExposedPartition(task.partition.ifBlank { stem }, liveSlotCache))
                            ) {
                                task.status = TaskStatus.SKIPPED
                                task.errorMessage = "Bootloader-only partition skipped in Fastbootd Only mode"
                                addLog("Skipping ${task.partition.ifBlank { stem }} (Bootloader-only in Fastbootd Only mode)")
                                continue
                            }

                            var initialTarget = when {
                                isMonolithicSuper -> "super"
                                isPreloader && task.partition.isBlank() -> {
                                    if (currentProbe.hasSlot("preloader") == false) "preloader"
                                    else "preloader_${liveSlotCache ?: "a"}"
                                }
                                else -> task.partition
                            }

                            val source = resolveFileSource(task.fileName, initialTarget, task.fileUri)
                                ?: resolveFileSource(task.fileName, task.partition, task.fileUri)
                            if (source == null) {
                                task.status = TaskStatus.FAILED
                                val err = "Missing image: ${task.fileName}"
                                task.errorMessage = err
                                addLog("✗ Missing image: ${task.fileName}")
                                success = false
                                break
                            }

                            if (isSuperWipe) {
                                if (!fastbootdSupported) {
                                    task.status = TaskStatus.SKIPPED
                                    task.errorMessage = "No super partition on this device"
                                    addLog("Skipping super wipe (legacy partition layout)")
                                    continue
                                }
                                addLog("Wiping super partition...")
                                _progressFlow.value = _progressFlow.value.copy(
                                    statusMessage = "Wiping super partition..."
                                )

                                activeDevice.sendCommand("snapshot-update:cancel")

                                val superStream = source.openStream()
                                if (superStream == null) {
                                    task.status = TaskStatus.FAILED
                                    task.errorMessage = "Cannot open super_empty stream"
                                    addLog("✗ Failed opening super_empty.img")
                                    success = false
                                    break
                                }

                                var lastSuperEmitMs = 0L
                                val dlResp = superStream.use { stream ->
                                    activeDevice.downloadData(
                                        stream = stream,
                                        totalBytes = source.sizeBytes,
                                        progressCallback = { sent, total ->
                                            val percent = if (total > 0) ((sent * 100) / total).toInt().coerceIn(0, 100) else 0
                                            val now = System.currentTimeMillis()
                                            if (percent >= 100 || sent >= total || now - lastSuperEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                                                lastSuperEmitMs = now
                                                _progressFlow.value = _progressFlow.value.copy(
                                                    stepPercent = percent,
                                                    overallPercent = (((index * 100) + percent) / tasks.size).coerceIn(0, 99),
                                                    bytesTransferred = sent,
                                                    totalBytes = total
                                                )
                                            }
                                        }
                                    )
                                }

                                if (!dlResp.isSuccess) {
                                    task.status = TaskStatus.FAILED
                                    task.errorMessage = "Super upload failed: ${dlResp.payload}"
                                    addLog("✗ Wipe super failed: ${dlResp.payload}")
                                    success = false
                                    break
                                }

                                val wipeInfos = mutableListOf<String>()
                                var wipeResp = activeDevice.sendCommand("update-super:super:wipe") { info ->
                                    if (info.isNotBlank()) wipeInfos.add(info)
                                }
                                if (!wipeResp.isSuccess && !wipeResp.payload.contains("lock", ignoreCase = true)) {
                                    wipeResp = activeDevice.sendCommand("update-super:super") { info ->
                                        if (info.isNotBlank()) wipeInfos.add(info)
                                    }
                                }
                                if (!wipeResp.isSuccess && !wipeResp.payload.contains("lock", ignoreCase = true)) {
                                    wipeResp = activeDevice.sendCommand("flash:super") { info ->
                                        if (info.isNotBlank()) wipeInfos.add(info)
                                    }
                                }

                                if (!wipeResp.isSuccess && (wipeResp.payload.contains("lock", ignoreCase = true) || wipeResp.payload.contains("not allowed", ignoreCase = true))) {
                                    task.status = TaskStatus.FAILED
                                    task.errorMessage = wipeResp.payload
                                    addLog("✗ Super wipe blocked (${wipeResp.payload})")
                                    success = false
                                    break
                                }

                                task.status = TaskStatus.COMPLETED
                                if (wipeResp.isSuccess) {
                                    addLog("✓ Super partition wiped")
                                } else {
                                    addLog("Note: wipe-super (${wipeResp.payload})")
                                }
                                delay(120)
                                continue
                            }

                            val probedLogical = if (isMonolithicSuper) false else currentProbe.isLogical(initialTarget)
                            val isLogicalTarget = if (isMonolithicSuper) {
                                false
                            } else {
                                probedLogical ?: (task.phase == FlashingPhase.LOGICAL_DYNAMIC ||
                                    isLogicalPartitionTarget(initialTarget))
                            }

                            if (isLogicalTarget && !initialTarget.endsWith("_a") && !initialTarget.endsWith("_b")) {
                                val hasSlot = currentProbe.hasSlot(initialTarget)
                                    ?: activeDevice.getVariable("has-slot:$initialTarget")?.equals("yes", ignoreCase = true)
                                    ?: true
                                if (hasSlot) {
                                    val resolvedSlot = liveSlotCache
                                        ?: activeDevice.getVariable("current-slot")?.lowercase()?.takeIf { it == "a" || it == "b" }
                                        ?: "a"
                                    liveSlotCache = resolvedSlot
                                    initialTarget = "${initialTarget}_$resolvedSlot"
                                }
                            } else if (!isLogicalTarget && !isMonolithicSuper && !isPreloader) {
                                val hasSlotPhysical = currentProbe.hasSlot(stem)
                                    ?: activeDevice.getVariable("has-slot:$stem")?.let {
                                        when {
                                            it.equals("yes", ignoreCase = true) -> true
                                            it.equals("no", ignoreCase = true) -> false
                                            else -> null
                                        }
                                    }
                                if (hasSlotPhysical == false) {
                                    if (stem in flashedUnslottedStems) {
                                        task.status = TaskStatus.SKIPPED
                                        task.errorMessage = "Already flashed unslotted $stem"
                                        addLog("Skipping duplicate slot flash for unslotted $stem")
                                        continue
                                    }
                                    initialTarget = stem
                                } else if (hasSlotPhysical == true && !initialTarget.endsWith("_a") && !initialTarget.endsWith("_b")) {
                                    val resolvedSlot = liveSlotCache
                                        ?: activeDevice.getVariable("current-slot")?.lowercase()?.takeIf { it == "a" || it == "b" }
                                        ?: "a"
                                    liveSlotCache = resolvedSlot
                                    initialTarget = "${stem}_$resolvedSlot"
                                }
                            } else if (isPreloader && currentProbe.hasSlot("preloader") == false) {
                                initialTarget = "preloader"
                            }

                            // Legacy devices flash their physical partitions from the bootloader;
                            // logical resize/create and snapshot commands must not run there.
                            val isLogical = fastbootdSupported && isLogicalTarget

                            // Prior to flashing any logical partition, pre-reset active-slot logical partitions
                            // and remove opposite-slot + stale OPLUS my_* partitions to maximize contiguous super space.
                            if (isLogical && !logicalPartitionsPreResetDone) {
                                logicalPartitionsPreResetDone = true
                                val activeSlot = liveSlotCache
                                    ?: activeDevice.getVariable("current-slot")?.lowercase()?.takeIf { it == "a" || it == "b" }
                                    ?: "a"
                                liveSlotCache = activeSlot
                                preResetLogicalPartitions(activeDevice, tasks, activeSlot, currentProbe)
                            }

                            addLog("Flashing $initialTarget...")

                            var targetPartitionSize = source.sizeBytes
                            if (isMonolithicSuper && activeDevice.currentMode == FastbootMode.FASTBOOTD) {
                                activeDevice.sendCommand("snapshot-update:cancel")
                            }
                            if (isLogical) {
                                activeDevice.sendCommand("snapshot-update:cancel")

                                val headerBytes = ByteArray(28)
                                source.openStream()?.use { s ->
                                    var offset = 0
                                    while (offset < 28) {
                                        val r = s.read(headerBytes, offset, 28 - offset)
                                        if (r <= 0) break
                                        offset += r
                                    }
                                }
                                targetPartitionSize = SparseChunkHelper.computeTargetPartitionSize(headerBytes, source.sizeBytes)

                                val resizeResp = resizeOrCreateLogicalPartition(
                                    device = activeDevice,
                                    partition = initialTarget,
                                    targetSize = targetPartitionSize,
                                    probe = currentProbe
                                )
                                if (!resizeResp.isSuccess) {
                                    task.status = TaskStatus.FAILED
                                    task.errorMessage = resizeResp.payload
                                    addLog("✗ Failed $initialTarget: ${resizeResp.payload}")
                                    success = false
                                    break
                                }
                            }

                            var lastBytes = 0L
                            var lastTime = System.currentTimeMillis()
                            var lastProgressEmitMs = 0L
                            var currentSpeed = 0.0
                            val flashInfos = mutableListOf<String>()

                            val onTransferProgress: (Long, Long) -> Unit = { sent, total ->
                                val now = System.currentTimeMillis()
                                val elapsedSec = (now - lastTime) / 1000.0
                                if (elapsedSec >= 0.4) {
                                    val bytesDelta = sent - lastBytes
                                    if (bytesDelta >= 0) {
                                        currentSpeed = (bytesDelta / (1024.0 * 1024.0)) / elapsedSec
                                    }
                                    lastBytes = sent
                                    lastTime = now
                                }

                                val percent = if (total > 0) ((sent * 100) / total).toInt().coerceIn(0, 100) else 0
                                if (percent >= 100 || sent >= total || now - lastProgressEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                                    lastProgressEmitMs = now
                                    _progressFlow.value = _progressFlow.value.copy(
                                        stepPercent = percent,
                                        overallPercent = (((index * 100) + percent) / tasks.size).coerceIn(0, 99),
                                        bytesTransferred = sent,
                                        totalBytes = total,
                                        transferSpeedMbPerSec = currentSpeed
                                    )
                                }
                            }

                            val effectiveOpenStream = FlashScriptParser.wrapStreamWithAvbPatch(
                                openStream = source.openStream,
                                disableVerity = task.disableVerity,
                                disableVerification = task.disableVerification
                            )

                            var resp = activeDevice.flashPartitionChunked(
                                partition = initialTarget,
                                totalBytes = source.sizeBytes,
                                openStream = effectiveOpenStream,
                                progressCallback = onTransferProgress,
                                infoCallback = { info ->
                                    if (info.isNotBlank()) flashInfos.add(info.trim())
                                }
                            )

                            // Preloader multi-target retry (covers slotted preloader_a/_b and unslotted preloader/preloader_raw)
                            if (!resp.isSuccess && isPreloader) {
                                val altPartitions = listOf(
                                    "preloader_${liveSlotCache ?: "a"}",
                                    "preloader",
                                    "preloader_raw",
                                    "preloader1",
                                    "preloader_a",
                                    "preloader_b"
                                ).distinct().filter { it != initialTarget }
                                for (alt in altPartitions) {
                                    val altStream = effectiveOpenStream()
                                    if (altStream != null) {
                                        resp = altStream.use { stream ->
                                            activeDevice.flashPartition(
                                                partition = alt,
                                                stream = stream,
                                                totalBytes = source.sizeBytes,
                                                progressCallback = onTransferProgress
                                            )
                                        }
                                        if (resp.isSuccess) {
                                            initialTarget = alt
                                            break
                                        }
                                    }
                                }
                            }

                            // Physical partition unslotted fallback when bootloader didn't answer has-slot
                            if (!resp.isSuccess && !isLogical && !isPreloader && !isMonolithicSuper &&
                                (initialTarget.endsWith("_a") || initialTarget.endsWith("_b"))
                            ) {
                                val errLow = resp.payload.lowercase()
                                val missingSlotTarget = errLow.contains("not found") ||
                                    errLow.contains("does not exist") ||
                                    errLow.contains("no such") ||
                                    errLow.contains("partition table")
                                if (missingSlotTarget && currentProbe.hasSlot(stem) == null) {
                                    if (stem in flashedUnslottedStems) {
                                        task.status = TaskStatus.SKIPPED
                                        task.errorMessage = "Already flashed unslotted $stem"
                                        addLog("Skipping duplicate slot flash for unslotted $stem")
                                        continue
                                    }
                                    addLog("Retrying unslotted $stem...")
                                    resp = activeDevice.flashPartitionChunked(
                                        partition = stem,
                                        totalBytes = source.sizeBytes,
                                        openStream = effectiveOpenStream,
                                        progressCallback = onTransferProgress,
                                        infoCallback = { info ->
                                            if (info.isNotBlank()) flashInfos.add(info.trim())
                                        }
                                    )
                                    if (resp.isSuccess) {
                                        initialTarget = stem
                                    }
                                }
                            }

                            // Dynamic partition space recovery retry
                            val noSpaceFailure = !resp.isSuccess && isLogical && (
                                resp.payload.contains("no space", ignoreCase = true) ||
                                resp.payload.contains("not enough space", ignoreCase = true)
                            )
                            if (noSpaceFailure) {
                                val oppSlot = if (initialTarget.endsWith("_a")) "b" else "a"
                                deleteOppositeSlotLogicalPartitions(activeDevice, oppSlot, currentProbe)
                                activeDevice.sendCommand("resize-logical-partition:$initialTarget:$targetPartitionSize")
                                delay(180)
                            }

                            // Auto-retry ONCE on transient USB TIMEOUT/ERROR (or after space recovery),
                            // but NEVER blindly retry permanent protocol FAIL (e.g. Lock State, Invalid size).
                            val shouldRetry = !resp.isSuccess && !isPreloader && (
                                noSpaceFailure ||
                                resp.type == ResponseType.TIMEOUT ||
                                resp.type == ResponseType.ERROR
                            )
                            if (shouldRetry) {
                                val errDetail = resp.payload.ifBlank { resp.type.name }
                                addLog("Retrying $initialTarget ($errDetail)...")
                                delay(400)
                                resp = activeDevice.flashPartitionChunked(
                                    partition = initialTarget,
                                    totalBytes = source.sizeBytes,
                                    openStream = effectiveOpenStream,
                                    progressCallback = onTransferProgress,
                                    infoCallback = { info ->
                                        if (info.isNotBlank()) flashInfos.add(info.trim())
                                    }
                                )
                            }

                            if (!resp.isSuccess) {
                                if (isPreloader) {
                                    val payloadLower = resp.payload.lowercase()
                                    val isNotExist = payloadLower.contains("does not exist") ||
                                            payloadLower.contains("not found") ||
                                            payloadLower.contains("no such partition") ||
                                            payloadLower.contains("cannot determine") ||
                                            payloadLower.contains("partition table does not exist") ||
                                            payloadLower.contains("not supported")

                                    if (isNotExist) {
                                        task.status = TaskStatus.SKIPPED
                                        task.errorMessage = "Safe skip: ${resp.payload}"
                                        addLog("Skipping $initialTarget (not in GPT)")
                                        delay(80)
                                    } else {
                                        task.status = TaskStatus.FAILED
                                        task.errorMessage = resp.payload
                                        addLog("✗ Failed $initialTarget: ${resp.payload}")
                                        success = false
                                        break
                                    }
                                } else {
                                    val detail = resp.payload.ifBlank { flashInfos.lastOrNull() ?: resp.type.name }
                                    task.status = TaskStatus.FAILED
                                    task.errorMessage = detail
                                    addLog("✗ Failed $initialTarget: $detail")
                                    success = false
                                    break
                                }
                            } else {
                                if (!initialTarget.endsWith("_a") && !initialTarget.endsWith("_b") && !isLogical && !isMonolithicSuper) {
                                    flashedUnslottedStems.add(stem)
                                }
                                task.status = TaskStatus.COMPLETED
                                addLog("✓ Flashed $initialTarget")
                                val settleDelay = if (source.sizeBytes >= 32 * 1024 * 1024L) 100L else 30L
                                delay(settleDelay)
                            }
                        }

                        TaskType.ERASE -> {
                            addLog("Erasing ${task.partition}...")
                            val resp = activeDevice.erasePartition(task.partition)
                            if (!resp.isSuccess) {
                                task.status = TaskStatus.FAILED
                                task.errorMessage = resp.payload
                                addLog("✗ Erase failed ${task.partition}: ${resp.payload}")
                                success = false
                                break
                            } else {
                                task.status = TaskStatus.COMPLETED
                                addLog("✓ Erased ${task.partition}")
                            }
                        }

                        TaskType.SET_ACTIVE -> {
                            val slot = task.slot ?: "a"
                            val resp = activeDevice.setActiveSlot(slot)
                            task.status = TaskStatus.COMPLETED
                            if (!resp.isSuccess) {
                                addLog("Note: Active slot ${slot.uppercase()} (${resp.payload})")
                            } else {
                                liveSlotCache = slot.removePrefix("_").lowercase()
                                addLog("✓ Active slot: ${slot.uppercase()}")
                                delay(80)
                            }
                        }

                        TaskType.REBOOT_FASTBOOT -> {
                            if (!fastbootdSupported) {
                                task.status = TaskStatus.SKIPPED
                                addLog("Skipping Fastbootd reboot (device already in bootloader)")
                            } else if (activeDevice.currentMode == FastbootMode.FASTBOOTD) {
                                currentProbe = FastbootCapabilities.probeDevice(activeDevice)
                                task.status = TaskStatus.COMPLETED
                                addLog("✓ Already in Fastbootd")
                            } else {
                                addLog("Rebooting to Fastbootd...")
                                activeDevice.reboot("fastboot")

                                _progressFlow.value = _progressFlow.value.copy(
                                    state = FlashExecutionState.WAITING_FOR_RECONNECT,
                                    statusMessage = "Waiting for Fastbootd..."
                                )

                                val reconnectedDevice = usbManager.waitForReconnection(
                                    expectedMode = FastbootMode.FASTBOOTD,
                                    onStatusUpdate = { status ->
                                        _progressFlow.value = _progressFlow.value.copy(statusMessage = status)
                                    }
                                )

                                if (reconnectedDevice != null) {
                                    val fdInfo = usbManager.deviceInfoFlow.value ?: reconnectedDevice.fetchDeviceInfo()
                                    if (!fdInfo.isVerifiedFastboot || !fdInfo.isUserspace) {
                                        task.status = TaskStatus.FAILED
                                        task.errorMessage = "Device did not enter Fastbootd mode"
                                        addLog("✗ Device did not enter Fastbootd mode")
                                        success = false
                                        break
                                    }
                                    activeDevice = reconnectedDevice
                                    currentProbe = FastbootCapabilities.probeDevice(activeDevice)
                                    fdInfo.currentSlot.takeIf { it.equals("a", true) || it.equals("b", true) }?.let {
                                        liveSlotCache = it.lowercase()
                                    }
                                    task.status = TaskStatus.COMPLETED
                                    addLog("✓ Connected to Fastbootd")
                                } else {
                                    task.status = TaskStatus.FAILED
                                    task.errorMessage = "Timed out waiting for Fastbootd"
                                    addLog("✗ Fastbootd reconnect timed out")
                                    success = false
                                    break
                                }
                            }
                        }

                        TaskType.REBOOT_BOOTLOADER -> {
                            val hasMoreTasksAfter = index < tasks.lastIndex && task.phase != FlashingPhase.FINALIZATION
                            addLog("Rebooting to Bootloader...")
                            activeDevice.reboot("bootloader")
                            if (!hasMoreTasksAfter) {
                                task.status = TaskStatus.COMPLETED
                            } else {
                                _progressFlow.value = _progressFlow.value.copy(
                                    state = FlashExecutionState.WAITING_FOR_RECONNECT,
                                    statusMessage = "Waiting for Bootloader..."
                                )

                                val reconnectedDevice = usbManager.waitForReconnection(
                                    expectedMode = FastbootMode.BOOTLOADER,
                                    onStatusUpdate = { status ->
                                        _progressFlow.value = _progressFlow.value.copy(statusMessage = status)
                                    }
                                )

                                if (reconnectedDevice != null) {
                                    activeDevice = reconnectedDevice
                                    currentProbe = FastbootCapabilities.probeDevice(activeDevice)
                                    task.status = TaskStatus.COMPLETED
                                    addLog("✓ Connected to Bootloader")
                                } else {
                                    task.status = TaskStatus.FAILED
                                    addLog("✗ Bootloader reconnect timed out")
                                    success = false
                                    break
                                }
                            }
                        }

                        TaskType.REBOOT_RECOVERY -> {
                            addLog("Rebooting to Recovery...")
                            activeDevice.reboot("recovery")
                            task.status = TaskStatus.COMPLETED
                        }

                        TaskType.REBOOT -> {
                            addLog("Rebooting to System...")
                            activeDevice.reboot("")
                            task.status = TaskStatus.COMPLETED
                        }

                        TaskType.WIPE -> {
                            addLog("Wiping user data...")
                            val udResp = activeDevice.erasePartition("userdata")
                            val metaResp = activeDevice.erasePartition("metadata")
                            val cacheResp = activeDevice.erasePartition("cache")

                            if (udResp.isSuccess || metaResp.isSuccess || cacheResp.isSuccess) {
                                addLog("✓ User data wiped")
                            } else {
                                addLog("Note: Data wipe requires Bootloader/Recovery mode")
                            }
                            task.status = TaskStatus.COMPLETED
                        }

                        TaskType.GETVAR -> {
                            val varVal = activeDevice.getVariable(task.partition)
                            addLog("${task.partition}: $varVal")
                            task.status = TaskStatus.COMPLETED
                        }

                        TaskType.RAW, TaskType.DELETE_LOGICAL, TaskType.CREATE_LOGICAL, TaskType.RESIZE_LOGICAL -> {
                            if (!fastbootdSupported &&
                                task.type in setOf(
                                    TaskType.DELETE_LOGICAL,
                                    TaskType.CREATE_LOGICAL,
                                    TaskType.RESIZE_LOGICAL
                                )
                            ) {
                                task.status = TaskStatus.SKIPPED
                                addLog("Skipping ${task.displayName} (no fastbootd)")
                            } else {
                                val resp = activeDevice.sendCommand(task.rawCommandLine)
                                if (resp.isSuccess) {
                                    task.status = TaskStatus.COMPLETED
                                    addLog("✓ ${task.displayName}")
                                } else {
                                    task.status = TaskStatus.FAILED
                                    task.errorMessage = resp.payload
                                    addLog("✗ Failed: ${resp.payload}")
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    task.status = TaskStatus.FAILED
                    task.errorMessage = e.message
                    addLog("✗ Error: ${e.message}")
                    success = false
                    break
                }

                task.durationMs = System.currentTimeMillis() - startTime
            }

            val finalState = if (success) FlashExecutionState.COMPLETED else FlashExecutionState.FAILED
            val finalMsg = if (success) "Flashing completed!" else "Flashing failed"

            _progressFlow.value = _progressFlow.value.copy(
                overallPercent = if (success) 100 else _progressFlow.value.overallPercent,
                stepPercent = if (success) 100 else _progressFlow.value.stepPercent,
                state = finalState,
                statusMessage = finalMsg
            )

            addLog(if (success) "✓ Flash completed successfully!" else "✗ Flashing stopped due to error")
            onComplete(success)
        }
    }

    private fun resolveUriMetadataSize(uri: Uri): Long {
        try {
            if (uri.scheme == "file" && uri.path != null) {
                return File(uri.path!!).takeIf { it.exists() }?.length() ?: 0L
            }
            val pfdSize = context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                pfd.statSize
            } ?: -1L
            if (pfdSize > 0L) return pfdSize

            // Fallback for custom ROM SAF providers that report statSize = -1
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) {
                        val colSize = cursor.getLong(idx)
                        if (colSize > 0L) return colSize
                    }
                }
            }
        } catch (_: Exception) {}
        return 0L
    }

    private fun openStreamFromUri(uri: Uri): InputStream? {
        return try {
            if (uri.scheme == "file" && uri.path != null) {
                val f = File(uri.path!!)
                if (f.exists()) f.inputStream() else null
            } else {
                context.contentResolver.openInputStream(uri)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveFileSource(fileName: String, partition: String, fileUri: Uri?): ResolvedSource? {
        // 1. Direct Uri if provided on task
        if (fileUri != null) {
            val size = resolveUriMetadataSize(fileUri)
            if (size > 0) {
                return ResolvedSource(size) { openStreamFromUri(fileUri) }
            }
        }

        // 2. Lookup in fileResolverMap with candidate keys
        val cleanPart = partition.lowercase().removeSuffix("_a").removeSuffix("_b")
        val cleanFile = fileName.lowercase().removeSuffix(".img").removeSuffix(".bin").removeSuffix(".raw")
        val candidateKeys = linkedSetOf(
            fileName,
            fileName.lowercase(),
            "$fileName.img",
            "${fileName.lowercase()}.img",
            cleanFile,
            "$cleanFile.img",
            "${cleanFile}_a.img",
            "${cleanFile}_b.img",
            partition,
            partition.lowercase(),
            "${partition}.img",
            "${partition.lowercase()}.img",
            cleanPart,
            "${cleanPart}.img",
            "${cleanPart}.bin",
            "${cleanPart}.raw",
            "${cleanPart}_raw.img",
            "${cleanPart}_1.img",
            "${cleanPart}_2.img",
            "${cleanPart}_a.img",
            "${cleanPart}_b.img",
            "${partition}_a.img",
            "${partition}_b.img"
        )

        for (k in candidateKeys) {
            val uri = fileResolverMap[k]
            if (uri != null) {
                val size = resolveUriMetadataSize(uri)
                if (size > 0) {
                    return ResolvedSource(size) { openStreamFromUri(uri) }
                }
            }
        }

        // 3. Search extracted local directory recursively (leaf_extracted_rom)
        val extractedDir = File(context.getExternalFilesDir(null) ?: context.cacheDir, "leaf_extracted_rom")
        if (extractedDir.exists()) {
            val matchingFile = extractedDir.walkTopDown().firstOrNull { f ->
                if (!f.isFile || f.length() <= 0L) return@firstOrNull false
                val fn = f.name.lowercase()
                val fnNoExt = f.nameWithoutExtension.lowercase()
                fn.equals(fileName, ignoreCase = true) ||
                fn.equals("${fileName}.img", ignoreCase = true) ||
                fnNoExt == cleanFile ||
                fn.equals("${partition}.img", ignoreCase = true) ||
                fn.equals("${cleanPart}.img", ignoreCase = true) ||
                fn.equals("${cleanPart}.bin", ignoreCase = true) ||
                fnNoExt == cleanPart ||
                fnNoExt == "${cleanPart}_a" ||
                fn.startsWith("${cleanPart}.") ||
                fn.startsWith("${cleanPart}_")
            }
            if (matchingFile != null) {
                val size = matchingFile.length()
                return ResolvedSource(size) { matchingFile.inputStream() }
            }
        }

        return null
    }
}
