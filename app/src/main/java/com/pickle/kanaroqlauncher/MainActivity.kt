package com.pickle.kanaroqlauncher

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.Collator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** 연락처 목록 한 줄 (정렬·중복 제거용 내부 구조) */
private data class ContactRow(
    val id: Long,
    val name: String,
    val number: String,
    val digits: String,
    val type: String,
    val starred: Boolean
)

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    private val mainHandler = Handler(Looper.getMainLooper())

    // 화면(HTML/CSS/JS) 자동 업데이트(OTA) 전용 단일 작업 스레드
    private val otaExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var otaBusy = false
    @Volatile private var otaCanceled = false
    private var currentUiUrl: String = BUNDLED_UI_URL

    private var mediaPolling = false
    private var lastMediaJson = ""
    private var lastVolumeJson = ""

    private var mediaSessionManager: MediaSessionManager? = null
    private var activeSessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null

    private val listenerComponent: ComponentName by lazy {
        ComponentName(this, MediaNotificationListener::class.java)
    }

    private val androidAutoPackages = listOf(
        "com.zjinnova.zlink",
        "com.zjinnova.zlink5",
        "com.syu.carlink",
        "com.carlink",
        "net.easyconn",
        "com.google.android.projection.gearhead"
    )

    private val mediaPollRunnable = object : Runnable {
        override fun run() {
            if (!mediaPolling) return
            refreshMediaIfChanged(force = false)
            refreshVolumeIfChanged(force = false)
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestLocationPermissionIfNeeded()

        webView = WebView(this).apply {
            setBackgroundColor(0xFF080C12.toInt())
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                setGeolocationEnabled(true)
                cacheMode = WebSettings.LOAD_DEFAULT
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                loadWithOverviewMode = true
                useWideViewPort = true
                mediaPlaybackRequiresUserGesture = false
                textZoom = 100
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    // 페이지가 새로 로드되면 캐시를 비우고 현재 상태를 즉시 밀어 준다.
                    lastMediaJson = ""
                    lastVolumeJson = ""
                    refreshMediaIfChanged(force = true)
                    refreshVolumeIfChanged(force = true)
                    pushPermissions()
                }

                // OTA 캐시(file://) 로드 실패 시 즉시 내장 assets 화면으로 안전 폴백 (빈 화면 방지)
                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request != null && request.isForMainFrame) handleMainFrameLoadFailure()
                }

                // 런처 화면은 내장 assets 와 내부 저장소 OTA 파일 밖으로 이동하지 않는다.
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val url = request?.url?.toString() ?: return false
                    return !isAllowedLocalUrl(url)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: GeolocationPermissions.Callback?
                ) {
                    callback?.invoke(origin, true, false)
                }
            }
            addJavascriptInterface(KanaroBridge(), "KanaroBridge")
        }
        loadUi(resolveInitialUiUrl())

        setContentView(webView)
        enterImmersiveMode()

        // AndroidX OnBackPressedDispatcher — 최신 방식으로 백 버튼 처리 (런처는 홈에서 종료하지 않음)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!::webView.isInitialized) return
                try {
                    webView.evaluateJavascript(
                        "(window.KanaroHandleBack && window.KanaroHandleBack()) || (window.showPage && window.showPage('home'))",
                        null
                    )
                } catch (_: Throwable) {
                    // 무시
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()

        MediaNotificationListener.onMediaEvent = {
            mainHandler.post { refreshMediaIfChanged(force = true) }
        }
        registerActiveSessionsListener()

        mediaPolling = true
        mainHandler.removeCallbacks(mediaPollRunnable)
        mainHandler.post(mediaPollRunnable)

        // 설정 화면에서 권한을 켜고 돌아온 경우 등 — 복귀 즉시 상태 푸시
        refreshMediaIfChanged(force = true)
        refreshVolumeIfChanged(force = true)
        pushPermissions()
        // 연락처 저장/통화 화면에서 돌아오면 JS 목록을 자동 새로고침
        pushJs("window.onResumeRefresh && window.onResumeRefresh()")
        // 하루 1회 조용한 화면 업데이트 확인 (네트워크 있을 때만)
        maybeRunAutoUiUpdateCheck()
    }

    override fun onPause() {
        super.onPause()
        mediaPolling = false
        mainHandler.removeCallbacks(mediaPollRunnable)
        MediaNotificationListener.onMediaEvent = null
        unregisterActiveSessionsListener()
    }

    override fun onDestroy() {
        mediaPolling = false
        otaCanceled = true
        mainHandler.removeCallbacksAndMessages(null)
        try { otaExecutor.shutdownNow() } catch (_: Throwable) { }
        MediaNotificationListener.onMediaEvent = null
        unregisterActiveSessionsListener()
        if (::webView.isInitialized) {
            try {
                webView.removeJavascriptInterface("KanaroBridge")
                webView.loadUrl("about:blank")
                webView.destroy()
            } catch (_: Throwable) {
                // 무시
            }
        }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CONTACTS) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            pushJs("window.onPermissionResult && window.onPermissionResult('contacts', $granted)")
        } else if (requestCode == REQ_CALL_LOG) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            pushJs("window.onPermissionResult && window.onPermissionResult('calllog', $granted)")
        }
    }

    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    private fun requestLocationPermissionIfNeeded() {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        if (fine != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION),
                REQ_LOCATION
            )
        }
    }

    // ---------------------------------------------------------------------
    // JS 푸시 / 공용 유틸
    // ---------------------------------------------------------------------

    private fun pushJs(script: String) {
        if (!::webView.isInitialized) return
        mainHandler.post {
            if (!::webView.isInitialized) return@post
            try {
                webView.evaluateJavascript(script, null)
            } catch (_: Throwable) {
                // WebView 가 이미 정리된 경우 무시
            }
        }
    }

    private fun toast(message: String) {
        mainHandler.post {
            try {
                Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
            } catch (_: Throwable) {
                // 무시
            }
        }
    }

    private fun pushPermissions() {
        val contacts = isContactsGranted()
        pushJs("window.onPermissionResult && window.onPermissionResult('contacts', $contacts)")
        val notif = hasNotificationPermissionInternal()
        pushJs("window.onPermissionResult && window.onPermissionResult('notification', $notif)")
        val callLog = isCallLogGranted()
        pushJs("window.onPermissionResult && window.onPermissionResult('calllog', $callLog)")
    }

    // ---------------------------------------------------------------------
    // 미디어 (MediaSessionManager + MediaController + AudioManager 폴백)
    // ---------------------------------------------------------------------

    private fun hasNotificationPermissionInternal(): Boolean {
        return try {
            if (NotificationManagerCompat.getEnabledListenerPackages(applicationContext).contains(packageName)) {
                return true
            }
            val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
            enabled.split(':').any { part ->
                val cn = ComponentName.unflattenFromString(part.trim())
                cn != null && cn.packageName == packageName && cn.className == listenerComponent.className
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun activeControllers(): List<MediaController> {
        if (!hasNotificationPermissionInternal()) return emptyList()
        val msm = mediaSessionManager
            ?: (getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager).also {
                mediaSessionManager = it
            }
        if (msm == null) return emptyList()
        return try {
            msm.getActiveSessions(listenerComponent)
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun preferredController(sessions: List<MediaController>): MediaController? {
        if (sessions.isEmpty()) return null
        return sessions.sortedWith(
            compareByDescending<MediaController> {
                val st = it.playbackState?.state
                st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING || st == PlaybackState.STATE_CONNECTING
            }.thenByDescending { it.playbackState?.lastPositionUpdateTime ?: 0L }
        ).firstOrNull()
    }

    private fun isMusicActive(): Boolean {
        return try {
            val audio = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            audio?.isMusicActive == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveAppLabel(pkg: String): String {
        if (pkg.isBlank()) return ""
        return try {
            @Suppress("DEPRECATION")
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Throwable) {
            pkg
        }
    }

    private fun buildMediaState(): JSONObject {
        val out = JSONObject()
        val access = hasNotificationPermissionInternal()
        val audioActive = isMusicActive()

        out.put("hasPermission", access)
        out.put("audioActive", audioActive)
        out.put("hasSession", false)
        out.put("title", "")
        out.put("artist", "")
        out.put("album", "")
        out.put("packageName", "")
        out.put("appName", "")
        out.put("state", "none")
        out.put("duration", 0L)
        out.put("position", 0L)
        out.put("speed", 0.0)

        if (!access) return out

        val controller = preferredController(activeControllers()) ?: return out

        val metadata = controller.metadata
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.takeIf { it.isNotBlank() }
            ?: ""
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.takeIf { it.isNotBlank() }
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)?.takeIf { it.isNotBlank() }
            ?: ""
        val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() } ?: ""
        val duration = (metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L).coerceAtLeast(0L)

        val pb = controller.playbackState
        val stateStr = when (pb?.state) {
            PlaybackState.STATE_PLAYING,
            PlaybackState.STATE_FAST_FORWARDING,
            PlaybackState.STATE_REWINDING,
            PlaybackState.STATE_SKIPPING_TO_NEXT,
            PlaybackState.STATE_SKIPPING_TO_PREVIOUS -> "playing"
            PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> "buffering"
            PlaybackState.STATE_PAUSED -> "paused"
            PlaybackState.STATE_STOPPED, PlaybackState.STATE_NONE, PlaybackState.STATE_ERROR -> "stopped"
            else -> if (pb == null) "stopped" else "paused"
        }
        val rawPosition = pb?.position ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN
        val position = if (rawPosition < 0L) 0L else rawPosition
        val speed = if (stateStr == "playing") {
            (pb?.playbackSpeed?.takeIf { it > 0f } ?: 1.0f).toDouble()
        } else {
            0.0
        }
        val pkg = controller.packageName ?: ""

        out.put("hasSession", true)
        out.put("title", title)
        out.put("artist", artist)
        out.put("album", album)
        out.put("packageName", pkg)
        out.put("appName", resolveAppLabel(pkg))
        out.put("state", stateStr)
        out.put("duration", duration)
        out.put("position", position)
        out.put("speed", speed)
        return out
    }

    private fun refreshMediaIfChanged(force: Boolean) {
        if (!::webView.isInitialized) return
        val json = try {
            buildMediaState().toString()
        } catch (_: Throwable) {
            return
        }
        if (!force && json == lastMediaJson) return
        lastMediaJson = json
        // JSONObject 출력은 그대로 JS 객체 리터럴로 사용할 수 있다. (U+2028/2029 만 추가 이스케이프)
        val safe = json.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        pushJs("window.onMediaUpdate && window.onMediaUpdate($safe)")
    }

    // ---------------------------------------------------------------------
    // 볼륨 (AudioManager STREAM_MUSIC)
    // ---------------------------------------------------------------------

    private fun buildVolumeState(): JSONObject {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val min = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            audio.getStreamMinVolume(AudioManager.STREAM_MUSIC)
        } else {
            0
        }
        val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val percent = Math.round(cur * 100.0 / max).toInt().coerceIn(0, 100)
        return JSONObject()
            .put("current", cur)
            .put("min", min)
            .put("max", max)
            .put("percent", percent)
            .put("muted", cur == 0)
    }

    private fun refreshVolumeIfChanged(force: Boolean) {
        if (!::webView.isInitialized) return
        val json = try {
            buildVolumeState().toString()
        } catch (_: Throwable) {
            return
        }
        if (!force && json == lastVolumeJson) return
        lastVolumeJson = json
        pushJs("window.onVolumeUpdate && window.onVolumeUpdate($json)")
    }

    private fun registerActiveSessionsListener() {
        if (!hasNotificationPermissionInternal()) return
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return
            mediaSessionManager = msm
            if (activeSessionsListener == null) {
                activeSessionsListener = MediaSessionManager.OnActiveSessionsChangedListener {
                    mainHandler.post { refreshMediaIfChanged(force = true) }
                }
            }
            val listener = activeSessionsListener ?: return
            // onResume 가 연속으로 불린 경우에도 중복 등록되지 않게 한 번 해제 후 등록
            try { msm.removeOnActiveSessionsChangedListener(listener) } catch (_: Throwable) { }
            msm.addOnActiveSessionsChangedListener(listener, listenerComponent)
        } catch (_: Throwable) {
            // 권한이 막 회수된 경우 등 — 폴링으로 계속 동작
        }
    }

    private fun unregisterActiveSessionsListener() {
        val listener = activeSessionsListener ?: return
        try {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(listener)
        } catch (_: Throwable) {
            // 무시
        }
    }

    // ---------------------------------------------------------------------
    // 연락처 (ContactsContract)
    // ---------------------------------------------------------------------

    private fun isContactsGranted(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun normalizeDigits(number: String): String {
        val trimmed = number.trim()
        var digits = trimmed.filter { it.isDigit() }
        if (trimmed.startsWith("+82") && digits.startsWith("82")) {
            digits = "0" + digits.substring(2)
        }
        return digits
    }

    private fun phoneTypeLabel(type: Int): String {
        return when (type) {
            ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE -> "휴대전화"
            ContactsContract.CommonDataKinds.Phone.TYPE_HOME -> "집"
            ContactsContract.CommonDataKinds.Phone.TYPE_WORK -> "직장"
            ContactsContract.CommonDataKinds.Phone.TYPE_MAIN -> "기본"
            ContactsContract.CommonDataKinds.Phone.TYPE_FAX_HOME,
            ContactsContract.CommonDataKinds.Phone.TYPE_FAX_WORK -> "팩스"
            else -> "전화"
        }
    }

    /**
     * ContactsContract.CommonDataKinds.Phone 에서 연락처를 읽어 JSONArray 문자열로 반환.
     * - 중복 제거(같은 연락처 + 같은 번호, 전체 중복 번호)
     * - 즐겨찾기(별표) 우선 → 이름 가나다순 정렬
     * - 최대 150건
     * JS 브리지 스레드에서 호출되므로 ContentResolver 조회를 그대로 수행해도 된다.
     */
    private fun queryContacts(query: String): String {
        val result = JSONArray()
        if (!isContactsGranted()) return result.toString()

        val q = query.trim()
        val qLower = q.lowercase(Locale.KOREAN)
        val qDigits = q.filter { it.isDigit() }

        try {
            val starredIds = HashSet<Long>()
            try {
                contentResolver.query(
                    ContactsContract.Contacts.CONTENT_URI,
                    arrayOf(ContactsContract.Contacts._ID),
                    "${ContactsContract.Contacts.STARRED}=1",
                    null,
                    null
                )?.use { cursor ->
                    val idx = cursor.getColumnIndex(ContactsContract.Contacts._ID)
                    if (idx >= 0) {
                        while (cursor.moveToNext()) starredIds.add(cursor.getLong(idx))
                    }
                }
            } catch (_: Throwable) {
                // 별표 조회 실패는 무시
            }

            val rows = ArrayList<ContactRow>()
            val seenContactNumbers = HashSet<String>()
            val seenDigits = HashSet<String>()

            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.TYPE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val typeIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
                if (idIdx >= 0 && numIdx >= 0) {
                    while (cursor.moveToNext()) {
                        val contactId = cursor.getLong(idIdx)
                        val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)?.trim().orEmpty()
                        val number = cursor.getString(numIdx)?.trim().orEmpty()
                        val digits = normalizeDigits(number)
                        if (digits.length < 3) continue
                        if (!seenContactNumbers.add("$contactId:$digits")) continue
                        if (!seenDigits.add(digits)) continue

                        if (q.isNotEmpty()) {
                            val nameMatch = name.isNotEmpty() && name.lowercase(Locale.KOREAN).contains(qLower)
                            val numMatch = qDigits.isNotEmpty() && digits.contains(qDigits)
                            if (!nameMatch && !numMatch) continue
                        }

                        val type = if (typeIdx >= 0) {
                            cursor.getInt(typeIdx)
                        } else {
                            ContactsContract.CommonDataKinds.Phone.TYPE_OTHER
                        }
                        rows.add(
                            ContactRow(
                                id = contactId,
                                name = if (name.isEmpty()) number else name,
                                number = number,
                                digits = digits,
                                type = phoneTypeLabel(type),
                                starred = starredIds.contains(contactId)
                            )
                        )
                    }
                }
            }

            val collator = Collator.getInstance(Locale.KOREAN)
            rows.sortWith(
                compareByDescending<ContactRow> { it.starred }
                    .thenBy(collator) { it.name }
                    .thenBy { it.digits }
            )

            val limit = minOf(rows.size, MAX_CONTACTS)
            for (i in 0 until limit) {
                val r = rows[i]
                result.put(
                    JSONObject()
                        .put("id", r.id)
                        .put("name", r.name)
                        .put("number", r.number)
                        .put("digits", r.digits)
                        .put("type", r.type)
                        .put("starred", r.starred)
                )
            }
        } catch (_: SecurityException) {
            // 권한이 도중에 회수된 경우 빈 목록
        } catch (_: Throwable) {
            // ContentProvider 오류 등 — 빈 목록
        }
        return result.toString()
    }

    // ---------------------------------------------------------------------
    // 최근 통화 (CallLog) + 연락처 저장 (시스템 연락처 추가 화면)
    // ---------------------------------------------------------------------

    private fun isCallLogGranted(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_CALL_LOG
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun callTypeInfo(type: Int): Pair<String, String> {
        return when (type) {
            CallLog.Calls.INCOMING_TYPE -> "incoming" to "수신"
            CallLog.Calls.OUTGOING_TYPE -> "outgoing" to "발신"
            CallLog.Calls.MISSED_TYPE -> "missed" to "부재중"
            CallLog.Calls.VOICEMAIL_TYPE -> "voicemail" to "음성사서함"
            CallLog.Calls.REJECTED_TYPE -> "rejected" to "거절"
            CallLog.Calls.BLOCKED_TYPE -> "blocked" to "차단"
            CallLog.Calls.ANSWERED_EXTERNALLY_TYPE -> "answered" to "외부 응답"
            else -> "other" to "통화"
        }
    }

    /**
     * CallLog.Calls 에서 최근 통화를 최대 50건(limit 제한) 읽어 JSONArray 문자열로 반환.
     * - READ_CALL_LOG 권한이 없으면 빈 배열 "[]"
     * - 최신순(DATE DESC)
     */
    private fun queryCallLogs(limitIn: Int): String {
        val result = JSONArray()
        if (!isCallLogGranted()) return result.toString()
        val limit = limitIn.coerceIn(1, MAX_CALL_LOGS)
        try {
            contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.DURATION
                ),
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                val numIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER)
                val nameIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)
                val typeIdx = cursor.getColumnIndex(CallLog.Calls.TYPE)
                val dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE)
                val durIdx = cursor.getColumnIndex(CallLog.Calls.DURATION)
                var count = 0
                while (cursor.moveToNext() && count < limit) {
                    val number = (if (numIdx >= 0) cursor.getString(numIdx) else null)?.trim().orEmpty()
                    val digits = normalizeDigits(number)
                    if (number.isEmpty() && digits.isEmpty()) continue
                    val name = (if (nameIdx >= 0) cursor.getString(nameIdx) else null)?.trim().orEmpty()
                    val typeInt = if (typeIdx >= 0) cursor.getInt(typeIdx) else 0
                    val (typeCode, typeLabel) = callTypeInfo(typeInt)
                    val date = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    val duration = if (durIdx >= 0) cursor.getLong(durIdx) else 0L
                    result.put(
                        JSONObject()
                            .put("name", name)
                            .put("number", number)
                            .put("digits", digits)
                            .put("type", typeCode)
                            .put("typeLabel", typeLabel)
                            .put("date", date)
                            .put("duration", duration)
                    )
                    count++
                }
            }
        } catch (_: SecurityException) {
            // 권한이 도중에 회수된 경우 빈 목록
        } catch (_: Throwable) {
            // ContentProvider 오류 등 — 빈 목록
        }
        return result.toString()
    }

    private fun launchYoutubeMusic() {
        try {
            val intent = packageManager.getLaunchIntentForPackage(YOUTUBE_MUSIC_PKG)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                toast("YouTube Music을 열었어요. 재생을 눌러 주세요")
            } else {
                toast("YouTube Music이 설치되어 있지 않아요")
            }
        } catch (_: Throwable) {
            toast("YouTube Music을 열지 못했어요")
        }
    }

    // ---------------------------------------------------------------------
    // 화면(Web UI) 자동 업데이트 — filesDir/ota/index.html 오프라인 우선 캐시
    // ---------------------------------------------------------------------

    private fun otaDir(): File = File(filesDir, "ota")
    private fun otaIndexFile(): File = File(otaDir(), "index.html")
    private fun otaMetaFile(): File = File(otaDir(), "meta.json")

    private fun isAllowedLocalUrl(url: String): Boolean {
        return url == "about:blank" ||
            url.startsWith(BUNDLED_UI_URL) ||
            url.startsWith("file://" + otaIndexFile().absolutePath)
    }

    private fun readOtaMeta(): JSONObject? {
        return try {
            val f = otaMetaFile()
            if (!f.isFile) return null
            val text = f.readText(Charsets.UTF_8)
            if (text.isBlank()) return null
            JSONObject(text)
        } catch (_: Throwable) {
            null
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.trim().removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.trim().removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    /**
     * OTA 캐시 유효성 검사:
     * 1) index.html 존재 + 비어 있지 않음 + 크기 제한
     * 2) KanaroBridge 스크립트와 최소 HTML 구조 포함
     * 3) meta.json 버전이 번들 버전보다 높거나 같음
     * 4) meta.json 의 sha256 과 실제 파일 해시 일치
     * 실패하면 즉시 내장 assets 화면을 사용한다 (벽돌/빈 화면 방지).
     */
    private fun isOtaValid(): Boolean {
        return try {
            val idx = otaIndexFile()
            if (!idx.isFile || idx.length() < 512L || idx.length() > MAX_UI_BYTES) return false
            val meta = readOtaMeta() ?: return false
            val ver = meta.optString("version").trim()
            val build = meta.optLong("build", -1L)
            if (ver.isEmpty() || build < 0L) return false
            if (build < BUNDLE_VERSION_CODE || compareVersions(ver, BUNDLE_VERSION_NAME) < 0) return false
            val expected = meta.optString("sha256").trim().lowercase(Locale.ROOT)
            if (expected.length == 64) {
                val actual = sha256Hex(idx.readBytes())
                if (actual != expected) return false
            }
            val html = idx.readText(Charsets.UTF_8)
            val lower = html.lowercase(Locale.ROOT)
            if (!html.contains("KanaroBridge")) return false
            if (!lower.contains("<html") && !lower.contains("<!doctype")) return false
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 현재 적용 중인 화면 정보 (versionName, versionCode, source) */
    private fun activeUiInfo(): Triple<String, Long, String> {
        val validMeta = if (isOtaValid()) readOtaMeta() else null
        return if (validMeta != null) {
            Triple(
                validMeta.optString("version", BUNDLE_VERSION_NAME),
                validMeta.optLong("build", BUNDLE_VERSION_CODE.toLong()),
                "ota"
            )
        } else {
            Triple(BUNDLE_VERSION_NAME, BUNDLE_VERSION_CODE.toLong(), "bundled")
        }
    }

    private fun resolveInitialUiUrl(): String {
        return if (isOtaValid()) Uri.fromFile(otaIndexFile()).toString() else BUNDLED_UI_URL
    }

    private fun loadUi(url: String) {
        if (!::webView.isInitialized) return
        currentUiUrl = url
        lastMediaJson = ""
        lastVolumeJson = ""
        try {
            webView.loadUrl(url)
        } catch (_: Throwable) {
            if (url != BUNDLED_UI_URL) {
                currentUiUrl = BUNDLED_UI_URL
                try { webView.loadUrl(BUNDLED_UI_URL) } catch (_: Throwable) { }
            }
        }
    }

    private fun handleMainFrameLoadFailure() {
        if (currentUiUrl != BUNDLED_UI_URL) {
            currentUiUrl = BUNDLED_UI_URL
            try {
                webView.loadUrl(BUNDLED_UI_URL)
                toast("업데이트 화면을 불러오지 못해 기본 화면으로 열었어요")
            } catch (_: Throwable) { }
        }
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            false
        }
    }

    private fun pushOtaStatus(state: String, message: String, version: String = "") {
        val obj = try {
            JSONObject().put("state", state).put("message", message).apply {
                if (version.isNotEmpty()) put("version", version)
            }
        } catch (_: Throwable) {
            return
        }
        val safe = obj.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        pushJs("window.onUiUpdateStatus && window.onUiUpdateStatus($safe)")
    }

    private fun isAllowedUpdateUrl(u: String): Boolean {
        return try {
            val uri = Uri.parse(u)
            uri.scheme == "https" && !uri.host.isNullOrBlank()
        } catch (_: Throwable) {
            false
        }
    }

    private fun downloadBytes(urlStr: String, timeoutMs: Int, maxBytes: Int): ByteArray {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("User-Agent", "KanaroQLauncher/$BUNDLE_VERSION_NAME")
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            val len = conn.contentLengthLong
            if (len > maxBytes) throw IOException("파일이 너무 커요")
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    total += r
                    if (total > maxBytes) throw IOException("파일이 너무 커요")
                    out.write(buf, 0, r)
                }
            }
            return out.toByteArray()
        } finally {
            try { conn.disconnect() } catch (_: Throwable) { }
        }
    }

    private fun replaceAtomically(src: File, dst: File): Boolean {
        return try {
            Files.move(
                src.toPath(), dst.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            )
            true
        } catch (_: Throwable) {
            try {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
                true
            } catch (_: Throwable) {
                try { src.renameTo(dst) } catch (_: Throwable) { false }
            }
        }
    }

    private fun startUiUpdateCheck(manual: Boolean) {
        if (otaBusy) {
            if (manual) pushOtaStatus("checking", "이미 업데이트를 확인하는 중이에요")
            return
        }
        otaBusy = true
        otaCanceled = false
        if (manual) pushOtaStatus("checking", "업데이트 서버를 확인하는 중...")
        try {
            otaExecutor.execute {
                try {
                    performUiUpdateCheck(manual)
                } catch (t: Throwable) {
                    if (manual) pushOtaStatus("error", "업데이트를 확인하지 못했어요 · ${t.message ?: "알 수 없는 오류"}")
                } finally {
                    otaBusy = false
                }
            }
        } catch (_: Throwable) {
            otaBusy = false
        }
    }

    private fun performUiUpdateCheck(manual: Boolean) {
        val prefs = getSharedPreferences(PREFS_OTA, MODE_PRIVATE)
        val timeout = if (manual) 5000 else 3000
        if (otaCanceled) return
        if (!isNetworkAvailable()) {
            prefs.edit().putLong("last_check_at", System.currentTimeMillis()).putString("last_result", "offline").apply()
            if (manual) pushOtaStatus("offline", "인터넷에 연결되어 있지 않아요")
            return
        }
        try {
            val manifestBytes = downloadBytes(DEFAULT_OTA_MANIFEST_URL, timeout, 64 * 1024)
            val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
            val mVersion = manifest.optString("version").trim()
            val mBuild = manifest.optLong("build", 0L)
            val mUrl = manifest.optString("url").trim()
            val mSha = manifest.optString("sha256").trim().lowercase(Locale.ROOT)
            val mNotes = manifest.optString("notes", "")
            if (mVersion.isEmpty() || mBuild <= 0L) throw IOException("version.json 형식이 올바르지 않아요")
            if (!isAllowedUpdateUrl(mUrl)) throw IOException("업데이트 주소가 https가 아니에요")
            if (!mSha.matches(Regex("^[0-9a-f]{64}$"))) throw IOException("sha256 값이 올바르지 않아요")

            val active = activeUiInfo()
            val curBuild = active.second
            val curVer = active.first
            if (mBuild < curBuild || (mBuild == curBuild && compareVersions(mVersion, curVer) <= 0)) {
                prefs.edit().putLong("last_check_at", System.currentTimeMillis()).putString("last_result", "up_to_date").apply()
                if (manual) pushOtaStatus("up_to_date", "최신 화면이에요 (v$curVer)")
                return
            }

            if (manual) pushOtaStatus("downloading", "새 화면 v$mVersion 내려받는 중...")
            val dir = otaDir()
            if (!dir.exists() && !dir.mkdirs()) throw IOException("저장 공간을 만들지 못했어요")
            val tmpIndex = File(dir, "index.html.tmp")
            val tmpMeta = File(dir, "meta.json.tmp")
            try {
                val data = downloadBytes(mUrl, timeout, MAX_UI_BYTES)
                if (data.isEmpty()) throw IOException("빈 파일이에요")
                val actualSha = sha256Hex(data)
                if (actualSha != mSha) throw IOException("무결성 검증에 실패했어요")
                val html = String(data, Charsets.UTF_8)
                val lower = html.lowercase(Locale.ROOT)
                if (!html.contains("KanaroBridge") || (!lower.contains("<html") && !lower.contains("<!doctype"))) {
                    throw IOException("올바른 화면 파일이 아니에요")
                }
                if (otaCanceled) return
                tmpIndex.writeBytes(data)
                val meta = JSONObject()
                    .put("version", mVersion)
                    .put("build", mBuild)
                    .put("sha256", actualSha)
                    .put("installedAt", System.currentTimeMillis())
                    .put("size", data.size.toLong())
                    .put("notes", mNotes)
                tmpMeta.writeText(meta.toString(), Charsets.UTF_8)
                // 임시 파일 저장 후 원자적 교체 — 실패 시 기존 파일 보존
                if (!replaceAtomically(tmpIndex, otaIndexFile())) throw IOException("화면 파일 교체에 실패했어요")
                if (!replaceAtomically(tmpMeta, otaMetaFile())) throw IOException("버전 정보 교체에 실패했어요")
                prefs.edit().putLong("last_check_at", System.currentTimeMillis()).putString("last_result", "updated:$mVersion").apply()
                if (manual) pushOtaStatus("done", "업데이트 완료 · 새 화면을 적용했어요 (v$mVersion)", mVersion)
                mainHandler.postDelayed({
                    loadUi(Uri.fromFile(otaIndexFile()).toString())
                    toast("화면을 v$mVersion 으로 업데이트했어요")
                }, if (manual) 1200L else 900L)
            } catch (t: Throwable) {
                try { if (tmpIndex.exists()) tmpIndex.delete() } catch (_: Throwable) { }
                try { if (tmpMeta.exists()) tmpMeta.delete() } catch (_: Throwable) { }
                throw t
            }
        } catch (t: Throwable) {
            prefs.edit().putLong("last_check_at", System.currentTimeMillis()).putString("last_result", "error").apply()
            if (manual) {
                val reason = when (t) {
                    is SocketTimeoutException -> "응답 시간이 초과됐어요"
                    is UnknownHostException -> "업데이트 서버를 찾을 수 없어요"
                    else -> t.message ?: "알 수 없는 오류"
                }
                pushOtaStatus("error", "업데이트를 확인하지 못했어요 · $reason")
            }
        } finally {
            prefs.edit().putLong("last_check_at", System.currentTimeMillis()).apply()
        }
    }

    /** 앱 실행 후 네트워크가 있을 때 하루 1회 조용히 새 화면 확인 (실패 시 무시, 화면 방해 없음) */
    private fun maybeRunAutoUiUpdateCheck() {
        if (otaBusy) return
        val prefs = getSharedPreferences(PREFS_OTA, MODE_PRIVATE)
        val today = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        if (prefs.getString("last_auto_day", "") == today) return
        if (!isNetworkAvailable()) return
        prefs.edit().putString("last_auto_day", today).apply()
        startUiUpdateCheck(false)
    }

    // ---------------------------------------------------------------------
    // WebView JS 브리지
    // ---------------------------------------------------------------------

    inner class KanaroBridge {

        @JavascriptInterface
        fun launchApp(packageName: String) {
            val pkg = packageName.trim()
            if (pkg.isEmpty()) {
                toast("앱 패키지 정보가 없어요")
                return
            }
            runOnUiThread {
                try {
                    val intent = packageManager.getLaunchIntentForPackage(pkg)
                    if (intent != null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(intent)
                    } else {
                        toast("앱이 설치되어 있지 않아요: $pkg")
                    }
                } catch (_: Throwable) {
                    toast("앱을 실행하지 못했어요: $pkg")
                }
            }
        }

        @JavascriptInterface
        fun launchAndroidAuto() {
            runOnUiThread {
                try {
                    for (pkg in androidAutoPackages) {
                        val intent = packageManager.getLaunchIntentForPackage(pkg)
                        if (intent != null) {
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(intent)
                            return@runOnUiThread
                        }
                    }
                    toast("안드로이드 오토(Zlink/Carlink) 앱을 찾지 못했어요.")
                } catch (_: Throwable) {
                    toast("안드로이드 오토를 실행하지 못했어요.")
                }
            }
        }

        @JavascriptInterface
        fun openSystemSettings() {
            runOnUiThread {
                try {
                    val intent = Intent(Settings.ACTION_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (_: Throwable) {
                    toast("시스템 설정을 열지 못했어요")
                }
            }
        }

        @JavascriptInterface
        fun openAppSettings() {
            runOnUiThread {
                try {
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null)
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    startActivity(intent)
                } catch (_: Throwable) {
                    try {
                        startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Throwable) {
                        toast("앱 설정을 열지 못했어요")
                    }
                }
            }
        }

        @JavascriptInterface
        fun hasNotificationAccess(): Boolean = hasNotificationPermissionInternal()

        @JavascriptInterface
        fun openNotificationAccessSettings() {
            runOnUiThread {
                try {
                    val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        "알림 액세스에서 '카나로 Q 런처'를 켜세요. 목록에 안 보이면 앱 정보 > 제한된 설정 허용"
                    } else {
                        "알림 액세스에서 '카나로 Q 런처'를 켜 주세요"
                    }
                    Toast.makeText(applicationContext, hint, Toast.LENGTH_LONG).show()
                } catch (_: Throwable) {
                    try {
                        startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Throwable) {
                        toast("알림 액세스 설정을 열지 못했어요")
                    }
                }
            }
        }

        @JavascriptInterface
        fun getMediaState(): String {
            return try {
                buildMediaState().toString()
            } catch (_: Throwable) {
                "{}"
            }
        }

        /**
         * play | pause | toggle | next | prev | stop
         * 1) 활성 MediaController.transportControls 우선
         * 2) 없으면 AudioManager.dispatchMediaKeyEvent (Android Auto / Bluetooth 재생에도 동작)
         * 3) 재생 요청인데 아무 소리도 시작되지 않으면 YouTube Music 실행 폴백
         */
        @JavascriptInterface
        fun mediaAction(action: String) {
            var act = action.trim().lowercase(Locale.ROOT)
            if (act == "toggle") {
                val controller = preferredController(activeControllers())
                val playing = if (controller != null) {
                    val st = controller.playbackState?.state
                    st == PlaybackState.STATE_PLAYING ||
                        st == PlaybackState.STATE_BUFFERING ||
                        st == PlaybackState.STATE_CONNECTING
                } else {
                    isMusicActive()
                }
                act = if (playing) "pause" else "play"
            }
            runOnUiThread {
                try {
                    val controller = preferredController(activeControllers())
                    if (controller != null) {
                        val tc = controller.transportControls
                        when (act) {
                            "play" -> tc.play()
                            "pause" -> tc.pause()
                            "next" -> tc.skipToNext()
                            "prev" -> tc.skipToPrevious()
                            "stop" -> tc.stop()
                            else -> return@runOnUiThread
                        }
                        mainHandler.postDelayed({
                            refreshMediaIfChanged(force = true)
                            refreshVolumeIfChanged(force = true)
                        }, 300L)
                        return@runOnUiThread
                    }

                    val keyCode = when (act) {
                        "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                        "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                        "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                        "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                        "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
                        else -> null
                    }
                    if (keyCode != null) {
                        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                        val now = SystemClock.uptimeMillis()
                        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
                    }

                    if (act == "play" || act == "toggle") {
                        mainHandler.postDelayed({
                            // 미디어 키로도 재생이 시작되지 않았으면 YouTube Music 폴백
                            if (activeControllers().isEmpty() && !isMusicActive()) {
                                launchYoutubeMusic()
                            } else {
                                refreshMediaIfChanged(force = true)
                            }
                        }, 600L)
                    } else {
                        mainHandler.postDelayed({ refreshMediaIfChanged(force = true) }, 300L)
                    }
                } catch (_: Throwable) {
                    toast("미디어를 제어하지 못했어요")
                }
            }
        }

        @JavascriptInterface
        fun getVolumeState(): String {
            return try {
                buildVolumeState().toString()
            } catch (_: Throwable) {
                "{}"
            }
        }

        @JavascriptInterface
        fun setMusicVolume(percent: Int) {
            val p = percent.coerceIn(0, 100)
            runOnUiThread {
                try {
                    val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val min = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        audio.getStreamMinVolume(AudioManager.STREAM_MUSIC)
                    } else {
                        0
                    }
                    val target = Math.round(p / 100.0 * max).toInt().coerceIn(min, max)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                    refreshVolumeIfChanged(force = true)
                } catch (_: Throwable) {
                    toast("볼륨을 조절하지 못했어요")
                }
            }
        }

        @JavascriptInterface
        fun hasContactsPermission(): Boolean = isContactsGranted()

        @JavascriptInterface
        fun requestContactsPermission() {
            runOnUiThread {
                if (isContactsGranted()) {
                    pushJs("window.onPermissionResult && window.onPermissionResult('contacts', true)")
                    return@runOnUiThread
                }
                try {
                    ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(Manifest.permission.READ_CONTACTS),
                        REQ_CONTACTS
                    )
                } catch (_: Throwable) {
                    toast("연락처 권한을 요청하지 못했어요")
                }
            }
        }

        @JavascriptInterface
        fun getContacts(query: String): String = queryContacts(query)

        @JavascriptInterface
        fun dialNumber(phone: String) {
            val raw = phone.trim()
            val cleaned = buildString {
                for (ch in raw) {
                    if (ch.isDigit() || ch == '+' || ch == '*' || ch == '#') append(ch)
                }
            }.take(24)
            val digitCount = cleaned.count { it.isDigit() }
            if (digitCount < 2) {
                toast("전화번호를 확인해 주세요")
                return
            }
            runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_DIAL).apply {
                        data = Uri.fromParts("tel", cleaned, null)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                    toast("전화 앱을 찾을 수 없어요")
                } catch (_: Throwable) {
                    toast("전화 앱을 열지 못했어요")
                }
            }
        }

        // ---- 최근 통화 / 연락처 저장 ----

        @JavascriptInterface
        fun hasCallLogPermission(): Boolean = isCallLogGranted()

        @JavascriptInterface
        fun requestCallLogPermission() {
            runOnUiThread {
                if (isCallLogGranted()) {
                    pushJs("window.onPermissionResult && window.onPermissionResult('calllog', true)")
                    return@runOnUiThread
                }
                try {
                    ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(Manifest.permission.READ_CALL_LOG),
                        REQ_CALL_LOG
                    )
                } catch (_: Throwable) {
                    toast("최근 통화 권한을 요청하지 못했어요")
                }
            }
        }

        @JavascriptInterface
        fun getCallLogs(limit: Int): String = queryCallLogs(limit)

        /**
         * 시스템 연락처 추가 화면을 번호(와 이름)가 채워진 채로 연다.
         * WRITE_CONTACTS 권한 없이 ACTION_INSERT + RawContacts.CONTENT_TYPE 사용 (가장 안전).
         */
        @JavascriptInterface
        fun addContact(name: String, phone: String) {
            val nm = name.trim().take(80)
            val cleaned = buildString {
                for (ch in phone.trim()) {
                    if (ch.isDigit() || ch == '+' || ch == '*' || ch == '#') append(ch)
                }
            }.take(24)
            if (phone.isNotBlank() && cleaned.count { it.isDigit() } < 2) {
                toast("전화번호를 확인해 주세요")
                return
            }
            runOnUiThread {
                try {
                    val intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
                        type = ContactsContract.RawContacts.CONTENT_TYPE
                        if (cleaned.isNotEmpty()) putExtra(ContactsContract.Intents.Insert.PHONE, cleaned)
                        if (nm.isNotEmpty()) putExtra(ContactsContract.Intents.Insert.NAME, nm)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                    toast("연락처 앱을 찾을 수 없어요")
                } catch (_: Throwable) {
                    toast("연락처 저장 화면을 열지 못했어요")
                }
            }
        }

        // ---- 화면 자동 업데이트 (OTA) ----

        @JavascriptInterface
        fun getUiVersionInfo(): String {
            return try {
                val prefs = getSharedPreferences(PREFS_OTA, MODE_PRIVATE)
                val active = activeUiInfo()
                val validMeta = if (active.third == "ota") readOtaMeta() else null
                JSONObject()
                    .put("bundled", BUNDLE_VERSION_NAME)
                    .put("bundledBuild", BUNDLE_VERSION_CODE)
                    .put("active", active.first)
                    .put("activeBuild", active.second)
                    .put("source", active.third)
                    .put("otaVersion", validMeta?.optString("version") ?: "")
                    .put("otaBuild", validMeta?.optLong("build") ?: 0L)
                    .put("installedAt", validMeta?.optLong("installedAt") ?: 0L)
                    .put("notes", validMeta?.optString("notes") ?: "")
                    .put("manifestUrl", DEFAULT_OTA_MANIFEST_URL)
                    .put("checking", otaBusy)
                    .put("lastCheckAt", prefs.getLong("last_check_at", 0L))
                    .put("lastResult", prefs.getString("last_result", ""))
                    .toString()
            } catch (_: Throwable) {
                "{}"
            }
        }

        @JavascriptInterface
        fun checkUiUpdate() {
            startUiUpdateCheck(true)
        }

        @JavascriptInterface
        fun resetUiToBundled() {
            otaCanceled = true
            try {
                otaExecutor.execute {
                    try {
                        val dir = otaDir()
                        val idx = otaIndexFile(); if (idx.exists()) idx.delete()
                        val meta = otaMetaFile(); if (meta.exists()) meta.delete()
                        val t1 = File(dir, "index.html.tmp"); if (t1.exists()) t1.delete()
                        val t2 = File(dir, "meta.json.tmp"); if (t2.exists()) t2.delete()
                    } catch (_: Throwable) { }
                    getSharedPreferences(PREFS_OTA, MODE_PRIVATE)
                        .edit().putString("last_result", "reset").apply()
                    pushOtaStatus("reset", "기본 화면으로 복구했어요")
                    mainHandler.postDelayed({
                        loadUi(BUNDLED_UI_URL)
                        toast("기본 화면으로 복구했어요")
                    }, 650L)
                }
            } catch (_: Throwable) {
                mainHandler.post { loadUi(BUNDLED_UI_URL) }
            }
        }
    }

    companion object {
        private const val REQ_LOCATION = 1001
        private const val REQ_CONTACTS = 1002
        private const val REQ_CALL_LOG = 1003
        private const val MAX_CONTACTS = 150
        private const val MAX_CALL_LOGS = 50
        private const val YOUTUBE_MUSIC_PKG = "com.google.android.apps.youtube.music"
        private const val POLL_INTERVAL_MS = 1000L

        // 내장 assets 화면 주소
        private const val BUNDLED_UI_URL = "file:///android_asset/index.html"
        // 번들(APK) 화면 버전 — OTA 유효성 비교 기준
        private const val BUNDLE_VERSION_NAME = BuildConfig.VERSION_NAME
        private const val BUNDLE_VERSION_CODE = BuildConfig.VERSION_CODE
        // 화면(HTML) 자동 업데이트 매니페스트 — 공개 OTA 주소로 교체할 때 이 상수만 바꾸면 된다.
        // 예: https://a47888.github.io/canaro/version.json
        private const val DEFAULT_OTA_MANIFEST_URL =
            "https://raw.githubusercontent.com/a47888/canaro/main/ota/version.json"
        private const val PREFS_OTA = "kanaro_ota"
        private const val MAX_UI_BYTES = 6 * 1024 * 1024
    }
}
