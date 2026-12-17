package bhupendra.morphy.scout

import android.app.Service
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.UserHandle
import bhupendra.morphy.BuildConfig
import bhupendra.morphy.MorphyApp
import bhupendra.morphy.core.bridge.BridgeSecurityPolicy
import bhupendra.morphy.core.bridge.MorphyBridgeContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Bound IPC bridge exposing sanitized Morphy home/conversation/context snapshots and explicit
 * user-initiated commands to the verified Scout Launcher3 Quickstep package on the same user profile.
 */
class MorphyLauncherBridgeService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val subscribers = CopyOnWriteArraySet<Messenger>()
    private val host by lazy { (application as MorphyApp).graph.scoutHost }

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (!isCallerTrusted(Binder.getCallingUid())) {
                android.util.Log.w(TAG, "Rejected untrusted bridge caller uid=${Binder.getCallingUid()} what=${msg.what}")
                return
            }
            val data = msg.data
            when (msg.what) {
                MorphyBridgeContract.MSG_SUBSCRIBE -> {
                    msg.replyTo?.let { reply ->
                        subscribers.add(reply)
                        host.ensureStarted()
                        sendSnapshot(reply, MorphyBridgeContract.encodeSnapshot(host.snapshot.value))
                    }
                }
                MorphyBridgeContract.MSG_UNSUBSCRIBE -> msg.replyTo?.let { subscribers.remove(it) }
                MorphyBridgeContract.MSG_REQUEST_SNAPSHOT -> {
                    msg.replyTo?.let { sendSnapshot(it, MorphyBridgeContract.encodeSnapshot(host.snapshot.value)) }
                }
                MorphyBridgeContract.MSG_SUBMIT_PROMPT -> {
                    val text = data.getString(MorphyBridgeContract.KEY_TEXT).orEmpty()
                    host.submitPrompt(text)
                }
                MorphyBridgeContract.MSG_SET_DRAFT -> {
                    host.setDraft(data.getString(MorphyBridgeContract.KEY_TEXT).orEmpty())
                }
                MorphyBridgeContract.MSG_STOP_AGENT -> host.stopAgent()
                MorphyBridgeContract.MSG_STOP_WORKSPACE -> {
                    data.getString(MorphyBridgeContract.KEY_ID)?.let(host::stopWorkspace)
                }
                MorphyBridgeContract.MSG_CLEAR_CONVERSATION -> host.clearConversation()
                MorphyBridgeContract.MSG_RESUME_CONVERSATION -> {
                    data.getString(MorphyBridgeContract.KEY_ID)?.let(host::resumeConversation)
                }
                MorphyBridgeContract.MSG_REOPEN_PARKED -> host.reopenParked()
                MorphyBridgeContract.MSG_ON_HOME -> host.onHome()
                MorphyBridgeContract.MSG_DISMISS_CANVAS_ITEM -> {
                    data.getString(MorphyBridgeContract.KEY_KEY)?.let(host::dismissCanvasItem)
                }
                MorphyBridgeContract.MSG_PERFORM_ACTION -> {
                    val json = data.getString(MorphyBridgeContract.KEY_ACTION_JSON) ?: return
                    val fromKey = data.getString(MorphyBridgeContract.KEY_KEY)
                    host.performActionJson(json, fromKey)
                }
                MorphyBridgeContract.MSG_ANSWER_FORM -> {
                    val id = data.getString(MorphyBridgeContract.KEY_ID) ?: return
                    host.answerForm(id, data.getString(MorphyBridgeContract.KEY_JSON))
                }
                MorphyBridgeContract.MSG_MEDIA_COMMAND -> {
                    val id = data.getString(MorphyBridgeContract.KEY_ID) ?: return
                    val cmd = data.getString(MorphyBridgeContract.KEY_COMMAND) ?: return
                    host.mediaCommand(id, cmd)
                }
                MorphyBridgeContract.MSG_FOR_YOU_COMMAND -> {
                    val id = data.getString(MorphyBridgeContract.KEY_ID) ?: return
                    val cmd = data.getString(MorphyBridgeContract.KEY_COMMAND) ?: return
                    host.forYouCommand(id, cmd, data.getString(MorphyBridgeContract.KEY_TEXT))
                }
                MorphyBridgeContract.MSG_KEEP_TRACK -> {
                    data.getString(MorphyBridgeContract.KEY_KEY)?.let(host::keepTrack)
                }
                MorphyBridgeContract.MSG_DELETE_CONVERSATION -> {
                    data.getString(MorphyBridgeContract.KEY_ID)?.let(host::deleteConversation)
                }
                MorphyBridgeContract.MSG_OPEN_SURFACE -> {
                    val mode = data.getString(MorphyBridgeContract.KEY_MODE)
                        ?: MorphyBridgeContract.MODE_CONVERSATION
                    val draft = data.getString(MorphyBridgeContract.KEY_TEXT).orEmpty()
                    val convId = data.getString(MorphyBridgeContract.KEY_ID)
                    host.openSurface(mode, draft, convId)
                }
                MorphyBridgeContract.MSG_READ_ALOUD -> {
                    data.getString(MorphyBridgeContract.KEY_KEY)?.let(host::readAloud)
                }
                MorphyBridgeContract.MSG_OPEN_KEPT -> {
                    data.getString(MorphyBridgeContract.KEY_KEY)?.let(host::openKept)
                }
                MorphyBridgeContract.MSG_DELETE_KEPT -> {
                    data.getString(MorphyBridgeContract.KEY_KEY)?.let(host::deleteKept)
                }
                MorphyBridgeContract.MSG_OPEN_LATER -> {
                    data.getString(MorphyBridgeContract.KEY_KEY)?.let(host::openLater)
                }
                MorphyBridgeContract.MSG_CLEAR_LATER -> host.clearLater()
                MorphyBridgeContract.MSG_RUN_ACTIVE_RULE -> {
                    val id = data.getString(MorphyBridgeContract.KEY_ID) ?: return
                    val cmd = data.getString(MorphyBridgeContract.KEY_COMMAND) ?: return
                    host.runActiveRule(id, cmd)
                }
                MorphyBridgeContract.MSG_ACK_EMERGENCY -> {
                    val cmd = data.getString(MorphyBridgeContract.KEY_COMMAND) ?: "ack"
                    host.ackEmergency(cmd)
                }
            }
        }
    }

    private val messenger = Messenger(incomingHandler)

    override fun onCreate() {
        super.onCreate()
        host.ensureStarted()
        serviceScope.launch {
            host.snapshot.collect { snap ->
                if (subscribers.isEmpty()) return@collect
                val encoded = MorphyBridgeContract.encodeSnapshot(snap)
                for (sub in subscribers) {
                    sendSnapshot(sub, encoded)
                }
            }
        }
        serviceScope.launch {
            host.events.collect { ev ->
                if (subscribers.isEmpty()) return@collect
                val msg = Message.obtain(null, MorphyBridgeContract.MSG_EVENT).apply {
                    data = Bundle().apply {
                        when (ev) {
                            is ScoutBridgeEvent.Toast -> {
                                putString(MorphyBridgeContract.KEY_EVENT_KIND, "toast")
                                putString(MorphyBridgeContract.KEY_TEXT, ev.message)
                            }
                            is ScoutBridgeEvent.OpenSurface -> {
                                putString(MorphyBridgeContract.KEY_EVENT_KIND, "open_surface")
                                putString(MorphyBridgeContract.KEY_MODE, ev.mode)
                                putString(MorphyBridgeContract.KEY_TEXT, ev.draft)
                                ev.conversationId?.let { putString(MorphyBridgeContract.KEY_ID, it) }
                            }
                        }
                    }
                }
                for (sub in subscribers) {
                    runCatching { sub.send(Message.obtain(msg)) }.onFailure { subscribers.remove(sub) }
                }
                msg.recycle()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action != null && intent.action != MorphyBridgeContract.ACTION_LAUNCHER_BRIDGE) {
            return null
        }
        return messenger.binder
    }

    override fun onDestroy() {
        subscribers.clear()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun sendSnapshot(target: Messenger, encodedSnapshot: String) {
        val msg = Message.obtain(null, MorphyBridgeContract.MSG_SNAPSHOT).apply {
            data = Bundle().apply {
                putInt(MorphyBridgeContract.KEY_PROTOCOL_VERSION, MorphyBridgeContract.PROTOCOL_VERSION)
                putString(MorphyBridgeContract.KEY_SNAPSHOT_JSON, encodedSnapshot)
            }
        }
        try {
            target.send(msg)
        } catch (_: RemoteException) {
            subscribers.remove(target)
        }
    }

    private fun isCallerTrusted(callingUid: Int): Boolean {
        val pkgs = packageManager.getPackagesForUid(callingUid)?.toSet().orEmpty()
        val callerUser = UserHandle.getUserHandleForUid(callingUid)
        val selfUser = Process.myUserHandle()
        if (callerUser != selfUser) return false
        val matchedPkg = pkgs.firstOrNull { it in MorphyBridgeContract.ALLOWED_LAUNCHER_PACKAGES }
            ?: return false
        val info = runCatching {
            packageManager.getPackageInfo(matchedPkg, PackageManager.GET_SIGNING_CERTIFICATES)
        }.getOrNull() ?: return false
        val isSystem = (info.applicationInfo?.flags ?: 0) and
            (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        val callerSigners = signerDigests(info)
        val selfSigners = runCatching {
            signerDigests(packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES))
        }.getOrDefault(emptySet())
        val trustedManifestSigners = runCatching {
            val meta = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA).metaData
            meta?.getString(META_LAUNCHER_SIGNERS).orEmpty()
                .split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        }.getOrDefault(emptySet())
        return BridgeSecurityPolicy.isTrustedLauncherCaller(
            BridgeSecurityPolicy.CallerCheck(
                packagesForUid = pkgs,
                callerUserId = callerUser.hashCode(),
                selfUserId = selfUser.hashCode(),
                isSystemApp = isSystem,
                callerSignerSha256 = callerSigners,
                trustedSignerSha256 = trustedManifestSigners,
                allowSameSignerDebug = BuildConfig.DEBUG,
                selfSignerSha256 = selfSigners,
            )
        )
    }

    private fun signerDigests(info: android.content.pm.PackageInfo): Set<String> {
        val signingInfo = info.signingInfo ?: return emptySet()
        val sigs = if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners
        else signingInfo.signingCertificateHistory
        return sigs.orEmpty().map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    companion object {
        private const val TAG = "MorphyBridgeService"
        private const val META_LAUNCHER_SIGNERS = "bhupendra.morphy.pilot.LAUNCHER_SIGNER_SHA256"
    }
}
