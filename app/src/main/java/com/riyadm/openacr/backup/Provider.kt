package com.riyadm.openacr.backup

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.JSchHostKeyException
import com.jcraft.jsch.Session
import com.riyadm.openacr.util.Http
import com.riyadm.openacr.util.Http.checked
import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import org.apache.commons.net.util.TrustManagerUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Properties
import javax.activation.DataHandler
import javax.activation.FileDataSource
import javax.mail.Authenticator
import javax.net.ssl.HttpsURLConnection
import javax.mail.Message
import javax.mail.PasswordAuthentication
import javax.mail.SendFailedException
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeBodyPart
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeMultipart

class Remote(val id: String, val name: String, val size: Long)

/** A place recordings can be copied to. Used from one background thread. */
/** Trouble with one recording. The others can still be copied. */
class FileProblem(message: String, val byServer: Boolean = false) : IOException(message)

/** The server is not the one that was set up, or was installed anew. */
class IdentityChanged : IOException("The server's identity has changed. If you expected that, choose Change sign-in or address and accept the new one.")

interface Provider : AutoCloseable {
    /** Proves that the settings work. Throws a readable error if not. */
    fun test()
    /** Uploads and returns what is needed to find the file again. */
    fun upload(file: File, name: String, mime: String, folder: String?): String
    fun list(): List<Remote>
    fun download(remote: Remote, to: File)
    val canRestore: Boolean get() = true

    /** The name, and then the same with a number, for places where files must not replace each other. */
    fun names(name: String): Sequence<String> = sequence { yield(name); val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length; for (i in 2..200) yield("${name.substring(0, dot)} ($i)${name.substring(dot)}") }
    override fun close() {}
}

enum class Type(val id: String, val title: String) {
    DRIVE("drive", "Google Drive"), DROPBOX("dropbox", "Dropbox"), ONEDRIVE("onedrive", "OneDrive"), WEBDAV("webdav", "WebDAV / Nextcloud"),
    FTP("ftp", "FTP / FTPS"), SFTP("sftp", "SFTP"), EMAIL("email", "Email"), FOLDER("folder", "Folder");

    companion object { fun of(id: String) = entries.first { it.id == id } }
}

fun provider(ctx: Context, type: Type, c: JSONObject, saveConfig: (JSONObject) -> Unit): Provider = when (type) {
    Type.DRIVE -> Drive(Token(c, OAuth.google(c), saveConfig))
    Type.DROPBOX -> Dropbox(Token(c, OAuth.dropbox(c), saveConfig))
    Type.ONEDRIVE -> OneDrive(Token(c, OAuth.oneDrive(c), saveConfig))
    Type.WEBDAV -> WebDav(c)
    Type.FTP -> Ftp(c)
    Type.SFTP -> Sftp(c, saveConfig)
    Type.EMAIL -> Email(c)
    Type.FOLDER -> Folder(ctx, c.getString("uri").toUri())
}

private fun ask(r: Request, ok: (Int) -> Boolean = { it in 200..299 }) = Http.text(r, Http.transfer, ok)

private val OCTETS = "application/octet-stream".toMediaType()
private val JSON = "application/json; charset=utf-8".toMediaType()

/** An access token that renews itself. */
class Token(private val c: JSONObject, private val o: OAuth, private val save: (JSONObject) -> Unit) {
    fun get(force: Boolean = false): String {
        if (!force && c.optLong("expires") > System.currentTimeMillis() + 60_000) return c.getString("access")
        val refresh = c.optString("refresh").ifEmpty { throw IOException("Sign in again") }
        val f = FormBody.Builder().add("grant_type", "refresh_token").add("refresh_token", refresh).add("client_id", o.clientId)
        if (o.clientSecret.isNotEmpty()) f.add("client_secret", o.clientSecret)
        val j = JSONObject(Http.text(Request.Builder().url(o.tokenUrl).post(f.build()).build()))
        OAuth.store(c, j)
        save(c)
        return c.getString("access")
    }

