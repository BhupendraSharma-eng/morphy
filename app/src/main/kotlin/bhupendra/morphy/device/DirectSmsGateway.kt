package bhupendra.morphy.device

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telephony.SmsManager
import bhupendra.morphy.core.agent.PreflightableTool
import bhupendra.morphy.core.agent.Risk
import bhupendra.morphy.core.agent.RoutePreflightResult
import bhupendra.morphy.core.agent.Tool
import bhupendra.morphy.core.agent.ToolOutcome
import bhupendra.morphy.core.agent.ToolSpec
import bhupendra.morphy.core.agent.schema
import bhupendra.morphy.core.intents.ComposeSmsValidation
import bhupendra.morphy.core.intents.DialRequest
import bhupendra.morphy.core.intents.DirectMessageResult
import bhupendra.morphy.core.intents.MessageStatuses
import bhupendra.morphy.core.intents.SmsChannelValidation
import bhupendra.morphy.core.intents.SmsPartReport
import bhupendra.morphy.core.intents.SmsPartStatus
import bhupendra.morphy.core.intents.classifySmsOutcome
import bhupendra.morphy.core.intents.smsAddress
import bhupendra.morphy.core.intents.validateComposeSms
import bhupendra.morphy.core.intents.validateSmsChannel
import bhupendra.morphy.core.surface.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

fun interface SmsDispatch {
    suspend fun send(to: String, text: String): DirectMessageResult
}

internal fun mapSmsResultCode(resultCode: Int): SmsPartReport = when (resultCode) {
    Activity.RESULT_OK -> SmsPartReport(SmsPartStatus.SentOk)
    SmsManager.RESULT_ERROR_RADIO_OFF -> SmsPartReport(SmsPartStatus.BlockedPreSend, "radio is off")
    SmsManager.RESULT_ERROR_NO_SERVICE -> SmsPartReport(SmsPartStatus.BlockedPreSend, "no cellular service")
    SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> SmsPartReport(SmsPartStatus.BlockedPreSend, "SMS limit exceeded")
    SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED -> SmsPartReport(SmsPartStatus.BlockedPreSend, "short code not allowed")
    SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED -> SmsPartReport(SmsPartStatus.BlockedPreSend, "short code blocked")
    SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE -> SmsPartReport(SmsPartStatus.BlockedPreSend, "blocked by fixed dialing")
    SmsManager.RESULT_ERROR_GENERIC_FAILURE -> SmsPartReport(SmsPartStatus.FailedUncertain, "carrier reported generic failure")
    SmsManager.RESULT_ERROR_NULL_PDU -> SmsPartReport(SmsPartStatus.FailedUncertain, "null PDU")
    else -> SmsPartReport(SmsPartStatus.FailedUncertain, "error code $resultCode")
}

