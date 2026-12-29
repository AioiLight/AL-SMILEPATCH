package app.morphe.patches.nicovideo.player

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml
import app.morphe.patches.nicovideo.shared.Constants.COMPATIBILITY_NICOVIDEO
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_CLASS =
    "Lapp/morphe/extension/nicovideo/MiniPlayerPredictiveBack;"

private const val MAIN_PROCESS_ACTIVITY_TYPE =
    "Ljp/nicovideo/android/MainProcessActivity;"
private const val VIDEO_PLAYER_FRAGMENT_TYPE =
    "Ljp/nicovideo/android/ui/player/VideoPlayerFragment;"
private const val PLAYLIST_SHEET_BEHAVIOR_TYPE =
    "Ljp/nicovideo/android/ui/player/playlist/PlaylistBottomSheetBehavior;"
private const val ON_BACK_CALLBACK_TYPE =
    "Landroidx/activity/OnBackPressedCallback;"
private const val ON_BACK_DISPATCHER_TYPE =
    "Landroidx/activity/OnBackPressedDispatcher;"
private const val BACK_EVENT_COMPAT_TYPE =
    "Landroidx/activity/BackEventCompat;"

private object MainProcessActivityOnCreateFingerprint : Fingerprint(
    definingClass = MAIN_PROCESS_ACTIVITY_TYPE,
    name = "onCreate",
    returnType = "V",
    parameters = listOf("Landroid/os/Bundle;"),
)

private object OnBackPressedCallbackStartedFingerprint : Fingerprint(
    definingClass = ON_BACK_CALLBACK_TYPE,
    name = "handleOnBackStarted",
    returnType = "V",
    parameters = listOf(BACK_EVENT_COMPAT_TYPE),
)

private object OnBackPressedCallbackProgressedFingerprint : Fingerprint(
    definingClass = ON_BACK_CALLBACK_TYPE,
    name = "handleOnBackProgressed",
    returnType = "V",
    parameters = listOf(BACK_EVENT_COMPAT_TYPE),
)

private object OnBackPressedCallbackCancelledFingerprint : Fingerprint(
    definingClass = ON_BACK_CALLBACK_TYPE,
    name = "handleOnBackCancelled",
    returnType = "V",
    parameters = listOf(),
)

private object OnBackPressedDispatcherOnBackPressedFingerprint : Fingerprint(
    definingClass = ON_BACK_DISPATCHER_TYPE,
    name = "onBackPressed",
    returnType = "V",
    parameters = listOf(),
)

/**
 * VideoPlayerFragment's back handler (`i()Z` in 9.22.1).
 *
 * Anchor design: zero obfuscated names — `i()Z` is the only parameterless
 * boolean instance method on `VideoPlayerFragment` that inspects
 * `PlaylistBottomSheetBehavior` before delegating to the mini-player toggle
 * method (`E0()V`).
 */
private object VideoPlayerBackHandlerFingerprint : Fingerprint(
    definingClass = VIDEO_PLAYER_FRAGMENT_TYPE,
    isStatic = false,
    returnType = "Z",
    parameters = listOf(),
    filters = listOf(
        fieldAccess(
            type = PLAYLIST_SHEET_BEHAVIOR_TYPE,
        ),
    ),
)

/**
 * Predictive back gesture for player.
 *
 * How this works (verified in jp.nicovideo.android 9.22.1 (488)):
 * - `MainProcessActivity` already delegates back navigation through
 *   `androidx.activity.OnBackPressedDispatcher` (androidx.activity 1.10.1)
 *   using a single always-enabled `OnBackPressedCallback` subclass (`rp3`)
 *   that only overrides `handleOnBackPressed()`.
 * - Setting `android:enableOnBackInvokedCallback="true"` on
 *   `MainProcessActivity` enables predictive back callbacks on Android 14/15
 *   (already enabled by default for targetSdk 36 on Android 16).
 * - Hooking `OnBackPressedCallback.handleOnBackStarted/Progressed/Cancelled`
 *   and `OnBackPressedDispatcher.onBackPressed` lets `MiniPlayerPredictiveBack`
 *   preview the player-to-mini-player shrink/fade in real time ONLY for
 *   `MainProcessActivity`'s callback when a back gesture would minimize
 *   `VideoPlayerFragment`, while leaving every other screen and overlay
 *   untouched.
 * - Hooking the minimize method (`E0()V`, derived structurally from
 *   `VideoPlayerFragment`'s back handler) confirms on commit that minimize
 *   actually fired so any unrecognized overlay cleanly reverts the preview.
 */