    fun request(url: String) = Request.Builder().url(url).header("Authorization", "Bearer ${get()}")

    /** Remembers whose account this is, to notice a change to another one. */
    fun account(id: String) { if (id.isNotEmpty() && c.optString("account") != id) { c.put("account", id); save(c) } }

    /** Runs a request, once more with a new token if the server rejects the old one. */
    fun call(build: (String) -> Request): String = try { ask(build(get())) } catch (e: Http.Failed) { if (e.code != 401) throw e; ask(build(get(true))) }
}

private fun Request.Builder.bearer(t: String) = header("Authorization", "Bearer $t")

class Drive(private val t: Token) : Provider {
    private val api = "https://www.googleapis.com/drive/v3"
    private val folders = HashMap<String, String>()

    override fun test() { root(); t.account(JSONObject(t.call { Request.Builder().url("$api/about?fields=user(permissionId)").bearer(it).build() }).optJSONObject("user")?.optString("permissionId").orEmpty()) }
    private fun root() = folder("OpenACR", null)

    private fun folder(name: String, parent: String?): String = folders.getOrPut("$parent/$name") {
        val q = "name = '${name.replace("\\", "\\\\").replace("'", "\\'")}' and mimeType = 'application/vnd.google-apps.folder' and trashed = false" + if (parent != null) " and '$parent' in parents" else ""
        val found = JSONObject(t.call { Request.Builder().url("$api/files".toHttpUrl().newBuilder().addQueryParameter("q", q).addQueryParameter("fields", "files(id)").build()).bearer(it).build() }).getJSONArray("files")
        if (found.length() > 0) found.getJSONObject(0).getString("id") else {
            val meta = JSONObject().put("name", name).put("mimeType", "application/vnd.google-apps.folder").apply { if (parent != null) put("parents", JSONArray().put(parent)) }
            JSONObject(t.call { Request.Builder().url("$api/files").bearer(it).post(meta.toString().toRequestBody(JSON)).build() }).getString("id")
        }
    }

    override fun upload(file: File, name: String, mime: String, folder: String?): String {
        val parent = root().let { if (folder != null) folder(folder, it) else it }
        val meta = JSONObject().put("name", name).put("parents", JSONArray().put(parent))
        // Resumable upload: first the description, then the content to the address the server names.
        val where = Http.transfer.newCall(Request.Builder().url("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id,size").bearer(t.get()).header("X-Upload-Content-Type", mime).post(meta.toString().toRequestBody(JSON)).build())
            .execute().use { it.checked().header("Location") ?: throw IOException("No upload address") }
        val done = JSONObject(ask(Request.Builder().url(where).put(file.asRequestBody(OCTETS)).build()))
        if (done.optLong("size", file.length()) != file.length()) throw IOException("Upload is incomplete")
        return done.getString("id")
    }

    override fun list(): List<Remote> = buildList {
        var page: String? = null
        do {
            val url = "$api/files".toHttpUrl().newBuilder().addQueryParameter("q", "mimeType != 'application/vnd.google-apps.folder' and trashed = false").addQueryParameter("pageSize", "1000").addQueryParameter("fields", "nextPageToken,files(id,name,size)").apply { page?.let { addQueryParameter("pageToken", it) } }.build()
            val j = JSONObject(t.call { Request.Builder().url(url).bearer(it).build() })
            j.getJSONArray("files").let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { add(Remote(it.getString("id"), it.getString("name"), it.optLong("size"))) } }
            page = j.optString("nextPageToken").ifEmpty { null }
        } while (page != null)
    }

    override fun download(remote: Remote, to: File) = fetch(t.request("$api/files/${remote.id}?alt=media").build(), to)
}

private fun fetch(r: Request, to: File) { Http.transfer.newCall(r).execute().use { it.checked(); to.outputStream().use { o -> it.body.byteStream().copyTo(o) } } }

