package com.smartremote.companion

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

class ScreenShareService : Service() {

    companion object {
        const val ACTION_START = "com.smartremote.companion.START"
        const val ACTION_STOP = "com.smartremote.companion.STOP"
        const val EXTRA_SESSION_ID = "sessionId"
        const val EXTRA_PAIR_TOKEN = "pairToken"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"

        private const val CHANNEL_ID = "smart_remote_share_channel"
        private const val NOTIF_ID = 101

        @Volatile
        var isSharing: Boolean = false
            private set

        @Volatile
        var currentStatusText: String = "Disconnected"
            private set

        var onStatusChanged: ((String, Boolean) -> Unit)? = null
    }

    private val auth = FirebaseAuth.getInstance()
    private val db = FirebaseFirestore.getInstance()

    private var sessionId: String = ""
    private var pairToken: String = ""
    private var eglBase: EglBase? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var videoCapturer: VideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null

    private var sessionListener: ListenerRegistration? = null
    private var iceListener: ListenerRegistration? = null
    private var commandListener: ListenerRegistration? = null
    private var remoteDescSet = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAndCleanup("Stopped by user")
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_START) {
            val sId = intent.getStringExtra(EXTRA_SESSION_ID) ?: ""
            val pTok = intent.getStringExtra(EXTRA_PAIR_TOKEN) ?: ""
            val resCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            val resData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }

            if (sId.isBlank() || pTok.isBlank() || resCode != Activity.RESULT_OK || resData == null) {
                stopAndCleanup("Missing screen capture permission")
                return START_NOT_STICKY
            }

            // Must call startForeground with MEDIA_PROJECTION BEFORE creating MediaProjection on Android 14+
            createNotificationChannel()
            val notif = buildNotification("Sharing screen (Session $sId)")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIF_ID, notif)
            }

            sessionId = sId
            pairToken = pTok
            isSharing = true
            updateStatus("Connecting to session $sId...", true)

            authenticateAndClaim(resData)
        }
        return START_NOT_STICKY
    }

    private fun updateStatus(msg: String, sharing: Boolean) {
        currentStatusText = msg
        isSharing = sharing
        onStatusChanged?.invoke(msg, sharing)
    }

    private fun authenticateAndClaim(projectionData: Intent) {
        val current = auth.currentUser
        if (current != null) {
            claimSessionAndStartWebRtc(current.uid, projectionData)
        } else {
            auth.signInAnonymously()
                .addOnSuccessListener { res ->
                    val uid = res.user?.uid ?: ""
                    claimSessionAndStartWebRtc(uid, projectionData)
                }
                .addOnFailureListener { e ->
                    stopAndCleanup("Auth failed: ${e.localizedMessage}")
                }
        }
    }

    private fun claimSessionAndStartWebRtc(uid: String, projectionData: Intent) {
        val docRef = db.collection("supportSessions").document(sessionId)
        docRef.get().addOnSuccessListener { snap ->
            if (!snap.exists()) {
                stopAndCleanup("Invalid session code")
                return@addOnSuccessListener
            }
            if (snap.getString("pairToken") != pairToken) {
                stopAndCleanup("Invalid pairing token")
                return@addOnSuccessListener
            }
            if (snap.getString("status") != "waiting") {
                stopAndCleanup("Session is no longer waiting")
                return@addOnSuccessListener
            }

            val updates = mapOf(
                "receiverUid" to uid,
                "status" to "active",
                "permissions" to mapOf(
                    "screenShare" to true,
                    "remoteTouch" to RemoteAccessibilityService.isEnabled()
                )
            )
            docRef.update(updates)
                .addOnSuccessListener {
                    startWebRtc(projectionData)
                    listenToSessionAndCommands()
                }
                .addOnFailureListener { e ->
                    stopAndCleanup("Could not claim session: ${e.localizedMessage}")
                }
        }.addOnFailureListener { e ->
            stopAndCleanup("Network error: ${e.localizedMessage}")
        }
    }

    private fun startWebRtc(projectionData: Intent) {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions()
        )
        eglBase = EglBase.create()
        val eglCtx = eglBase!!.eglBaseContext

        peerConnectionFactory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglCtx, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglCtx))
            .createPeerConnectionFactory()

        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
        )
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers)

        peerConnection = peerConnectionFactory!!.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate != null && sessionId.isNotBlank()) {
                    val map = mapOf(
                        "from" to "receiver",
                        "candidate" to mapOf(
                            "sdpMid" to candidate.sdpMid,
                            "sdpMLineIndex" to candidate.sdpMLineIndex,
                            "candidate" to candidate.sdp
                        ),
                        "createdAtMs" to System.currentTimeMillis()
                    )
                    db.collection("supportSessions").document(sessionId).collection("iceCandidates").add(map)
                }
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                if (state == PeerConnection.IceConnectionState.CONNECTED) {
                    updateStatus("Live Screen Connected ($sessionId)", true)
                } else if (state == PeerConnection.IceConnectionState.DISCONNECTED || state == PeerConnection.IceConnectionState.FAILED) {
                    updateStatus("Connection state: ${state.name}", true)
                }
            }

            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(p0: RtpReceiver?, p1: Array<out MediaStream>?) {}
        })

        videoCapturer = ScreenCapturerAndroid(projectionData, object : MediaProjection.Callback() {
            override fun onStop() {
                stopAndCleanup("Screen capture stopped by system")
            }
        })

        surfaceTextureHelper = SurfaceTextureHelper.create("ScreenCaptureThread", eglCtx)
        videoSource = peerConnectionFactory!!.createVideoSource(true)
        videoCapturer!!.initialize(surfaceTextureHelper, applicationContext, videoSource!!.capturerObserver)
        videoCapturer!!.startCapture(720, 1280, 15)

        localVideoTrack = peerConnectionFactory!!.createVideoTrack("SCREEN_TRACK", videoSource)
        peerConnection!!.addTrack(localVideoTrack, listOf("SCREEN_STREAM"))

        peerConnection!!.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null) return
                peerConnection?.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        val offerMap = mapOf("type" to sdp.type.canonicalForm(), "sdp" to sdp.description)
                        db.collection("supportSessions").document(sessionId).update("offer", offerMap)
                        updateStatus("Waiting for Admin viewer...", true)
                    }
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                    override fun onSetFailure(p0: String?) {}
                }, sdp)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(err: String?) { stopAndCleanup("Offer failed: $err") }
            override fun onSetFailure(p0: String?) {}
        }, MediaConstraints())
    }

    private fun listenToSessionAndCommands() {
        val docRef = db.collection("supportSessions").document(sessionId)

        sessionListener = docRef.addSnapshotListener { snap, _ ->
            if (snap == null || !snap.exists()) {
                stopAndCleanup("Session closed")
                return@addSnapshotListener
            }
            if (snap.getString("status") == "ended") {
                stopAndCleanup("Disconnected by Admin")
                return@addSnapshotListener
            }
            val ans = snap.get("answer") as? Map<*, *>
            val ansSdp = ans?.get("sdp") as? String
            if (!remoteDescSet && !ansSdp.isNullOrBlank()) {
                remoteDescSet = true
                val sd = SessionDescription(SessionDescription.Type.ANSWER, ansSdp)
                peerConnection?.setRemoteDescription(object : SdpObserver {
                    override fun onSetSuccess() {}
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                    override fun onSetFailure(p0: String?) {}
                }, sd)
            }
        }

        iceListener = docRef.collection("iceCandidates").addSnapshotListener { snap, _ ->
            snap?.documentChanges?.forEach { chg ->
                if (chg.type == DocumentChange.Type.ADDED) {
                    val d = chg.document.data
                    if (d["from"] == "admin") {
                        val c = d["candidate"] as? Map<*, *>
                        val sdpMid = c?.get("sdpMid") as? String
                        val idx = (c?.get("sdpMLineIndex") as? Number)?.toInt() ?: 0
                        val candStr = c?.get("candidate") as? String
                        if (sdpMid != null && candStr != null) {
                            peerConnection?.addIceCandidate(IceCandidate(sdpMid, idx, candStr))
                        }
                    }
                }
            }
        }

        commandListener = docRef.collection("commands").addSnapshotListener { snap, _ ->
            snap?.documentChanges?.forEach { chg ->
                if (chg.type == DocumentChange.Type.ADDED) {
                    val cmd = chg.document.data
                    val acc = RemoteAccessibilityService.instance
                    if (acc != null) {
                        when (cmd["type"] as? String) {
                            "tap" -> {
                                val x = (cmd["x"] as? Number)?.toDouble() ?: 0.5
                                val y = (cmd["y"] as? Number)?.toDouble() ?: 0.5
                                acc.performTap(x, y)
                            }
                            "swipe" -> {
                                val x1 = (cmd["x"] as? Number)?.toDouble() ?: 0.5
                                val y1 = (cmd["y"] as? Number)?.toDouble() ?: 0.5
                                val x2 = (cmd["x2"] as? Number)?.toDouble() ?: 0.5
                                val y2 = (cmd["y2"] as? Number)?.toDouble() ?: 0.5
                                acc.performSwipe(x1, y1, x2, y2)
                            }
                            "back", "home", "recents" -> acc.performNav(cmd["type"] as String)
                        }
                    }
                    chg.document.reference.delete()
                }
            }
        }
    }

    private fun stopAndCleanup(reason: String) {
        val sid = sessionId
        sessionId = ""
        remoteDescSet = false

        sessionListener?.remove(); sessionListener = null
        iceListener?.remove(); iceListener = null
        commandListener?.remove(); commandListener = null

        if (sid.isNotBlank()) {
            db.collection("supportSessions").document(sid).update(
                mapOf(
                    "status" to "ended",
                    "permissions.screenShare" to false,
                    "permissions.remoteTouch" to false
                )
            )
        }

        try { videoCapturer?.stopCapture() } catch (_: Exception) {}
        try { videoCapturer?.dispose() } catch (_: Exception) {}
        videoCapturer = null
        try { surfaceTextureHelper?.dispose() } catch (_: Exception) {}
        surfaceTextureHelper = null
        try { videoSource?.dispose() } catch (_: Exception) {}
        videoSource = null
        try { peerConnection?.close() } catch (_: Exception) {}
        peerConnection = null
        try { peerConnectionFactory?.dispose() } catch (_: Exception) {}
        peerConnectionFactory = null
        try { eglBase?.release() } catch (_: Exception) {}
        eglBase = null

        updateStatus(reason, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Remote Screen Share", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = Intent(this, ScreenShareService::class.java).apply { action = ACTION_STOP }
        val stopFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val stopPending = PendingIntent.getService(this, 1, stopIntent, stopFlags)

        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(this, 2, openIntent, stopFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Smart Remote Control Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Sharing", stopPending)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isSharing) stopAndCleanup("Service destroyed")
    }
}