@Suppress("unused")
val predictiveBackMiniPlayerPatch = patch(
    name = "Predictive back gesture for player",
    description = "[OMAKENO FEATURE] Adds \"Predictive back gesture\" animation when minimizing the video player.",
    default = false,
) {
    compatibleWith(COMPATIBILITY_NICOVIDEO)

    extendWith("extensions/extension.mpe")

    execute {
        fun methodRefOf(instruction: Instruction): MethodReference? =
            (instruction as? ReferenceInstruction)?.reference as? MethodReference

        fun fieldRefOf(instruction: Instruction): FieldReference? =
            (instruction as? ReferenceInstruction)?.reference as? FieldReference

        fun registerAt(instruction: Instruction, argIndex: Int): Int = when (instruction) {
            is FiveRegisterInstruction -> when (argIndex) {
                0 -> instruction.registerC
                1 -> instruction.registerD
                2 -> instruction.registerE
                3 -> instruction.registerF
                4 -> instruction.registerG
                else -> throw PatchException("Register index $argIndex out of range")
            }
            is RegisterRangeInstruction -> instruction.startRegister + argIndex
            else -> throw PatchException("Unexpected invoke instruction format: ${instruction.opcode}")
        }

        // 1. Explicitly opt MainProcessActivity into predictive back callbacks
        //    so Android 14/15 devices dispatch OnBackAnimationCallback events
        //    (Android 16 already defaults to true for targetSdk 36).
        resourceXml("AndroidManifest.xml").use { manifest ->
            val mainActivity = manifest.elements("activity").firstOrNull {
                it.attribute("android:name") == "jp.nicovideo.android.MainProcessActivity"
            } ?: throw PatchException("MainProcessActivity not found in AndroidManifest.xml")
            mainActivity.setAttribute("android:enableOnBackInvokedCallback", "true")
        }

        // 2. Capture MainProcessActivity's OnBackPressedCallback instance where
        //    it is registered in MainProcessActivity.onCreate.
        run {
            val method = MainProcessActivityOnCreateFingerprint.method
            val instructions = method.implementation?.instructions
                ?: throw PatchException("MainProcessActivity.onCreate has no implementation")

            val addCallbackIndices = instructions.indices.filter { i ->
                val ref = methodRefOf(instructions[i])
                ref?.definingClass == ON_BACK_DISPATCHER_TYPE &&
                    ref.name == "addCallback" &&
                    ref.parameterTypes.map { it.toString() } == listOf(ON_BACK_CALLBACK_TYPE) &&
                    ref.returnType == "V"
            }
            if (addCallbackIndices.size != 1) {
                throw PatchException(
                    "Expected exactly 1 OnBackPressedDispatcher.addCallback call in MainProcessActivity.onCreate, found ${addCallbackIndices.size}",
                )
            }
            val addIdx = addCallbackIndices.single()
            val cbReg = registerAt(instructions[addIdx], 1)

            method.addInstructions(
                addIdx,
                """
                    invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->prepareMainActivity(Landroid/app/Activity;)V
                    invoke-static/range { v$cbReg .. v$cbReg }, $EXTENSION_CLASS->registerMainBackCallback(Ljava/lang/Object;)V
                """,
            )
        }

        // 3. Track VideoPlayerFragment starts as a fallback reference.
        PlayerFragmentOnStartFingerprint.method.addInstructions(
            0,
            """
                invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->onPlayerStart(Ljava/lang/Object;)V
            """,
        )

        // 4. Hook androidx.activity.OnBackPressedCallback predictive back hooks.
        OnBackPressedCallbackStartedFingerprint.method.addInstructions(
            0,
            """
                invoke-static/range { p0 .. p1 }, $EXTENSION_CLASS->onBackStarted(Ljava/lang/Object;Ljava/lang/Object;)V
            """,
        )
        OnBackPressedCallbackProgressedFingerprint.method.addInstructions(
            0,
            """
                invoke-static/range { p0 .. p1 }, $EXTENSION_CLASS->onBackProgressed(Ljava/lang/Object;Ljava/lang/Object;)V
            """,
        )
        OnBackPressedCallbackCancelledFingerprint.method.addInstructions(
            0,
            """
                invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->onBackCancelled(Ljava/lang/Object;)V
            """,
        )

        // 5. Bracket OnBackPressedCallback.handleOnBackPressed() inside
        //    OnBackPressedDispatcher.onBackPressed() so commits hand off
        //    cleanly to the app's minimize animation (or revert if an overlay
        //    consumed the back press instead).
        run {
            val method = OnBackPressedDispatcherOnBackPressedFingerprint.method
            val instructions = method.implementation?.instructions
                ?: throw PatchException("OnBackPressedDispatcher.onBackPressed has no implementation")

            val callIndices = instructions.indices.filter { i ->
                val ref = methodRefOf(instructions[i])
                ref?.definingClass == ON_BACK_CALLBACK_TYPE &&
                    ref.name == "handleOnBackPressed" &&
                    ref.parameterTypes.isEmpty() &&
                    ref.returnType == "V"
            }
            if (callIndices.size != 1) {
                throw PatchException(
                    "Expected exactly 1 handleOnBackPressed call in OnBackPressedDispatcher.onBackPressed, found ${callIndices.size}",
                )
            }
            val callIdx = callIndices.single()
            val cbReg = registerAt(instructions[callIdx], 0)

            // Descending index order so callIdx remains valid.
            method.addInstructions(
                callIdx + 1,
                """
                    invoke-static/range { v$cbReg .. v$cbReg }, $EXTENSION_CLASS->onBackCommittedAfter(Ljava/lang/Object;)V
                """,
            )
            method.addInstructions(
                callIdx,
                """
                    invoke-static/range { v$cbReg .. v$cbReg }, $EXTENSION_CLASS->onBackCommittedBefore(Ljava/lang/Object;)V
                """,
            )
        }

        // 6. Derive VideoPlayerFragment's minimize method (E0()V) from its back
        //    handler and mark when minimize is actually triggered.
        run {
            val backHandler = VideoPlayerBackHandlerFingerprint.method
            val instructions = backHandler.implementation?.instructions
                ?: throw PatchException("VideoPlayerFragment back handler has no implementation")

            val sheetAnchorIdx = instructions.indexOfFirst { instr ->
                fieldRefOf(instr)?.type == PLAYLIST_SHEET_BEHAVIOR_TYPE
            }
            if (sheetAnchorIdx < 0) {
                throw PatchException("PlaylistBottomSheetBehavior anchor not found in VideoPlayerFragment back handler")
            }

            // Capture the obfuscated BottomSheetBehavior int state field name
            // read right after PlaylistBottomSheetBehavior (e.g. `L` in 9.22.1)
            // and inject it into MiniPlayerPredictiveBack.getBottomSheetStateField().
            val stateFieldName = (sheetAnchorIdx + 1 until minOf(sheetAnchorIdx + 6, instructions.size))
                .firstNotNullOfOrNull { i ->
                    val instr = instructions[i]
                    if (instr.opcode != Opcode.IGET) return@firstNotNullOfOrNull null
                    val ref = fieldRefOf(instr) ?: return@firstNotNullOfOrNull null
                    ref.takeIf {
                        it.definingClass == "Lcom/google/android/material/bottomsheet/BottomSheetBehavior;" &&
                            it.type == "I"
                    }?.name
                }
            if (stateFieldName != null) {
                val extClass = mutableClassDefBy(EXTENSION_CLASS)
                val stateFieldGetter = extClass.methods.firstOrNull {
                    it.name == "getBottomSheetStateField" &&
                        it.parameterTypes.isEmpty() &&
                        it.returnType == "Ljava/lang/String;"
                }
                stateFieldGetter?.addInstructions(
                    0,
                    """
                        const-string v0, "$stateFieldName"
                        return-object v0
                    """,
                )
            }

            val minimizeRefs = (sheetAnchorIdx + 1 until instructions.size)
                .mapNotNull { i ->
                    val instr = instructions[i]
                    if (instr.opcode != Opcode.INVOKE_VIRTUAL &&
                        instr.opcode != Opcode.INVOKE_VIRTUAL_RANGE
                    ) {
                        return@mapNotNull null
                    }
                    val ref = methodRefOf(instr) ?: return@mapNotNull null
                    ref.takeIf {
                        it.definingClass == VIDEO_PLAYER_FRAGMENT_TYPE &&
                            it.parameterTypes.isEmpty() &&
                            it.returnType == "V"
                    }
                }
                .distinctBy { it.name }

            if (minimizeRefs.size != 1) {
                throw PatchException(
                    "Expected exactly 1 VideoPlayerFragment minimize call after PlaylistBottomSheetBehavior check, found ${minimizeRefs.size}",
                )
            }

            val minimizeRef = minimizeRefs.single()
            val playerClass = mutableClassDefBy(VIDEO_PLAYER_FRAGMENT_TYPE)
            val minimizeMethod = playerClass.methods.firstOrNull {
                it.name == minimizeRef.name &&
                    it.parameterTypes.isEmpty() &&
                    it.returnType == "V"
            } ?: throw PatchException("Could not resolve VideoPlayerFragment.${minimizeRef.name}()V")

            minimizeMethod.addInstructions(
                0,
                """
                    invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->onMinimizeTriggered(Ljava/lang/Object;)V
                """,
            )
        }
    }
}