class Dropbox(private val t: Token) : Provider {
    override fun test() { t.account(JSONObject(t.call { Request.Builder().url("https://api.dropboxapi.com/2/users/get_current_account").bearer(it).post(ByteArray(0).toRequestBody(null)).build() }).optString("account_id")) }

    /** Header values must be plain ASCII, so other letters are written as escapes. */
    private fun ascii(j: JSONObject) = j.toString().map { if (it.code in 32..126) it.toString() else "\\u%04x".format(it.code) }.joinToString("")

    override fun upload(file: File, name: String, mime: String, folder: String?): String {
        val path = "/" + listOfNotNull(folder, name).joinToString("/")
        if (file.length() < 100_000_000) return JSONObject(t.call { Request.Builder().url("https://content.dropboxapi.com/2/files/upload").bearer(it).header("Dropbox-API-Arg", ascii(JSONObject().put("path", path).put("mode", "add").put("autorename", true).put("mute", true))).post(file.asRequestBody(OCTETS)).build() }).getString("path_lower")
        val part = 8 * 1024 * 1024
        file.inputStream().use { s ->
            var at = 0L
            var id: String? = null
            while (true) {
                val b = s.readNBytesCompat(part)
                val cursor = JSONObject().put("session_id", id).put("offset", at)
                val last = at + b.size >= file.length()
                val (url, arg) = when { id == null -> "start" to JSONObject(); last -> "finish" to JSONObject().put("cursor", cursor).put("commit", JSONObject().put("path", path).put("mode", "add").put("autorename", true)); else -> "append_v2" to JSONObject().put("cursor", cursor) }
                val r = t.call { Request.Builder().url("https://content.dropboxapi.com/2/files/upload_session/$url").bearer(it).header("Dropbox-API-Arg", ascii(arg)).post(b.toRequestBody(OCTETS)).build() }
                if (id == null) id = JSONObject(r).getString("session_id")
                at += b.size
                if (url == "finish") return JSONObject(r).getString("path_lower")
            }
        }
    }

    override fun list(): List<Remote> = buildList {
        var j = JSONObject(t.call { Request.Builder().url("https://api.dropboxapi.com/2/files/list_folder").bearer(it).post(JSONObject().put("path", "").put("recursive", true).toString().toRequestBody(JSON)).build() })
        while (true) {
            j.getJSONArray("entries").let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { if (it.getString(".tag") == "file") add(Remote(it.getString("path_lower"), it.getString("name"), it.optLong("size"))) } }
            if (!j.optBoolean("has_more")) break
            val c = j.getString("cursor")
            j = JSONObject(t.call { Request.Builder().url("https://api.dropboxapi.com/2/files/list_folder/continue").bearer(it).post(JSONObject().put("cursor", c).toString().toRequestBody(JSON)).build() })
        }
    }

    override fun download(remote: Remote, to: File) = fetch(t.request("https://content.dropboxapi.com/2/files/download").header("Dropbox-API-Arg", ascii(JSONObject().put("path", remote.id))).post(ByteArray(0).toRequestBody(null)).build(), to)
}

private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray { val b = ByteArray(n); var k = 0; while (k < n) { val r = read(b, k, n - k); if (r < 0) break; k += r }; return if (k == n) b else b.copyOf(k) }

class OneDrive(private val t: Token) : Provider {
    private val root = "https://graph.microsoft.com/v1.0/me/drive/special/approot"
    override fun test() { t.account(JSONObject(t.call { Request.Builder().url(root).bearer(it).build() }).optString("id")) }

    override fun upload(file: File, name: String, mime: String, folder: String?): String {
        val path = listOfNotNull(folder, name).joinToString("/") { Uri.encode(it) }
        val s = JSONObject(t.call { Request.Builder().url("$root:/$path:/createUploadSession").bearer(it).post(JSONObject().put("item", JSONObject().put("@microsoft.graph.conflictBehavior", "rename")).toString().toRequestBody(JSON)).build() }).getString("uploadUrl")
        if (file.length() == 0L) throw FileProblem("$name is empty")
        val part = 32 * 320 * 1024
        val size = file.length()
        file.inputStream().use { i ->
            var at = 0L
            while (true) {
                val b = i.readNBytesCompat(part)
                val r = ask(Request.Builder().url(s).header("Content-Range", "bytes $at-${at + b.size - 1}/$size").put(b.toRequestBody(OCTETS)).build())
                at += b.size
                if (at >= size) return JSONObject(r).getString("id")
            }
        }
    }

