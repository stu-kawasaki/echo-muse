package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.AvatarAssets

enum class ScreenStage {
    SETUP,
    STANDBY,
    CALL,
}

enum class CallPhase {
    IDLE,
    CONNECTING,
    WAKING_VM,
    LISTENING,
    THINKING,
    SPEAKING,
}

enum class ErrorSeverity {
    NONE,
    NETWORK_WARNING,
    AUTH_REQUIRED,
}

data class EchoMuseUiState(
    val initialized: Boolean = false,
    val hasMicPermission: Boolean = false,
    val bleName: String = "MuseGadget------",
    val nodeId: String = "gadget-------",
    val hasSdkToken: Boolean = false,
    val sdkTokenFingerprint: String = "Not set",
    val sdkTokenMasked: String = "",
    val isPaired: Boolean = false,
    val needsPairingRepair: Boolean = false,
    val pairedOwnerKey: String = "",
    val chats: ChatTargets? = ChatTargets(),
    val activeChatName: String = "",
    val pairedUsername: String = "",
    val museName: String = "Muse",
    val linkConnected: Boolean = false,
    val suspendedVmId: String? = null,
    val linkStatusText: String = "Unpaired",
    val pairingWindowOpen: Boolean = false,
    val pairingRemainingSec: Int = 0,
    val pairingStatusText: String = "",
    val wakeWordEnabled: Boolean = true,
    val wakeThreshold: Int = WakeTest.DEFAULT,
    val customWakeName: String? = null,
    val customWakeSensitivityLevel: Int? = null,
    val pendingWakeEnrollment: WakeEnrollmentRequest? = null,
    val wakeDataError: Boolean = false,
    val wakeTuning: Boolean = false,
    /** The running conversation in which Muse asks for a name. */
    val naming: Naming? = null,
    /** Progress of the on-device training, or null while nothing is being trained. */
    val trainingPercent: Int? = null,
    val trainingFailed: Boolean = false,
    val wakeTest: WakeTest? = null,
    val wakeTestSettling: Boolean = false,
    val wakeListeningActive: Boolean = false,
    val hardwareMicMuted: Boolean = false,
    val micRms: Int = 0,
    val lastWakeScore: Float = 0f,
    val callPhase: CallPhase = CallPhase.IDLE,
    val soundEffectActive: Boolean = false,
    val transcriptText: String = "",
    /** Ranges of user captions within [transcriptText]. */
    val transcriptUserParts: List<IntRange> = emptyList(),
    val hangupSeconds: Int = 0,
    val pinnedNotice: String = "",
    val nightDimEnabled: Boolean = false,
    val callLimitMinutes: Int = 5,
    val videoCallEnabled: Boolean = false,
    val avatarAssets: AvatarAssets = AvatarAssets(),
    val liveVideoActive: Boolean = false,
    val liveVideoWidth: Int = 0,
    val liveVideoHeight: Int = 0,
    val videoTransport: String = "",
    val errorSeverity: ErrorSeverity = ErrorSeverity.NONE,
    val errorMessage: String = "",
    val setupOverrideStep: Int? = null,
    val postHangupGuardUntilElapsedMs: Long = 0L,
) {
    internal fun observeVm(owner: String, vmId: String, suspended: Boolean): EchoMuseUiState {
        if (!isPaired || pairedOwnerKey != owner || linkConnected) return this
        if (suspendedVmId == vmId) return this
        if (!suspended) return copy(suspendedVmId = null)
        return copy(suspendedVmId = vmId, errorSeverity = ErrorSeverity.NONE, errorMessage = "")
    }

    /** Names are set by talking with Muse, so they can only change while Muse is reachable. */
    val canTalkWithMuse: Boolean
        get() = isPaired && linkConnected && suspendedVmId == null

    /**
     * Whether the screen must stay on without any touch. Otherwise the system screen timeout applies, which every
     * touch, key and wheel step restarts.
     */
    internal val keepsScreenOn: Boolean
        get() = callPhase != CallPhase.IDLE ||
            naming != null ||
            // Voice recording and wake-word tests are done by speaking.
            wakeTuning ||
            // The user is busy on the phone, and the window closes by itself.
            pairingWindowOpen ||
            // Sleep would stall the training.
            trainingPercent != null

    val effectiveStage: ScreenStage
        get() = when {
            naming != null -> ScreenStage.STANDBY
            callPhase != CallPhase.IDLE -> ScreenStage.CALL
            setupOverrideStep != null -> ScreenStage.SETUP
            !hasSdkToken || !isPaired -> ScreenStage.SETUP
            else -> ScreenStage.STANDBY
        }

    val effectiveSetupStep: Int
        get() = setupOverrideStep ?: if (!hasSdkToken) 1 else if (!isPaired) 2 else 3
}
