/*
 * Copyright (C) 2026 Jellyfinsta / piko <https://github.com/Sayan201/jellyfinsta-morphe>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.jellyfinsta.patches.instagram.misc.refresh

import app.jellyfinsta.patches.instagram.misc.settings.settingsPatch
import app.jellyfinsta.patches.instagram.utils.Constants.COMPATIBILITY_INSTAGRAM
import app.jellyfinsta.patches.instagram.utils.Constants.PATCHES_DESCRIPTOR
import app.jellyfinsta.patches.instagram.utils.enableSettings
import app.jellyfinsta.patches.instagram.utils.parameterRegisterStart
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.addInstructionsAtControlFlowLabel
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.registersUsed
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION = "$PATCHES_DESCRIPTOR/refresh/RefreshPullGuard;"
private const val VIEW = "Landroid/view/View;"
private const val OBJECT = "Ljava/lang/Object;"
private const val STRING = "Ljava/lang/String;"
private const val RNSP_CLASS = "Lcom/instagram/ui/widget/refresh/RefreshableNestedScrollingParent;"
private const val IG_SWIPE_REFRESH_CLASS = "Lcom/instagram/ui/widget/refresh/IgSwipeRefreshLayout;"

private object RnspSetSourceIdFingerprint : Fingerprint(
    definingClass = RNSP_CLASS,
    name = "setSourceIdentifier",
    parameters = listOf(STRING),
    returnType = "V",
)

private object RnspSetListenerFingerprint : Fingerprint(
    definingClass = RNSP_CLASS,
    name = "setListener",
    parameters = listOf("L"),
    returnType = "V",
)

private object IgSwipeRefreshLayoutFingerprint : Fingerprint(
    definingClass = IG_SWIPE_REFRESH_CLASS,
    name = "setSourceIdentifier",
    parameters = listOf(STRING),
    returnType = "V",
)

private object TabItemTouchFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    name = "onTouch",
    parameters = listOf(VIEW, "Landroid/view/MotionEvent;"),
    returnType = "Z",
    strings = listOf("TOUCH_DOWN", "finger_released_in_view_bounds"),
)

private object GetRefreshSourceIdBridgeFingerprint : Fingerprint(
    definingClass = EXTENSION,
    name = "getRefreshSourceId",
    parameters = listOf(VIEW),
    returnType = STRING,
)

private object InvokeRefreshableListenerBridgeFingerprint : Fingerprint(
    definingClass = EXTENSION,
    name = "invokeRefreshableListener",
    parameters = listOf(OBJECT),
    returnType = "V",
)

private object InvokeSwipeRefreshListenerBridgeFingerprint : Fingerprint(
    definingClass = EXTENSION,
    name = "invokeSwipeRefreshListener",
    parameters = listOf(OBJECT),
    returnType = "V",
)

internal fun findAssignedField(
    method: MutableMethod,
    ownerClass: String,
    expectedType: String,
): FieldReference =
    method.instructions
        .firstOrNull { instr ->
            instr.opcode == Opcode.IPUT_OBJECT &&
                instr.getReference<FieldReference>()?.let {
                    it.definingClass == ownerClass && it.type == expectedType
                } == true
        }
        ?.getReference<FieldReference>()
        ?: throw PatchException("Missing IPUT_OBJECT field of type $expectedType in ${method.definingClass}->${method.name}")

internal fun findZeroArgVoidInterfaceCall(
    method: MutableMethod,
    targetInterface: String,
): Pair<Int, MethodReference>? {
    method.instructions.forEachIndexed { index, instr ->
        if (instr.opcode == Opcode.INVOKE_INTERFACE || instr.opcode == Opcode.INVOKE_INTERFACE_RANGE) {
            val ref = instr.getReference<MethodReference>() ?: return@forEachIndexed
            if (ref.definingClass == targetInterface && ref.parameterTypes.isEmpty() && ref.returnType == "V") {
                return index to ref
            }
        }
    }
    return null
}

internal fun installRefreshInterceptHook(
    method: MutableMethod,
    invokeIndex: Int,
    helperName: String,
    viewReg: Int,
) {
    val listenerReg = method.getInstruction(invokeIndex).registersUsed.firstOrNull()
        ?: throw PatchException("Refresh listener invoke missing register in ${method.definingClass}->${method.name}")
    method.addInstructionsAtControlFlowLabel(
        invokeIndex,
        """
        move-object/from16 t0, v$viewReg
        move-object/from16 t1, v$listenerReg
        invoke-static {t0, t1}, $EXTENSION->$helperName(${VIEW}${OBJECT})Z
        move-result t0
        if-eqz t0, :jelly_run_refresh
        return-void
        """.trimIndent(),
        ExternalLabel("jelly_run_refresh", method.getInstruction(invokeIndex)),
    )
}

internal fun installSwipeRefreshInterceptHook(
    method: MutableMethod,
    invokeIndex: Int,
    viewField: FieldReference,
) {
    val thisReg = parameterRegisterStart(method)
    val listenerReg = method.getInstruction(invokeIndex).registersUsed.firstOrNull()
        ?: throw PatchException("SwipeRefresh listener invoke missing register in ${method.definingClass}->${method.name}")
    method.addInstructionsAtControlFlowLabel(
        invokeIndex,
        """
        iget-object t0, v$thisReg, ${viewField.definingClass}->${viewField.name}:${viewField.type}
        move-object/from16 t1, v$listenerReg
        invoke-static {t0, t1}, $EXTENSION->interceptSwipeRefreshPull(${VIEW}${OBJECT})Z
        move-result t0
        if-eqz t0, :jelly_run_swipe_refresh
        return-void
        """.trimIndent(),
        ExternalLabel("jelly_run_swipe_refresh", method.getInstruction(invokeIndex)),
    )
}

internal fun installSourceIdBridge(
    bridgeMethod: MutableMethod,
    sourceField: FieldReference,
) {
    val viewReg = parameterRegisterStart(bridgeMethod)
    bridgeMethod.addInstructions(
        0,
        """
        check-cast v$viewReg, ${sourceField.definingClass}
        iget-object v$viewReg, v$viewReg, ${sourceField.definingClass}->${sourceField.name}:${sourceField.type}
        return-object v$viewReg
        """.trimIndent(),
    )
}

internal fun installListenerInvokeBridge(
    bridgeMethod: MutableMethod,
    listenerMethod: MethodReference,
) {
    val listenerReg = parameterRegisterStart(bridgeMethod)
    bridgeMethod.addInstructions(
        0,
        """
        check-cast v$listenerReg, ${listenerMethod.definingClass}
        invoke-interface {v$listenerReg}, ${listenerMethod.definingClass}->${listenerMethod.name}()V
        return-void
        """.trimIndent(),
    )
}

internal fun installTabItemTouchGuardHook(method: MutableMethod) {
    val viewReg = parameterRegisterStart(method) + 1
    val eventReg = viewReg + 1
    method.addInstructions(
        0,
        """
        move-object/from16 t0, v$viewReg
        move-object/from16 t1, v$eventReg
        invoke-static {t0, t1}, $EXTENSION->onTabChildTouch(${VIEW}Landroid/view/MotionEvent;)Z
        move-result t0
        if-eqz t0, :jelly_continue_tab_touch
        const/4 t0, 0x1
        return t0
        """.trimIndent(),
        ExternalLabel("jelly_continue_tab_touch", method.getInstruction(0)),
    )
}

private fun ClassDef.findSwipeRefreshField(listenerInterface: String): FieldReference? =
    methods
        .filter { it.parameterTypes.size == 1 && it.parameterTypes[0].toString() == listenerInterface && it.returnType == "V" }
        .firstNotNullOfOrNull { setter ->
            setter.implementation?.instructions
                ?.firstOrNull { instr ->
                    instr.opcode == Opcode.IPUT_OBJECT &&
                        instr.getReference<FieldReference>()?.let {
                            it.definingClass == type && it.type == listenerInterface
                        } == true
                }
                ?.getReference<FieldReference>()
        }

@Suppress("unused")
val refreshPullGuardPatch =
    patch(
        name = "Reset refresh pull",
        description = "Prevents accidental refreshes on Home (off by default, Liquid Glass undo droplet above dock with 3-15s timer) and Reels (Liquid Glass confirm menu above dock)",
        default = true,
    ) {
        compatibleWith(COMPATIBILITY_INSTAGRAM)
        dependsOn(settingsPatch)

        execute {
            // 1. RefreshableNestedScrollingParent (Home & Reels)
            val rnspClassDef = RnspSetListenerFingerprint.classDef
            val rnspSourceField = findAssignedField(RnspSetSourceIdFingerprint.method, RNSP_CLASS, STRING)
            val listenerInterface = RnspSetListenerFingerprint.method.parameterTypes.first().toString()

            var hookedRnsp = false
            var rnspListenerMethod: MethodReference? = null
            for (method in rnspClassDef.methods) {
                val (invokeIdx, callRef) = findZeroArgVoidInterfaceCall(method, listenerInterface) ?: continue
                val thisReg = parameterRegisterStart(method)
                installRefreshInterceptHook(method, invokeIdx, "interceptRefreshablePull", thisReg)
                rnspListenerMethod = callRef
                hookedRnsp = true
                break
            }
            if (!hookedRnsp || rnspListenerMethod == null) {
                throw PatchException("Failed to locate RefreshableNestedScrollingParent listener invocation")
            }

            installSourceIdBridge(GetRefreshSourceIdBridgeFingerprint.method, rnspSourceField)
            installListenerInvokeBridge(InvokeRefreshableListenerBridgeFingerprint.method, rnspListenerMethod)

            // 2. SwipeRefreshLayout superclass of IgSwipeRefreshLayout (Reels ClipsSwipeRefreshLayout)
            val swipeRefreshType = IgSwipeRefreshLayoutFingerprint.classDef.superclass
            if (swipeRefreshType != null) {
                val swipeRefreshClass = runCatching { classDefBy(swipeRefreshType) }.getOrNull()
                if (swipeRefreshClass != null) {
                    val onRefreshSetter = swipeRefreshClass.methods.firstOrNull { method ->
                        method.name == "setOnRefreshListener" &&
                            method.parameterTypes.size == 1 &&
                            method.returnType == "V"
                    }
                    if (onRefreshSetter != null) {
                        val swipeListenerInterface = onRefreshSetter.parameterTypes[0].toString()
                        val swipeListenerField = swipeRefreshClass.findSwipeRefreshField(swipeListenerInterface)
                        if (swipeListenerField != null) {
                            val onAnimEndFp = Fingerprint(
                                name = "onAnimationEnd",
                                parameters = listOf("Landroid/view/animation/Animation;"),
                                returnType = "V",
                                filters = listOf(
                                    fieldAccess(
                                        definingClass = swipeRefreshType,
                                        name = swipeListenerField.name,
                                        opcode = Opcode.IGET_OBJECT,
                                    ),
                                ),
                            )
                            onAnimEndFp.matchOrNull()?.let { match ->
                                val onAnimEnd = match.method
                                val callPair = findZeroArgVoidInterfaceCall(onAnimEnd, swipeListenerInterface)
                                val viewField = onAnimEnd.instructions
                                    .firstOrNull { instr ->
                                        instr.opcode == Opcode.IGET_OBJECT &&
                                            instr.getReference<FieldReference>()?.let {
                                                it.definingClass == onAnimEnd.definingClass &&
                                                    it.type == swipeRefreshType
                                            } == true
                                    }
                                    ?.getReference<FieldReference>()
                                if (callPair != null && viewField != null) {
                                    installSwipeRefreshInterceptHook(onAnimEnd, callPair.first, viewField)
                                    installListenerInvokeBridge(
                                        InvokeSwipeRefreshListenerBridgeFingerprint.method,
                                        callPair.second,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 3. Reels tab re-tap interception
            TabItemTouchFingerprint.matchOrNull()?.let {
                installTabItemTouchGuardHook(it.method)
            }

            enableSettings("refreshPullGuard")
        }
    }