    override fun list(): List<Remote> = ArrayList<Remote>().also { walk("$root/children", it, 0) }
    private fun walk(first: String, out: MutableList<Remote>, depth: Int) {
        var url: String? = first
        while (url != null) {
            val u = url
            val j = JSONObject(t.call { Request.Builder().url(u).bearer(it).build() })
            j.getJSONArray("value").let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { if (it.has("folder")) { if (depth < 2) walk("https://graph.microsoft.com/v1.0/me/drive/items/${it.getString("id")}/children", out, depth + 1) } else out += Remote(it.getString("id"), it.getString("name"), it.optLong("size")) } }
            url = j.optString("@odata.nextLink").ifEmpty { null }
        }
    }
    override fun download(remote: Remote, to: File) = fetch(t.request("https://graph.microsoft.com/v1.0/me/drive/items/${remote.id}/content").build(), to)
}

class WebDav(c: JSONObject) : Provider {
    /** Redirects are not followed when writing: an upload that ends up on a login page would look like a success. */
    private val direct = Http.transfer.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val base = c.getString("url").trim().let { if (it.endsWith("/")) it else "$it/" }.toHttpUrl()
    private val auth = Credentials.basic(c.optString("user"), c.optString("password"), Charsets.UTF_8)
    private val made = HashSet<String>()
    private fun url(vararg parts: String) = base.newBuilder().apply { parts.forEach { addPathSegment(it) } }.build()
    private fun request(u: okhttp3.HttpUrl) = Request.Builder().url(u).header("Authorization", auth)

    override fun test() {
        ask(request(base).method("PROPFIND", "".toRequestBody(null)).header("Depth", "0").build())
        mkdir("OpenACR")
    }

    private fun mkdir(vararg parts: String) { if (made.add(parts.joinToString("/"))) ask(request(url(*parts)).method("MKCOL", null).build()) { it in 200..299 || it == 405 || it == 301 } }

    override fun upload(file: File, name: String, mime: String, folder: String?): String {
        val dirs = listOfNotNull("OpenACR", folder)
        for (i in 1..dirs.size) mkdir(*dirs.take(i).toTypedArray())
        for (n in names(name)) {
            val u = url(*(dirs + n).toTypedArray())
            // Never replaces a file that is already there.
            val code = direct.newCall(request(u).header("If-None-Match", "*").put(file.asRequestBody(mime.toMediaTypeOrNull() ?: OCTETS)).build()).execute().use { r -> if (r.code == 412) 412 else { r.checked(); r.code } }
            if (code != 412) return u.encodedPath
        }
        throw FileProblem("Too many files with the same name")
    }

    override fun list(): List<Remote> = ArrayList<Remote>().also { walk(url("OpenACR", ""), it, 0) }

    private fun walk(dir: okhttp3.HttpUrl, out: MutableList<Remote>, depth: Int) {
        val xml = ask(request(dir).method("PROPFIND", "".toRequestBody(null)).header("Depth", "1").build()) { it in 200..299 || it == 404 }
        for (e in DavXml.parse(xml)) {
            val u = dir.resolve(e.href) ?: continue
            if (u.host != dir.host || u.scheme != dir.scheme || u.port != dir.port || u.encodedPath.trimEnd('/') == dir.encodedPath.trimEnd('/')) continue
            if (e.folder) { if (depth < 2) walk(u, out, depth + 1) } else out += Remote(u.encodedPath, u.pathSegments.last { it.isNotEmpty() }, e.size)
        }
    }

    override fun download(remote: Remote, to: File) = fetch(request(base.resolve(remote.id)!!).build(), to)
}

