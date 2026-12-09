package de.burkhard.mail

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.DragEvent
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    lateinit var web: WebView
    private var pageReady = false
    private val pendingJs = mutableListOf<String>()
    private var stoppedAt = 0L
    private var unlocked = false

    private val mailReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val j = i.getStringExtra("json") ?: return
            js("window.__newMail&&window.__newMail($j)")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applySecure()
        // Spam aufräumen – erst nach ein paar Sekunden, damit der Start nicht gebremst wird
        Thread { try { Thread.sleep(15_000); MailApp.app.core.spamCleanupAll(force = true) } catch (_: Exception) {} }.start()
        web = WebView(this)
        setContentView(web)
        val loader = WebViewAssetLoader.Builder().addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            mediaPlaybackRequiresUserGesture = true
            setSupportMultipleWindows(false)
            textZoom = (resources.configuration.fontScale * 100).toInt().coerceIn(85, 200)
            // Bilder in Mails, die noch über unverschlüsseltes http:// kommen, trotzdem anzeigen (nur Bilder, keine Skripte)
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        web.addJavascriptInterface(Bridge(this), "MailBridge")
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? = loader.shouldInterceptRequest(req.url)
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val u = req.url
                if (u.host == "appassets.androidplatform.net") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Exception) {}
                return true
            }
            override fun onPageFinished(view: WebView, url: String) {
                pageReady = true
                pendingJs.forEach { web.evaluateJavascript(it, null) }; pendingJs.clear()
                handleIntent(intent)
            }
        }
        web.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")

        // Text aus einer anderen App hineinziehen (geteilter Bildschirm / schwebendes Fenster)
        web.setOnDragListener { _, e ->
            when (e.action) {
                DragEvent.ACTION_DRAG_STARTED -> e.clipDescription?.hasMimeType("text/*") == true
                DragEvent.ACTION_DROP -> {
                    val clip = e.clipData
                    val sb = StringBuilder()
                    if (clip != null) for (k in 0 until clip.itemCount) {
                        val t = clip.getItemAt(k).coerceToText(this)?.toString()
                        if (!t.isNullOrBlank()) { if (sb.isNotEmpty()) sb.append('\n'); sb.append(t) }
                    }
                    if (sb.isNotEmpty()) {
                        val d = resources.displayMetrics.density
                        js("window.__dropText&&window.__dropText(${JSONObject.quote(sb.toString())},${e.x / d},${e.y / d})")
                        true
                    } else false
                }
                else -> true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.__back?window.__back():false") { r -> if (r != "true") { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true } }
            }
        })

        ContextCompat.registerReceiver(this, mailReceiver, IntentFilter(MailService.ACTION_NEW_MAIL), ContextCompat.RECEIVER_NOT_EXPORTED)
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 11)
        MailService.start(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (pageReady) handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        i ?: return
        i.getStringExtra("openMail")?.let { js("window.__openMail&&window.__openMail($it)"); i.removeExtra("openMail") }
        // mailto:-Links (auch mit ?subject=…&body=…&cc=…)
        if ((i.action == Intent.ACTION_SENDTO || i.action == Intent.ACTION_VIEW) && i.data?.scheme.equals("mailto", true)) {
            val u = i.data!!
            val ssp = u.schemeSpecificPart ?: ""
            val q = ssp.substringAfter('?', "").split('&').filter { it.contains('=') }
                .associate { it.substringBefore('=').lowercase() to Uri.decode(it.substringAfter('=')) }
            val pre = JSONObject().put("to", ssp.substringBefore('?')).put("cc", q["cc"] ?: "").put("bcc", q["bcc"] ?: "")
                .put("subject", q["subject"] ?: i.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty())
                .put("text", q["body"] ?: i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty())
            js("window.__shareMail&&window.__shareMail($pre)"); i.action = null
        }
        // „Teilen“ → Mail: geteilter Text und geteilte Dateien werden eine neue E-Mail
        if (i.action == Intent.ACTION_SEND || i.action == Intent.ACTION_SEND_MULTIPLE) {
            val text = i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
            val subject = i.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
            val to = (i.getStringArrayExtra(Intent.EXTRA_EMAIL) ?: emptyArray()).joinToString(", ")
            val cc = (i.getStringArrayExtra(Intent.EXTRA_CC) ?: emptyArray()).joinToString(", ")
            val uris = mutableListOf<Uri>()
            @Suppress("DEPRECATION")
            if (i.action == Intent.ACTION_SEND) (i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { uris += it }
            else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris += it }
            if (uris.isEmpty()) i.clipData?.let { c -> for (k in 0 until c.itemCount) c.getItemAt(k).uri?.let { uris += it } }
            i.action = null
            // Dateien im Hintergrund in den App-Speicher kopieren (die Freigabe der anderen App gilt nur kurz)
            Thread {
                val files = org.json.JSONArray(); val errs = mutableListOf<String>()
                for (u in uris.distinct()) {
                    try {
                        var name = "anhang"
                        contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
                        val id = System.currentTimeMillis().toString() + "_" + (1000..9999).random()
                        val f = MailApp.app.core.attFile(id)
                        val ok = contentResolver.openInputStream(u)?.use { input -> f.outputStream().use { input.copyTo(it) }; true } ?: false
                        if (!ok) { errs += name; continue }
                        if (f.length() > 30_000_000) { f.delete(); errs += "$name (über 30 MB)"; continue }
                        files.put(JSONObject().put("id", id).put("name", name).put("size", f.length()).put("mime", contentResolver.getType(u) ?: "application/octet-stream"))
                    } catch (_: Exception) { errs += u.lastPathSegment ?: "Datei" }
                }
                if (text.isBlank() && subject.isBlank() && files.length() == 0 && errs.isEmpty()) return@Thread
                val pre = JSONObject().put("to", to).put("cc", cc).put("subject", subject).put("text", text).put("atts", files)
                    .put("errors", org.json.JSONArray(errs))
                js("window.__shareMail&&window.__shareMail($pre)")
            }.start()
        }
    }

    override fun onStop() { super.onStop(); MailService.App.foreground = false; stoppedAt = SystemClock.elapsedRealtime() }

    override fun onStart() {
        super.onStart()
        MailService.App.foreground = true
        Overlay.close(this)
        // War Mail länger als 45 s im Hintergrund: alte (vermutlich tote) Verbindungen verwerfen, damit die erste Anfrage nicht hängt
        if (stoppedAt > 0 && SystemClock.elapsedRealtime() - stoppedAt > 45_000) MailApp.app.core.resetConnections()
        if (skipLockOnce) { skipLockOnce = false; return }
        val lock = MailApp.app.store.load().getJSONObject("settings").optJSONObject("lock")
        val on = lock?.optBoolean("on", true) ?: true
        val after = (lock?.optInt("after", 1) ?: 1) * 60_000L
        if (on && unlocked && stoppedAt > 0 && SystemClock.elapsedRealtime() - stoppedAt >= after) {
            unlocked = false
            js("window.__relock&&window.__relock()")
        }
    }

    override fun onDestroy() { try { unregisterReceiver(mailReceiver) } catch (_: Exception) {}; super.onDestroy() }

    fun applySecure() {
        val allow = MailApp.app.store.load().getJSONObject("settings").optBoolean("screenshots", true)
        if (allow) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun js(code: String) = runOnUiThread { if (pageReady) web.evaluateJavascript(code, null) else pendingJs += code }

    fun reply(id: String, ok: Boolean, payload: JSONObject) {
        js("window.__reply(${JSONObject.quote(id)},$ok,${JSONObject.quote(payload.toString())})")
    }

    fun toastJs(text: String) = js("window.toast&&toast(${JSONObject.quote(text)})")

    // ---------- Fingerabdruck ----------
    fun askBiometric() {
        val bm = BiometricManager.from(this)
        val auth = if (Build.VERSION.SDK_INT >= 30) BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
                   else BiometricManager.Authenticators.BIOMETRIC_WEAK
        if (bm.canAuthenticate(auth) != BiometricManager.BIOMETRIC_SUCCESS) {
            // Kein Fingerabdruck und keine Displaysperre eingerichtet: nicht aussperren
            unlocked = true; js("window.__unlocked&&window.__unlocked()"); return
        }
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                unlocked = true; js("window.__unlocked&&window.__unlocked()")
            }
        })
        val info = BiometricPrompt.PromptInfo.Builder().setTitle("Mail entsperren").setSubtitle("Mit Fingerabdruck oder Handy-PIN")
            .setAllowedAuthenticators(auth).apply { if (Build.VERSION.SDK_INT < 30) setNegativeButtonText("Abbrechen") }.build()
        prompt.authenticate(info)
    }

    // ---------- Datei auswählen (Sicherung wiederherstellen) ----------
    /** Beim Zurückkommen aus Dateiauswahl oder Teilen-Menü nicht sperren. */
    @Volatile var skipLockOnce = false
    private var pickLatch: CountDownLatch? = null
    private var pickResult: Uri? = null
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> pickResult = uri; pickLatch?.countDown() }

    private var multiLatch: CountDownLatch? = null
    private var multiResult: List<Uri> = emptyList()
    private val multiPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> multiResult = uris ?: emptyList(); multiLatch?.countDown() }

    /** Dateien zum Anhängen auswählen (mehrere möglich). */
    fun pickFilesBlocking(): List<Uri> {
        val l = CountDownLatch(1); multiLatch = l; multiResult = emptyList()
        skipLockOnce = true
        runOnUiThread { try { multiPicker.launch(arrayOf("*/*")) } catch (_: Exception) { l.countDown() } }
        l.await(600, TimeUnit.SECONDS)
        return multiResult
    }

    private var treeLatch: CountDownLatch? = null
    private var treeResult: Uri? = null
    private val treePicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> treeResult = uri; treeLatch?.countDown() }

    /** Ordner auswählen – auf Handy, SD-Karte, USB-Stick oder in einer Cloud-App (z. B. Google Drive). */
    fun pickFolderBlocking(): Uri? {
        val l = CountDownLatch(1); treeLatch = l; treeResult = null
        skipLockOnce = true
        runOnUiThread { try { treePicker.launch(null) } catch (_: Exception) { l.countDown() } }
        l.await(600, TimeUnit.SECONDS)
        return treeResult
    }

    fun pickFileBlocking(): Uri? {
        val l = CountDownLatch(1); pickLatch = l; pickResult = null
        skipLockOnce = true
        runOnUiThread { try { picker.launch(arrayOf("*/*")) } catch (_: Exception) { l.countDown() } }
        l.await(600, TimeUnit.SECONDS)
        return pickResult
    }

    // ---------- Berechtigungen (vom Hintergrund-Thread aus) ----------
    private var permLatch: CountDownLatch? = null
    private var permResult = false

    fun requestPermissionBlocking(p: String): Boolean {
        if (ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED) return true
        val l = CountDownLatch(1); permLatch = l; permResult = false
        runOnUiThread { requestPermissions(arrayOf(p), 22) }
        l.await(120, TimeUnit.SECONDS)
        return permResult
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 22) { permResult = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED; permLatch?.countDown() }
    }
}
