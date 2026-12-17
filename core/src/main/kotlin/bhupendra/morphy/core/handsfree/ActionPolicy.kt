package bhupendra.morphy.core.handsfree

import bhupendra.morphy.core.agent.Risk

/**
 * Hands-free may run local and read-only tools. It may not place a call, send a message, or arm an
 * auto-reply, and the model cannot approve those — or a final on-screen step such as pay, send, or
 * delete — by calling confirm_action. A real on-screen control is a different channel and is the
 * only one that can allow a final step.
 */
object HandsFreeActionPolicy {
    const val SCREEN = "screen"

    const val SENSITIVE_REFUSED =
        "Refused: hands-free won't place calls, send messages, or turn on auto-reply. Ask the user to do that on screen."

    const val MODEL_CANNOT_APPROVE =
        "Refused: hands-free can't approve this from the conversation. The user has to allow it on screen. Do not try again."

    /** Side effects that leave the phone without a further confirmation the user can see. */
    val sensitiveExternal: Set<String> = setOf(
        "call",
        "call_contact",
        "send_sms",
        "reply_in_chat",
        "add_auto_reply",
    )

    /**
     * Tools the spoken session already offered. Sensitive names are removed both from the model
     * declaration and from execution. confirm_action and end_conversation are added by the session,
     * not by this set. The screen tool is added beside it.
     */
    val voiceCandidates: Set<String> = setOf(
        "open_app", "app_usage", "find_app_actions", "run_app_action", "set_timer", "set_alarm", "stop_alarm",
        "flashlight", "set_volume", "media_control", "play_media", "device_status", "open_url", "navigate",
        "find_contact", "call", "send_sms", "read_sms", "add_event", "open_settings", "get_notifications",
        "reply_in_chat", "remember", "add_auto_reply", "list_auto_replies", "search_news", "web_search",
        "later_items", "look_at_screen", "operate_phone",
    )

    fun isSensitiveExternal(name: String): Boolean = name in sensitiveExternal

    fun exposedNames(): Set<String> = voiceCandidates - sensitiveExternal

    fun mayExecute(name: String): Boolean = name == SCREEN || name in exposedNames()

    fun refusal(name: String): String = if (isSensitiveExternal(name)) SENSITIVE_REFUSED
    else "Refused: $name isn't available in hands-free."

    sealed interface Admit {
        data object Allow : Admit
        data object Decline : Admit
        data class Refuse(val reason: String) : Admit
    }

    /**
     * [userChannel] is an on-screen control. The model reporting [modelSaysApproved] is never that
     * channel. [finalExternalStep] covers pay / send / delete taps and the operator's spoken confirm.
     */
    fun admitApproval(
        name: String,
        risk: Risk,
        modelSaysApproved: Boolean,
        userChannel: Boolean,
        finalExternalStep: Boolean,
    ): Admit {
        // No risk level lets the model approve a sensitive tool or a final pay/send/delete step.
        // Anything else can still take a spoken yes (the tainted-content gate).
        val modelMayApprove = when (risk) {
            Risk.Read, Risk.Act, Risk.Handoff -> !isSensitiveExternal(name) && !finalExternalStep
        }
        if (!modelMayApprove && !userChannel) return Admit.Refuse(MODEL_CANNOT_APPROVE)
        val approved = if (modelMayApprove) userChannel || modelSaysApproved else userChannel && modelSaysApproved
        return if (approved) Admit.Allow else Admit.Decline
    }
}