class Ftp(private val c: JSONObject) : Provider {
    private val tls = c.optBoolean("tls", true)
    private val dir = c.optString("path").trim('/')
    private var open: FTPClient? = null
    /** Where paths begin: at the top if the user wrote it that way, else in the folder the server opens after signing in. */
    private var start = "/"
    private val root get() = listOf(start.trim('/'), dir, "OpenACR").filter { it.isNotEmpty() }.joinToString("/", "/")

    private fun client(): FTPClient = open ?: (if (tls) FTPSClient(false) else FTPClient()).also { f ->
        f.connectTimeout = 15_000
        f.setDefaultTimeout(20_000)
        f.controlEncoding = "UTF-8"
        if (f is FTPSClient) {
            // The library's own check only looks at dates. The phone's list of trusted issuers and the name decide here.
            f.trustManager = TrustManagerUtils.getDefaultTrustManager(null)
            f.hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
            f.isEndpointCheckingEnabled = true
        }
        f.connect(c.getString("host"), c.optInt("port", 21))
        if (!FTPReply.isPositiveCompletion(f.replyCode)) throw IOException("Server refused: ${f.replyString?.trim()}")
        if (!f.login(c.optString("user", "anonymous"), c.optString("password"))) throw IOException("Wrong user name or password")
        if (f is FTPSClient) { f.execPBSZ(0); f.execPROT("P") }
        f.enterLocalPassiveMode()
        f.setFileType(FTP.BINARY_FILE_TYPE)
        f.setDataTimeout(java.time.Duration.ofSeconds(60))
        if (!c.optString("path").startsWith("/")) start = f.printWorkingDirectory()?.takeIf { it.startsWith("/") } ?: "/"
        open = f
    }

    private fun enter(vararg parts: String) {
        val f = client()
        f.changeWorkingDirectory(start)
        for (p in parts.flatMap { it.split('/') }.filter { it.isNotEmpty() }) if (!f.changeWorkingDirectory(p) && !(f.makeDirectory(p) && f.changeWorkingDirectory(p))) throw IOException("Cannot open folder $p")
    }

    override fun test() = enter(dir, "OpenACR")

    override fun upload(file: File, name: String, mime: String, folder: String?): String {
        enter(dir, "OpenACR", folder.orEmpty())
        val f = client()
        val there = f.listNames()?.map { it.substringAfterLast('/') }?.toSet().orEmpty()
        val n = names(name).firstOrNull { it !in there } ?: throw FileProblem("Too many files with the same name")
        // Under another name until it is complete, so a half file is never taken for a backup.
        if (!file.inputStream().use { f.storeFile("$n.part", it) }) throw IOException("Upload failed: ${f.replyString?.trim()}")
        if (!f.rename("$n.part", n)) throw IOException("Upload failed: ${f.replyString?.trim()}")
        return listOfNotNull(root, folder, n).joinToString("/")
    }

    override fun list(): List<Remote> { enter(dir, "OpenACR"); return ArrayList<Remote>().also { walk(root, it, 0) } }
    private fun walk(path: String, out: MutableList<Remote>, depth: Int) {
        for (e in client().listFiles(path)) { if (e == null || e.name == "." || e.name == "..") continue; if (e.isDirectory) { if (depth < 2) walk("$path/${e.name}", out, depth + 1) } else out += Remote("$path/${e.name}", e.name, e.size) }
    }
    override fun download(remote: Remote, to: File) { if (!to.outputStream().use { client().retrieveFile(remote.id, it) }) throw IOException("Download failed: ${client().replyString?.trim()}") }
    override fun close() { open?.let { runCatching { it.logout() }; runCatching { it.disconnect() } } }
}

class Sftp(private val c: JSONObject, private val save: (JSONObject) -> Unit) : Provider {
    private var session: Session? = null
    private var open: ChannelSftp? = null
    private val dir = c.optString("path").trimEnd('/')

