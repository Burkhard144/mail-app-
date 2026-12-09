package de.burkhard.mail

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Verbindung zwischen Oberfläche (JavaScript) und App (Kotlin).
 * JavaScript ruft MailBridge.call(id, json) auf, die Antwort kommt über window.__reply(id, ok, json).
 */
class Bridge(private val act: MainActivity) {
    private val app = MailApp.app
    private val store = app.store
    private val core = app.core
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @JavascriptInterface
    fun call(id: String, json: String) {
        scope.launch {
            val t0 = android.os.SystemClock.elapsedRealtime()
            var action = ""; var who = ""
            val res = try {
                val b = JSONObject(json)
                action = b.optString("action")
                who = b.optString("acc").takeIf { it.isNotBlank() }?.let { id -> try { store.account(id).let { a -> a.optString("name").ifBlank { a.optString("email") } } } catch (_: Exception) { "" } } ?: ""
                true to handle(b)
            } catch (e: Throwable) {
                val msg = (e as? UserError)?.message ?: core.friendly(e, null).message ?: "Fehler"
                false to JSONObject().put("error", msg)
            }
            val ms = android.os.SystemClock.elapsedRealtime() - t0
            if (!(action == "prefetch" && ms < 150) && action in setOf("list", "read", "prefetch", "overview", "previews", "send", "sendNow", "attachment", "bulk") ) Diag.timing(action, who, ms, res.first)
            act.reply(id, res.first, res.second)
        }
    }