class AndroidSmsDispatch(
    private val context: Context,
    private val timeoutMs: Long = 10_000L,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SmsDispatch {

    override suspend fun send(to: String, text: String): DirectMessageResult = withContext(ioDispatcher) {
        val smsManager = runCatching { context.getSystemService(SmsManager::class.java) }.getOrNull()
            ?: return@withContext DirectMessageResult(
                "SMS service is unavailable on this device. Nothing was sent.",
                MessageStatuses.BLOCKED,
            )
        val parts = runCatching { smsManager.divideMessage(text) }.getOrNull()
        if (parts.isNullOrEmpty()) {
            return@withContext DirectMessageResult(
                "Could not prepare the SMS message. Nothing was sent.",
                MessageStatuses.BLOCKED,
            )
        }

        val requestId = UUID.randomUUID().toString()
        val actions = List(parts.size) { index -> "bhupendra.morphy.SMS_SENT.$requestId.$index" }
        val statuses = arrayOfNulls<SmsPartReport>(parts.size)
        val lock = Any()
        val allDone = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val actionIdx = intent?.action?.let { actions.indexOf(it) } ?: -1
                val index = if (actionIdx >= 0) actionIdx else intent?.getIntExtra("part", -1) ?: -1
                if (index !in statuses.indices) return
                val report = mapSmsResultCode(resultCode)
                val completeNow = synchronized(lock) {
                    if (statuses[index] == null) statuses[index] = report
                    statuses.all { it != null }
                }
                if (completeNow) allDone.complete(Unit)
            }
        }

        val filter = IntentFilter().apply { actions.forEach(::addAction) }
        val sentIntents = ArrayList<PendingIntent>(parts.size)
        var registered = false
        try {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            registered = true
            for (index in parts.indices) {
                val intent = Intent(actions[index])
                    .setPackage(context.packageName)
                    .putExtra("part", index)
                val pi = PendingIntent.getBroadcast(
                    context,
                    requestCounter.incrementAndGet(),
                    intent,
                    PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
                )
                sentIntents.add(pi)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (registered) runCatching { context.unregisterReceiver(receiver) }
            sentIntents.forEach { runCatching { it.cancel() } }
            return@withContext DirectMessageResult(
                "Could not prepare SMS confirmation (${e.message ?: e::class.simpleName}). Nothing was sent.",
                MessageStatuses.BLOCKED,
            )
        }

        try {
            try {
                smsManager.sendMultipartTextMessage(to, null, parts, sentIntents, null)
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                return@withContext DirectMessageResult(
                    "SMS permission was refused. Nothing was sent.",
                    MessageStatuses.BLOCKED,
                )
            } catch (_: IllegalArgumentException) {
                return@withContext DirectMessageResult(
                    "That SMS request was rejected before sending. Nothing was sent.",
                    MessageStatuses.BLOCKED,
                )
            } catch (e: Throwable) {
                return@withContext DirectMessageResult(
                    "SMS submission failed (${e.message ?: e::class.simpleName}). Status is unknown; check Messages before retrying.",
                    MessageStatuses.UNKNOWN,
                )
            }

            withTimeoutOrNull(timeoutMs) { allDone.await() }
            val snapshot = synchronized(lock) {
                statuses.map { it ?: SmsPartReport(SmsPartStatus.TimedOut, "confirmation timed out") }
            }
            return@withContext classifySmsOutcome(to, snapshot)
        } finally {
            if (registered) runCatching { context.unregisterReceiver(receiver) }
            sentIntents.forEach { runCatching { it.cancel() } }
        }
    }

    companion object {
        private val requestCounter = AtomicInteger(10_000)
    }
}