    private fun sftp(): ChannelSftp = open ?: run {
        val j = JSch()
        c.optString("key").takeIf { it.isNotBlank() }?.let { j.addIdentity("key", it.toByteArray(), null, c.optString("password").toByteArray()) }
        val s = j.getSession(c.optString("user"), c.getString("host"), c.optInt("port", 22))
        s.setPassword(c.optString("password"))
        // The server's key is remembered at the first connection. A different key later means something is wrong.
        // Checked while connecting, before the password is sent.
        val known = c.optString("hostKey")
        if (known.isNotEmpty()) {
            val host = c.getString("host").let { h -> val p = c.optInt("port", 22); if (p == 22) h else "[$h]:$p" }
            j.hostKeyRepository.add(HostKey(host, Base64.decode(known.substringAfter(' '), Base64.NO_WRAP)), null)
            s.setConfig("server_host_key", known.substringBefore(' ').let { if (it == "ssh-rsa") "rsa-sha2-512,rsa-sha2-256,ssh-rsa" else it })
        }
        s.setConfig("StrictHostKeyChecking", if (known.isEmpty()) "no" else "yes")
        s.timeout = 20_000
        try { s.connect(20_000) } catch (e: JSchException) { throw if (e is JSchHostKeyException) IdentityChanged() else e }
        if (known.isEmpty()) { c.put("hostKey", s.hostKey.type + " " + s.hostKey.key); save(c) }
        session = s
        (s.openChannel("sftp") as ChannelSftp).also { it.connect(20_000); open = it }
    }

    private fun mkdirs(path: String) { val s = sftp(); var p = if (path.startsWith("/")) "" else s.home; for (part in path.split('/').filter { it.isNotEmpty() }) { p = "$p/$part"; runCatching { s.stat(p) }.onFailure { s.mkdir(p) } } }
    private fun at(vararg more: String?) = (listOf(dir) + more.filterNotNull()).filter { it.isNotEmpty() }.joinToString("/")

    override fun test() = mkdirs(at("OpenACR"))
    override fun upload(file: File, name: String, mime: String, folder: String?): String {
        val p = at("OpenACR", folder)
        mkdirs(p)
        val s = sftp()
        val n = names(name).firstOrNull { runCatching { s.stat("$p/$it") }.isFailure } ?: throw FileProblem("Too many files with the same name")
        s.put(file.path, "$p/$n.part")
        s.rename("$p/$n.part", "$p/$n")
        return "$p/$n"
    }
    override fun list(): List<Remote> { mkdirs(at("OpenACR")); return ArrayList<Remote>().also { walk(at("OpenACR"), it, 0) } }
    private fun walk(p: String, out: MutableList<Remote>, depth: Int) {
        for (e in sftp().ls(p)) { val x = e as ChannelSftp.LsEntry; if (x.filename.startsWith(".")) continue; if (x.attrs.isDir) { if (depth < 2) walk("$p/${x.filename}", out, depth + 1) } else out += Remote("$p/${x.filename}", x.filename, x.attrs.size) }
    }
    override fun download(remote: Remote, to: File) = sftp().get(remote.id, to.path)
    override fun close() { runCatching { open?.disconnect() }; runCatching { session?.disconnect() } }
}

/** Sends each recording as an attachment. There is no way back from a mailbox, so restore is not offered. */
class Email(private val c: JSONObject) : Provider {
    override val canRestore get() = false

    private fun session(): javax.mail.Session {
        val ssl = c.optInt("port", 465) == 465
        val p = Properties().apply {
            put("mail.smtp.host", c.getString("host")); put("mail.smtp.port", c.optInt("port", 465).toString()); put("mail.smtp.auth", "true")
            put("mail.smtp.connectiontimeout", "20000"); put("mail.smtp.timeout", "60000"); put("mail.smtp.writetimeout", "60000"); put("mail.smtp.ssl.checkserveridentity", "true")
            if (ssl) put("mail.smtp.ssl.enable", "true") else { put("mail.smtp.starttls.enable", "true"); put("mail.smtp.starttls.required", "true") }
        }
        return javax.mail.Session.getInstance(p, object : Authenticator() { override fun getPasswordAuthentication() = PasswordAuthentication(c.getString("user"), c.getString("password")) })
    }