    @JavascriptInterface fun unlock() { act.runOnUiThread { act.askBiometric() } }
    @JavascriptInterface fun copy(text: String) {
        val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Mail", text))
    }
    @JavascriptInterface fun openUrl(url: String) {
        try { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    }
    @JavascriptInterface fun isApp(): Boolean = true

    /** Status- und Navigationsleiste von Android in der Farbe der App (hell/dunkel). */
    @JavascriptInterface fun setBars(color: String, dark: Boolean) {
        act.runOnUiThread {
            try {
                val c = android.graphics.Color.parseColor(color)
                @Suppress("DEPRECATION") run { act.window.statusBarColor = c; act.window.navigationBarColor = c }
                val ctl = androidx.core.view.WindowInsetsControllerCompat(act.window, act.window.decorView)
                ctl.isAppearanceLightStatusBars = !dark
                ctl.isAppearanceLightNavigationBars = !dark
            } catch (_: Exception) {}
        }
    }

    private fun ok() = JSONObject().put("ok", true)

    private fun handle(b: JSONObject): JSONObject {
        when (b.optString("action")) {
            "login", "logout" -> return ok()
            "config" -> {
                val c = store.load()
                val accs = JSONArray()
                c.getJSONArray("accounts").let { a -> for (i in 0 until a.length()) accs.put(publicAcc(a.getJSONObject(i))) }
                return JSONObject().put("accounts", accs).put("rules", c.getJSONObject("rules")).put("settings", c.getJSONObject("settings"))
                    .put("contacts", c.getJSONArray("contacts")).put("groups", c.getJSONArray("groups"))
                    .put("phone", if (c.getJSONObject("settings").optBoolean("phoneSuggest", true)) phoneContacts(false) else JSONArray())
                    .put("hasAiKey", store.aiKey().isNotBlank())
            }
            "saveAccount" -> return saveAccount(b.getJSONObject("account"))
            "deleteAccount" -> {
                val c = store.load(); val id = b.getString("id")
                c.put("accounts", JSONArray(c.getJSONArray("accounts").let { a -> (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("id") != id } }))
                store.save(c); store.removePassword(id); core.forgetAccount(id); MailService.reload(act)
                return ok()
            }
            "saveRules" -> {
                val c = store.load()
                val r = b.getJSONObject("rules")
                fun clean(a: JSONArray?) = (a?.strings() ?: emptyList()).map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct().toJson()
                c.put("rules", JSONObject().put("block", clean(r.optJSONArray("block"))).put("allow", clean(r.optJSONArray("allow"))))
                b.optJSONObject("settings")?.let { s -> val st = c.getJSONObject("settings"); s.keys().forEach { k -> st.put(k, s.get(k)) } }
                store.save(c)
                return ok().put("rules", c.getJSONObject("rules")).put("settings", c.getJSONObject("settings"))
            }
            "saveSettings" -> {
                val c = store.load(); val st = c.getJSONObject("settings")
                val p = b.getJSONObject("patch"); p.keys().forEach { k -> st.put(k, p.get(k)) }
                store.save(c)
                if (p.has("notify") || p.has("away")) MailService.reload(act)
                if (p.has("screenshots")) act.runOnUiThread { act.applySecure() }
                return ok().put("settings", st)
            }
            "saveInboxFolders" -> {
                val c = store.load(); val st = c.getJSONObject("settings")
                val m = st.optJSONObject("inboxFolders") ?: JSONObject()
                m.put(b.getString("acc"), b.getJSONArray("paths")); st.put("inboxFolders", m); store.save(c)
                return ok().put("settings", st)
            }
            "saveAiKey" -> { store.setAiKey(b.optString("key")); return ok().put("hasAiKey", store.aiKey().isNotBlank()) }
            "saveContact" -> {
                val c = store.load(); val arr = c.getJSONArray("contacts"); val ct = b.getJSONObject("contact")
                val email = ct.optString("email").trim()
                for (i in 0 until arr.length()) { val x = arr.getJSONObject(i); if (x.optString("email").equals(email, true) && x.optString("id") != ct.optString("id")) throw UserError("Diese Adresse steht schon bei einem anderen Kontakt.") }
                var id = ct.optString("id")
                if (id.isNotBlank() && id != "null") {
                    for (i in 0 until arr.length()) if (arr.getJSONObject(i).optString("id") == id) { ct.keys().forEach { k -> arr.getJSONObject(i).put(k, ct.get(k)) } }
                } else { id = "k" + System.currentTimeMillis(); ct.put("id", id); arr.put(ct) }
                store.save(c); return ok().put("id", id).put("contacts", arr)
            }
            "deleteContact" -> { val c = store.load(); c.put("contacts", filterOut(c.getJSONArray("contacts"), b.getString("id"))); store.save(c); return ok().put("contacts", c.getJSONArray("contacts")) }
            "saveGroup" -> {
                val c = store.load(); val arr = c.getJSONArray("groups"); val g = b.getJSONObject("group")
                var id = g.optString("id")
                if (id.isNotBlank() && id != "null") { for (i in 0 until arr.length()) if (arr.getJSONObject(i).optString("id") == id) { g.keys().forEach { k -> arr.getJSONObject(i).put(k, g.get(k)) } } }
                else { id = "g" + System.currentTimeMillis(); g.put("id", id); arr.put(g) }
                store.save(c); return ok().put("id", id).put("groups", arr)
            }
            "deleteGroup" -> { val c = store.load(); c.put("groups", filterOut(c.getJSONArray("groups"), b.getString("id"))); store.save(c); return ok().put("groups", c.getJSONArray("groups")) }
            "phoneContacts" -> return JSONObject().put("list", phoneContacts(true))
            "importContacts" -> {
                val c = store.load(); val arr = c.getJSONArray("contacts"); val have = arr.let { a -> (0 until a.length()).map { a.getJSONObject(it).optString("email").lowercase() }.toMutableSet() }
                val l = b.getJSONArray("list")
                for (i in 0 until l.length()) { val x = l.getJSONObject(i); val e = x.optString("email"); if (have.add(e.lowercase())) arr.put(JSONObject().put("id", "k" + System.nanoTime()).put("name", x.optString("name")).put("email", e).put("phone", "").put("org", "").put("note", "").put("phoneSrc", true)) }
                store.save(c); return ok().put("contacts", arr)
            }
            "overview" -> return core.overview(store.account(b.getString("acc")))
            "list" -> return core.list(store.account(b.getString("acc")), b.optString("path").takeIf { it.isNotBlank() && it != "null" },
                b.optString("role").takeIf { it.isNotBlank() && it != "null" }, b.optString("q"), minOf(200, b.optInt("limit", 50)), b.optBoolean("preview"))
            "read" -> return core.read(store.account(b.getString("acc")), b.getString("path"), b.getLong("uid"))
            "prefetch" -> { core.read(store.account(b.getString("acc")), b.getString("path"), b.getLong("uid"), false, viaMain = true); return ok() }
            "previews" -> { val u = b.getJSONArray("uids"); return core.previews(store.account(b.getString("acc")), b.getString("path"), (0 until u.length()).map { u.getLong(it) }) }
            "bulk" -> return core.bulk(b.getString("op"), b.getJSONArray("items"), b.optJSONObject("dest"), b.optBoolean("learn"))
            "empty" -> return ok().put("deleted", core.empty(store.account(b.getString("acc")), b.getString("path")))
            "createFolder" -> { core.createFolder(store.account(b.getString("acc")), b.optString("parent").takeIf { it.isNotBlank() && it != "null" }, b.getString("name").trim()); return ok() }
            "renameFolder" -> { core.renameFolder(store.account(b.getString("acc")), b.getString("path"), b.getString("name").trim()); return ok() }
            "deleteFolder" -> { core.deleteFolder(store.account(b.getString("acc")), b.getString("path")); return ok() }
            "send" -> { core.send(b, false); return ok().put("saved", true) }
            "draft" -> { core.send(b, true); return ok().put("saved", true) }
            "queue" -> return SendWorker.queue(act, b.getJSONObject("payload"), b.optLong("delay", 0))
            "recall" -> return JSONObject().put("payload", SendWorker.recall(act, b.getString("id")))
            "sendNow" -> { val sent = SendWorker.sendNow(act, b.getString("id")); return ok().put("already", !sent) }
            "outbox" -> return JSONObject().put("items", SendWorker.list())
            "attachment" -> { openAttachment(b); return ok() }
            "ai" -> return JSONObject().put("text", AiClient.ask(store.aiKey(), b.getString("prompt"), b.optString("tier", "default")))
            "inject" -> {
                val accs = store.accounts()
                val n = JSONObject().put("acc", accs.firstOrNull()?.optString("id") ?: "").put("path", "INBOX").put("uid", 0)
                    .put("from", "Mail").put("fromAddr", "").put("subject", "Test-Benachrichtigung")
                    .put("text", "So sieht eine neue Mail aus. Dein Bestätigungscode lautet 482913.")
                MailService.showNotification(act, n, forceSystem = true)
                return n
            }
            "translate" -> return translate(b.getJSONArray("texts"), b.optString("from", "en"), b.optString("to", "de"))
            "detectLang" -> return detectLang(b.optString("text"))
            "pickAttachments" -> {
                val out = JSONArray()
                for (u in act.pickFilesBlocking()) {
                    var name = "anhang"
                    act.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
                    val id = System.currentTimeMillis().toString() + "_" + (1000..9999).random()
                    val f = core.attFile(id)
                    val copied = act.contentResolver.openInputStream(u)?.use { input -> f.outputStream().use { input.copyTo(it) }; true } ?: false
                    if (!copied) continue
                    if (f.length() > 30_000_000) { f.delete(); throw UserError("„$name“ ist zu groß (über 30 MB). Die meisten Mailanbieter nehmen höchstens 20–25 MB an.") }
                    out.put(JSONObject().put("id", id).put("name", name).put("size", f.length()).put("mime", act.contentResolver.getType(u) ?: "application/octet-stream"))
                }
                return ok().put("files", out)
            }
            "dropAttachment" -> { core.attFile(b.getString("id")).delete(); return ok() }
            "fwdAttachment" -> {
                // Anhang der Original-Mail für das Weiterleiten übernehmen
                val (name, type, bytes) = core.attachment(store.account(b.getString("acc")), b.getString("path"), b.getLong("uid"), b.getInt("i"))
                val id = System.currentTimeMillis().toString() + "_" + (1000..9999).random()
                core.attFile(id).writeBytes(bytes)
                return ok().put("id", id).put("name", name).put("size", bytes.size).put("mime", type)
            }
            "diag" -> {
                val pm = act.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                val d = store.getJson("diag")
                val accs = JSONArray()
                store.accounts().forEach { a -> accs.put((d.optJSONObject(a.getString("id")) ?: JSONObject()).put("id", a.getString("id")).put("name", a.optString("name").ifBlank { a.optString("email") }).put("email", a.optString("email"))) }
                return ok().put("service", Diag.serviceOn).put("serviceSince", Diag.serviceSince)
                    .put("notifications", androidx.core.app.NotificationManagerCompat.from(act).areNotificationsEnabled())
                    .put("overlay", Settings.canDrawOverlays(act))
                    .put("battery", pm.isIgnoringBatteryOptimizations(act.packageName))
                    .put("accounts", accs).put("timings", Diag.timings())
            }
            "checkNow" -> {
                var found = 0
                val errs = JSONArray()
                for (a in store.accounts()) {
                    try {
                        val st = core.connectNew(a, store.password(a.getString("id")))
                        try {
                            val inbox = st.getFolder("INBOX") as com.sun.mail.imap.IMAPFolder
                            inbox.open(javax.mail.Folder.READ_ONLY)
                            try { found += MailService.checkNew(act, a, inbox) } finally { try { inbox.close(false) } catch (_: Exception) {} }
                        } finally { try { st.close() } catch (_: Exception) {} }
                    } catch (e: Exception) { errs.put(core.friendly(e, a).message) }
                }
                MailService.start(act)
                return ok().put("found", found).put("errors", errs)
            }
            "ensureOverlay" -> {
                if (!Settings.canDrawOverlays(act)) act.runOnUiThread {
                    try { act.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + act.packageName))) } catch (_: Exception) {}
                }
                return ok().put("granted", Settings.canDrawOverlays(act))
            }
            "cacheSize" -> {
                val bytes = act.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                return JSONObject().put("mb", Math.round(bytes / 104857.6) / 10.0)
            }
            "clearCache" -> {
                act.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
                act.runOnUiThread { act.web.clearCache(true) }
                return ok()
            }
            "openBattery" -> {
                act.runOnUiThread { try { act.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + act.packageName))) } catch (_: Exception) {} }
                return ok()
            }
            "backupCreate" -> return backupCreate(b)
            "backupDir" -> {
                // Ordner für Sicherungen festlegen (leer = wieder Download-Ordner)
                val c = store.load(); val st = c.getJSONObject("settings")
                if (b.optBoolean("reset")) {
                    st.optString("backupDir").takeIf { it.isNotBlank() }?.let { old ->
                        try { act.contentResolver.releasePersistableUriPermission(android.net.Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Exception) {}
                    }
                    st.remove("backupDir"); st.remove("backupDirName"); store.save(c)
                    return ok().put("settings", st)
                }
                val tree = act.pickFolderBlocking() ?: return ok().put("cancel", true)
                try { act.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Exception) {}
                st.put("backupDir", tree.toString()).put("backupDirName", folderLabel(tree)); store.save(c)
                return ok().put("settings", st)
            }
            "backupShare" -> {
                val f = File(act.cacheDir, "att").listFiles { x -> x.name.endsWith(".mailbackup") }?.maxByOrNull { it.lastModified() }
                    ?: throw UserError("Bitte zuerst eine Sicherung erstellen.")
                val uri = FileProvider.getUriForFile(act, act.packageName + ".files", f)
                val send = Intent(Intent.ACTION_SEND).apply { setType("application/octet-stream"); putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                act.skipLockOnce = true
                act.runOnUiThread { act.startActivity(Intent.createChooser(send, "Sicherung ablegen in …")) }
                return ok()
            }
            "backupPick" -> {
                val uri = act.pickFileBlocking() ?: return ok()
                var name = "Sicherung"
                act.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
                val bytes = act.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw UserError("Die Datei lässt sich nicht lesen.")
                if (bytes.size > 5_000_000) throw UserError("Das ist keine Sicherungsdatei von Mail.")
                return ok().put("name", name).put("data", String(bytes, Charsets.UTF_8))
            }
            "backupRestore" -> {
                val r = Backup.restore(store, b.getString("data"), b.getString("pass"))
                core.dropAll()
                MailService.reload(act)
                return r
            }
            else -> throw UserError("Unbekannte Aktion.")
        }
    }

    /** Englisch → Deutsch mit der Google-Übersetzung direkt auf dem Handy (ML Kit). */
    /** Sprache eines Textes erkennen (läuft komplett auf dem Handy). */
    private fun detectLang(text: String): JSONObject {
        val t = text.replace(Regex("https?://\\S+"), " ").replace(Regex("\\s+"), " ").trim().take(3000)
        if (t.length < 25) return ok().put("lang", "und")
        val id = com.google.mlkit.nl.languageid.LanguageIdentification.getClient(
            com.google.mlkit.nl.languageid.LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.55f).build())
        return try {
            ok().put("lang", com.google.android.gms.tasks.Tasks.await(id.identifyLanguage(t), 15, java.util.concurrent.TimeUnit.SECONDS) ?: "und")
        } catch (_: Exception) { ok().put("lang", "und") } finally { try { id.close() } catch (_: Exception) {} }
    }

    private fun translate(texts: JSONArray, from: String, to: String): JSONObject {
        val src = com.google.mlkit.nl.translate.TranslateLanguage.fromLanguageTag(from) ?: throw UserError("Diese Sprache kann leider nicht übersetzt werden.")
        val dst = com.google.mlkit.nl.translate.TranslateLanguage.fromLanguageTag(to) ?: throw UserError("Diese Sprache kann leider nicht übersetzt werden.")
        val opts = com.google.mlkit.nl.translate.TranslatorOptions.Builder()
            .setSourceLanguage(src).setTargetLanguage(dst).build()
        val tr = com.google.mlkit.nl.translate.Translation.getClient(opts)
        try {
            try {
                com.google.android.gms.tasks.Tasks.await(tr.downloadModelIfNeeded(com.google.mlkit.common.model.DownloadConditions.Builder().build()), 240, java.util.concurrent.TimeUnit.SECONDS)
            } catch (e: Exception) {
                throw UserError("Das Sprachpaket konnte nicht geladen werden. Beim ersten Mal braucht das Handy dafür Internet (ca. 30 MB je Sprache).")
            }
            val out = JSONArray()
            for (i in 0 until texts.length()) {
                val t = texts.optString(i)
                out.put(if (t.isBlank()) t else try { com.google.android.gms.tasks.Tasks.await(tr.translate(t), 60, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) { t })
            }
            return ok().put("texts", out)
        } finally { try { tr.close() } catch (_: Exception) {} }
    }

    /** Verschlüsselte Sicherung in den Download-Ordner schreiben (Kopie für „Zusätzlich ablegen“ im App-Speicher). */
    /** Lesbarer Name eines gewählten Ordners, z. B. „Handy › Documents/Mail“ oder „SD-Karte › Sicherungen“. */
    private fun folderLabel(tree: android.net.Uri): String {
        val id = try { android.provider.DocumentsContract.getTreeDocumentId(tree) } catch (_: Exception) { "" }
        val auth = tree.authority ?: ""
        if (auth == "com.android.externalstorage.documents" && id.contains(':')) {
            val vol = id.substringBefore(':'); val path = id.substringAfter(':')
            val where = if (vol.equals("primary", true)) "Handy" else "SD-Karte / USB-Stick"
            return if (path.isBlank()) where else "$where › $path"
        }
        var name = ""
        try {
            val doc = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id)
            act.contentResolver.query(doc, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: "" }
        } catch (_: Exception) {}
        val app = when {
            auth.contains("google.android.apps.docs") -> "Google Drive"
            auth.contains("onedrive") -> "OneDrive"
            auth.contains("dropbox") -> "Dropbox"
            auth.contains("downloads") -> "Downloads"
            else -> ""
        }
        return listOf(app, name).filter { it.isNotBlank() }.joinToString(" › ").ifBlank { "Gewählter Ordner" }
    }

    private fun backupCreate(b: JSONObject): JSONObject {
        val text = Backup.create(store, b.getString("pass"), b.optJSONObject("local"))
        val bytes = text.toByteArray(Charsets.UTF_8)
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.GERMANY).format(java.util.Date())
        var name = "Mail-Sicherung-$day.mailbackup"
        val dir = File(act.cacheDir, "att").apply { mkdirs() }
        dir.listFiles { x -> x.name.endsWith(".mailbackup") }?.forEach { it.delete() }
        File(dir, name).writeBytes(bytes)
        val chosen = store.load().getJSONObject("settings").optString("backupDir")
        if (chosen.isNotBlank()) {
            // in den selbst gewählten Ordner schreiben (Handy, SD-Karte, USB-Stick, Cloud)
            val tree = android.net.Uri.parse(chosen)
            try {
                val parent = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, android.provider.DocumentsContract.getTreeDocumentId(tree))
                val uri = android.provider.DocumentsContract.createDocument(act.contentResolver, parent, "application/octet-stream", name)
                    ?: throw IllegalStateException()
                act.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IllegalStateException()
                act.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
            } catch (e: Exception) {
                throw UserError("Im gewählten Ordner konnte nicht gespeichert werden. Ist die SD-Karte bzw. der USB-Stick noch eingesteckt? Sonst bitte den Ordner neu wählen.")
            }
            val c = store.load(); c.getJSONObject("settings").put("lastBackup", System.currentTimeMillis()); store.save(c)
            return ok().put("name", name).put("where", c.getJSONObject("settings").optString("backupDirName"))
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw UserError("Speichern im Download-Ordner nicht möglich.")
            act.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw UserError("Speichern im Download-Ordner nicht möglich.")
            act.contentResolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
        } else {
            File(act.getExternalFilesDir(null), name).writeBytes(bytes)
        }
        val c = store.load(); c.getJSONObject("settings").put("lastBackup", System.currentTimeMillis()); store.save(c)
        return ok().put("name", name).put("where", "Download-Ordner")
    }

    private fun filterOut(a: JSONArray, id: String) = JSONArray((0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("id") != id })

    private fun publicAcc(a: JSONObject) = JSONObject().apply {
        listOf("id", "name", "email", "color", "user", "imapHost", "imapPort", "smtpHost", "smtpPort").forEach { k -> if (a.has(k)) put(k, a.get(k)) }
    }

    private fun saveAccount(i: JSONObject): JSONObject {
        val email = i.optString("email").trim()
        if (!Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$").matches(email)) throw UserError("Bitte eine gültige E-Mail-Adresse eintragen.")
        if (i.optString("imapHost").isBlank() || i.optString("smtpHost").isBlank()) throw UserError("Bitte Posteingangs- und Postausgangsserver eintragen.")
        val c = store.load()
        val arr = c.getJSONArray("accounts")
        val all = (0 until arr.length()).map { arr.getJSONObject(it) }
        val oldId = i.optString("id").takeIf { it.isNotBlank() && it != "null" }
        val old = all.firstOrNull { it.optString("id") == oldId }
        val pass = i.optString("pass")
        if (old == null && pass.isBlank()) throw UserError("Bitte das (App-)Passwort eintragen.")
        if (all.any { it.optString("email").equals(email, true) && it.optString("id") != oldId }) throw UserError("Diese Adresse ist schon als Konto vorhanden.")
        val id = old?.optString("id") ?: ("a" + System.currentTimeMillis())
        val next = JSONObject().put("id", id)
            .put("name", i.optString("name").trim().ifBlank { email.substringBefore('@') })
            .put("email", email).put("color", i.optString("color").ifBlank { "#2f86e6" })
            .put("user", i.optString("user").trim().ifBlank { email })
            .put("imapHost", i.optString("imapHost").trim()).put("imapPort", i.optInt("imapPort", 993))
            .put("smtpHost", i.optString("smtpHost").trim()).put("smtpPort", i.optInt("smtpPort", 465))
        val usePass = pass.ifBlank { store.password(id) }
        val changed = old == null || pass.isNotBlank() || listOf("imapHost", "imapPort", "smtpHost", "smtpPort", "user").any { old.opt(it)?.toString() != next.opt(it)?.toString() }
        if (changed) {
            core.connectNew(next, usePass).close()
            core.testSmtp(next, usePass)
        }
        if (pass.isNotBlank()) store.setPassword(id, pass)
        val list = all.filter { it.optString("id") != id }.toMutableList()
        val idx = all.indexOfFirst { it.optString("id") == id }
        if (idx >= 0) list.add(idx, next) else list.add(next)
        c.put("accounts", JSONArray(list))
        val st = c.getJSONObject("settings")
        if (st.optString("defaultFrom").isBlank()) st.put("defaultFrom", id)
        val sd = st.optJSONObject("sigDefault") ?: JSONObject()
        if (!sd.has(id)) { sd.put(id, "s1"); st.put("sigDefault", sd) }
        val away = st.optJSONObject("away")
        if (away != null && old == null) { val a = away.optJSONArray("accounts") ?: JSONArray(); a.put(id); away.put("accounts", a) }
        store.save(c)
        core.drop(id)
        MailService.reload(act)
        return ok().put("account", publicAcc(next))
    }

    private fun phoneContacts(ask: Boolean): JSONArray {
        val out = JSONArray()
        if (ContextCompat.checkSelfPermission(act, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            if (!ask) return out
            if (!act.requestPermissionBlocking(Manifest.permission.READ_CONTACTS)) throw UserError("Ohne Erlaubnis kann Mail deine Kontakte nicht lesen. Du kannst sie in den Android-Einstellungen unter Apps → Mail → Berechtigungen erteilen.")
        }
        val seen = mutableSetOf<String>()
        act.contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY, ContactsContract.CommonDataKinds.Email.ADDRESS),
            null, null, ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY + " ASC"
        )?.use { cur ->
            while (cur.moveToNext()) {
                val name = cur.getString(0) ?: ""
                val mail = cur.getString(1) ?: continue
                if (seen.add(mail.lowercase())) out.put(JSONObject().put("name", name).put("email", mail))
            }
        }
        return out
    }

    /**
     * Viele Absender schicken PDFs & Co. nur als „irgendeine Datei“ (application/octet-stream).
     * Dann bietet Android z. B. Navi-Apps an. Deshalb den echten Typ aus Dateiendung bzw. Dateiinhalt bestimmen.
     */
    private fun realMime(name: String, type: String, bytes: ByteArray): String {
        val t = type.lowercase().substringBefore(';').trim()
        val generic = t.isBlank() || !t.contains('/') || t in setOf("application/octet-stream", "application/x-download", "application/force-download",
            "application/download", "binary/octet-stream", "application/binary", "application/unknown", "application/x-unknown", "application/save")
        val ext = name.substringAfterLast('.', "").lowercase()
        val byExt = if (ext.isNotBlank()) MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) else null
        val byContent = when {
            bytes.size > 4 && bytes[0] == '%'.code.toByte() && bytes[1] == 'P'.code.toByte() && bytes[2] == 'D'.code.toByte() && bytes[3] == 'F'.code.toByte() -> "application/pdf"
            bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
            bytes.size > 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() && bytes[2] == 'N'.code.toByte() -> "image/png"
            else -> null
        }
        return when {
            byContent == "application/pdf" -> "application/pdf"
            generic && byExt != null -> byExt
            generic && byContent != null -> byContent
            generic -> "application/octet-stream"
            else -> t
        }
    }

    private fun openAttachment(b: JSONObject) {
        val (name, type, bytes) = core.attachment(store.account(b.getString("acc")), b.getString("path"), b.getLong("uid"), b.getInt("i"))
        val clean = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val mime = realMime(clean, type, bytes)
        // Dateiendung ergänzen, falls sie fehlt (z. B. „Rechnung“ statt „Rechnung.pdf“) – PDF-Apps erkennen die Datei dann sicher
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        val safe = if (ext != null && !clean.lowercase().endsWith(".$ext") && !clean.contains('.')) "$clean.$ext" else clean
        if (b.optString("mode") == "save") {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safe); put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw UserError("Speichern nicht möglich.")
                act.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                return
            }
        }
        val dir = File(act.cacheDir, "att").apply { mkdirs() }
        val f = File(dir, safe); f.writeBytes(bytes)
        val uri = FileProvider.getUriForFile(act, act.packageName + ".files", f)
        val view = Intent(if (b.optString("mode") == "save") Intent.ACTION_SEND else Intent.ACTION_VIEW).apply {
            if (action == Intent.ACTION_SEND) { setType(mime); putExtra(Intent.EXTRA_STREAM, uri) } else setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        act.runOnUiThread {
            try { act.startActivity(Intent.createChooser(view, "Öffnen mit")) }
            catch (_: Exception) { act.toastJs("Keine App zum Öffnen dieser Datei gefunden.") }
        }
    }
}
