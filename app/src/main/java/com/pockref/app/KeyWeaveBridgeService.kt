package com.pockref.app

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.view.MotionEvent
import androidx.compose.runtime.mutableStateOf
import java.security.MessageDigest
import java.security.SecureRandom

private const val KEYWEAVE = "com.knj.keyweave"
private const val RELEASE_SHA256 = "2f36617666961d1d4ef6bc70349903275028818cfca54ee66579013b0c4bc368"

// Window and Messenger callbacks are serialized on the main looper. The window
// can exist before binding and must survive a client disconnect.
internal object KeyWeaveWindow {
    val highlighted = mutableStateOf(false)
    private var nextSession = SecureRandom().nextInt(Int.MAX_VALUE)
    var session = 0
        private set
    var event = "close"
        private set
    var lastTouchInside = false
        private set
    var notifyClient: (() -> Unit)? = null
    private var dispatch: ((String) -> String?)? = null

    fun open(context: Context, handler: (String) -> String?) {
        nextSession = if (nextSession == Int.MAX_VALUE) 1 else nextSession + 1
        session = nextSession
        dispatch = handler
        publish("open")
        context.sendBroadcast(Intent("com.knj.keyweave.POCKREF_AVAILABLE").setPackage(KEYWEAVE))
    }

    fun close() {
        if (session == 0) return
        session = 0
        dispatch = null
        publish("close")
    }

    fun input(action: Int) {
        if (session == 0) return
        when (action) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                if (event != "enter") publish("enter")
            }
            MotionEvent.ACTION_HOVER_EXIT -> if (event != "exit") publish("exit")
            MotionEvent.ACTION_DOWN -> publish("touch")
            MotionEvent.ACTION_OUTSIDE -> publish("outside")
        }
    }

    private fun publish(value: String) {
        event = value
        when (value) {
            "touch" -> lastTouchInside = true
            "outside", "open", "close" -> lastTouchInside = false
        }
        if (value == "open" || value == "close") highlighted.value = false
        notifyClient?.invoke()
    }

    fun execute(requestSession: Int, action: String?): String? {
        val handler = dispatch ?: return "window_closed"
        if (requestSession != session) return "stale_session"
        if (action.isNullOrBlank()) return "invalid_action"
        return handler(action)
    }
}

class KeyWeaveBridgeService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val incoming = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (!bound || !trusted(msg.sendingUid)) return
            when (msg.what) {
                1 -> subscribe(msg.replyTo ?: return)
                2 -> if (client != null) action(msg)
                3 -> if (client != null) {
                    KeyWeaveWindow.highlighted.value = msg.arg1 == 1 && KeyWeaveWindow.session != 0
                }
                4 -> unsubscribe()
            }
        }
    })
    private var bound = false
    private var client: Messenger? = null
    private var death: IBinder.DeathRecipient? = null

    @Suppress("DEPRECATION")
    private fun trusted(uid: Int): Boolean = try {
        val pm = packageManager
        if (uid < 0 || pm.getPackageUid(KEYWEAVE, 0) != uid) false
        else if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
            pm.checkSignatures(packageName, KEYWEAVE) == PackageManager.SIGNATURE_MATCH
        ) true
        else {
            val signatures = if (Build.VERSION.SDK_INT >= 28) {
                pm.getPackageInfo(KEYWEAVE, PackageManager.GET_SIGNING_CERTIFICATES)
                    .signingInfo?.apkContentsSigners
            } else pm.getPackageInfo(KEYWEAVE, PackageManager.GET_SIGNATURES).signatures
            val signer = signatures?.singleOrNull()
            signer != null && MessageDigest.getInstance("SHA-256").digest(signer.toByteArray())
                .joinToString("") { "%02x".format(it) } == RELEASE_SHA256
        }
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    override fun onBind(intent: Intent): IBinder {
        bound = true
        return incoming.binder
    }

    override fun onUnbind(intent: Intent): Boolean {
        bound = false
        unsubscribe()
        return false
    }

    override fun onDestroy() {
        bound = false
        unsubscribe()
        super.onDestroy()
    }

    private fun subscribe(target: Messenger) {
        unsubscribe()
        val recipient = IBinder.DeathRecipient {
            main.post { if (client === target) unsubscribe() }
        }
        try {
            target.binder.linkToDeath(recipient, 0)
        } catch (_: RemoteException) {
            return
        }
        client = target
        death = recipient
        KeyWeaveWindow.notifyClient = ::snapshot
        snapshot()
    }

    private fun unsubscribe() {
        death?.let { client?.binder?.unlinkToDeath(it, 0) }
        death = null
        client = null
        KeyWeaveWindow.notifyClient = null
        KeyWeaveWindow.highlighted.value = false
    }

    private fun snapshot() {
        send(Message.obtain(null, 10).apply {
            data.putInt("session", KeyWeaveWindow.session)
            data.putString("event", KeyWeaveWindow.event)
            data.putBoolean("lastTouchInside", KeyWeaveWindow.lastTouchInside)
        })
    }

    private fun action(request: Message) {
        val failure = try {
            KeyWeaveWindow.execute(request.data.getInt("session"), request.data.getString("action"))
        } catch (_: RuntimeException) {
            "action_failed"
        }
        send(Message.obtain(null, 11, request.arg1, if (failure == null) 1 else 0).apply {
            data.putString("reason", failure.orEmpty())
        })
    }

    private fun send(message: Message) {
        try {
            client?.send(message)
        } catch (_: RemoteException) {
            unsubscribe()
        }
    }
}