    override fun test() { session().getTransport("smtp").use { it.connect() } }

    override fun upload(file: File, name: String, mime: String, folder: String?): String {
        if (file.length() > 24_000_000) throw FileProblem("$name is too large for an email")
        val m = MimeMessage(session())
        m.setFrom(InternetAddress(c.optString("from").ifBlank { c.getString("user") }))
        m.setRecipients(Message.RecipientType.TO, InternetAddress.parse(c.optString("to").ifBlank { c.getString("user") }))
        m.setSubject("OpenACR: $name", "UTF-8")
        val body = MimeBodyPart().apply { setText(name, "UTF-8") }
        val part = MimeBodyPart().apply { dataHandler = DataHandler(object : FileDataSource(file) { override fun getContentType() = mime }); fileName = javax.mail.internet.MimeUtility.encodeText(name, "UTF-8", null) }
        m.setContent(MimeMultipart().apply { addBodyPart(body); addBodyPart(part) })
        try { Transport.send(m) } catch (e: SendFailedException) { throw FileProblem(e.message ?: "The mail was refused", true) }
        return m.messageID ?: name
    }
    override fun list() = emptyList<Remote>()
    override fun download(remote: Remote, to: File) = throw IOException("Not possible with email")
}

/** Any folder the phone can reach: a card, a USB stick, or one that another app keeps in sync. */
class Folder(private val ctx: Context, private val tree: Uri) : Provider {
    private fun root() = DocumentFile.fromTreeUri(ctx, tree)?.takeIf { it.canWrite() } ?: throw IOException("The folder is not available")
    private val dirs = HashMap<String, DocumentFile>()
    override fun test() { root() }
    override fun upload(file: File, name: String, mime: String, folder: String?): String {
        val d = if (folder == null) root() else dirs.getOrPut(folder) { root().let { it.findFile(folder) ?: it.createDirectory(folder) ?: throw IOException("Cannot create $folder") } }
        val f = d.createFile(mime, name) ?: throw IOException("Cannot create the file")
        try { file.inputStream().use { i -> ctx.contentResolver.openOutputStream(f.uri)!!.use { i.copyTo(it) } } } catch (t: Throwable) { f.delete(); throw t }
        return f.uri.toString()
    }
    override fun list(): List<Remote> = ArrayList<Remote>().also { walk(root(), it, 0) }
    private fun walk(d: DocumentFile, out: MutableList<Remote>, depth: Int) { for (f in d.listFiles()) if (f.isDirectory) { if (depth < 2) walk(f, out, depth + 1) } else out += Remote(f.uri.toString(), f.name ?: continue, f.length()) }
    override fun download(remote: Remote, to: File) { ctx.contentResolver.openInputStream(remote.id.toUri())!!.use { i -> to.outputStream().use { i.copyTo(it) } } }
}

/** Reads the few facts needed out of a WebDAV folder listing. */
object DavXml {
    class Entry(val href: String, val folder: Boolean, val size: Long)
    private val response = Regex("<(?:[\\w-]+:)?response[\\s>].*?</(?:[\\w-]+:)?response>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private fun tag(s: String, name: String) = Regex("<(?:[\\w-]+:)?$name(?:\\s[^>]*)?>(.*?)</(?:[\\w-]+:)?$name>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).find(s)?.groupValues?.get(1)?.trim()
    fun parse(xml: String): List<Entry> = response.findAll(xml).mapNotNull { m ->
        val href = tag(m.value, "href")?.replace("&amp;", "&") ?: return@mapNotNull null
        Entry(href, Regex("<(?:[\\w-]+:)?collection\\s*/?>", RegexOption.IGNORE_CASE).containsMatchIn(m.value), tag(m.value, "getcontentlength")?.toLongOrNull() ?: 0)
    }.toList()
}