/** Direct SMS and SMS-draft tools with strict channel checks and honest receipt handling. */
class DirectSmsTools(
    private val hasSendSmsPermission: () -> Boolean,
    private val smsDispatch: SmsDispatch,
    private val launchComposeSms: (to: String, text: String) -> Boolean,
    private val smsPermissionCard: () -> Surface,
) {
    val sendSms: Tool = object : PreflightableTool {
        override val spec = ToolSpec(
            name = "send_sms",
            label = "Sending SMS",
            risk = Risk.Act,
            description = "Send an SMS from the default SIM. ONLY use when the user asked for SMS/text; never substitute SMS " +
                "for another chat app or an unspecified channel. Preserve every requested point in one complete message. " +
                "Carrier acceptance is reported as sent (delivery to the recipient is unconfirmed); timeouts/uncertain failures " +
                "are unknown and must not be retried automatically.",
            parameters = schema(listOf("to", "text")) {
                string("to", "Exact phone number")
                string("text", "Complete message body")
                string("channel", "Optional requested channel; only SMS is allowed here")
                string("account", "Optional SIM or account if multiple exist")
            },
        )

        override suspend fun preflight(args: JsonObject): RoutePreflightResult {
            val channel = args.s("channel") ?: args.s("app")
            when (val check = validateSmsChannel(channel)) {
                is SmsChannelValidation.Blocked -> return RoutePreflightResult(
                    available = false,
                    reason = check.message,
                    unavailableForTurn = true,
                )
                SmsChannelValidation.Allowed -> Unit
            }
            val to = when (val parsed = smsAddress(args.s("to"))) {
                is DialRequest.Rejected -> return RoutePreflightResult(
                    available = false,
                    reason = parsed.message,
                    unavailableForTurn = false,
                )
                is DialRequest.Number -> parsed.shown
            }
            val text = args.s("text")?.trim().orEmpty()
            if (text.isEmpty()) {
                return RoutePreflightResult(
                    available = false,
                    reason = "The text is empty, so I didn't send it.",
                    unavailableForTurn = false,
                )
            }
            if (!hasSendSmsPermission()) {
                return RoutePreflightResult(
                    available = false,
                    reason = "Morphy can't send SMS yet; a card asks the user to allow it.",
                    surface = smsPermissionCard(),
                    unavailableForTurn = true,
                )
            }
            return RoutePreflightResult(
                available = true,
                resolvedRecipient = to,
                resolvedChannel = "SMS",
                resolvedAccount = args.s("account"),
                resolvedNumber = to,
            )
        }

        override suspend fun run(args: JsonObject): ToolOutcome {
            val channel = args.s("channel") ?: args.s("app")
            when (val check = validateSmsChannel(channel)) {
                is SmsChannelValidation.Blocked -> return ToolOutcome(check.message, messageStatus = MessageStatuses.BLOCKED)
                SmsChannelValidation.Allowed -> Unit
            }
            val to = when (val parsed = smsAddress(args.s("to"))) {
                is DialRequest.Rejected -> return ToolOutcome(parsed.message, messageStatus = MessageStatuses.BLOCKED)
                is DialRequest.Number -> parsed.shown
            }
            val text = args.s("text")?.trim().orEmpty()
            if (text.isEmpty()) {
                return ToolOutcome("The text is empty, so I didn't send it.", messageStatus = MessageStatuses.BLOCKED)
            }
            if (!hasSendSmsPermission()) {
                return ToolOutcome(
                    "Morphy can't send SMS yet; a card asks the user to allow it.",
                    smsPermissionCard(),
                    messageStatus = MessageStatuses.BLOCKED,
                )
            }
            val result = smsDispatch.send(to, text)
            return ToolOutcome(result.text, messageStatus = result.messageStatus)
        }
    }

    val composeSms: Tool = object : PreflightableTool {
        override val spec = ToolSpec(
            name = "compose_message",
            label = "Writing a message",
            risk = Risk.Handoff,
            description = "Open a pre-filled SMS draft for the user to review and send. ONLY use for SMS drafts; never " +
                "substitute SMS for another chat app, and never claim the message was sent.",
            parameters = schema(listOf("to", "text")) {
                string("to", "Exact phone number")
                string("text", "Complete message body")
                string("channel", "Optional requested channel; only SMS is allowed here")
            },
        )

        override suspend fun preflight(args: JsonObject): RoutePreflightResult {
            val channel = args.s("channel") ?: args.s("app")
            return when (val check = validateComposeSms(args.s("to"), args.s("text"), channel)) {
                is ComposeSmsValidation.Blocked -> RoutePreflightResult(
                    available = false,
                    reason = check.message,
                    unavailableForTurn = !channel.isNullOrBlank() && validateSmsChannel(channel) is SmsChannelValidation.Blocked,
                )
                is ComposeSmsValidation.Ready -> RoutePreflightResult(
                    available = true,
                    resolvedRecipient = check.to,
                    resolvedChannel = "SMS",
                    resolvedNumber = check.to,
                )
            }
        }

        override suspend fun run(args: JsonObject): ToolOutcome {
            val channel = args.s("channel") ?: args.s("app")
            val valid = when (val check = validateComposeSms(args.s("to"), args.s("text"), channel)) {
                is ComposeSmsValidation.Blocked -> return ToolOutcome(check.message, messageStatus = MessageStatuses.BLOCKED)
                is ComposeSmsValidation.Ready -> check
            }
            val ok = launchComposeSms(valid.to, valid.text)
            return if (ok) {
                ToolOutcome("Opened an SMS draft to ${valid.to} for your review. Nothing has been sent.")
            } else {
                ToolOutcome("No SMS app opened. Nothing was drafted or sent.", messageStatus = MessageStatuses.BLOCKED)
            }
        }
    }
}
