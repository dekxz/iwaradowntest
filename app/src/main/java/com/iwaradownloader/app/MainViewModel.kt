package com.iwaradownloader.app

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MainViewModel(app: Application) : AndroidViewModel(app) {

    enum class Fmt(val label: String) {
        MP4("MP4 (Video)"), GIF("GIF (Animation)"), MP3("MP3 (Audio)"), IMAGE("Image (Original)")
    }

    data class Quality(val label: String, val id: String)
    data class Msg(val title: String, val text: String)

    private val ctx = app
    val account = AccountStore(app)
    val history = DownloadHistory(app)
    private val images = IwaraImages()

    // ---- UI state ----
    val url = MutableStateFlow("")
    val useAccount = MutableStateFlow(account.hasAccount())
    val accountStatus = MutableStateFlow(account.statusText())
    val accountLoggedIn = MutableStateFlow(account.hasAccount())
    val format = MutableStateFlow(Fmt.MP4)
    val qualities = MutableStateFlow(listOf(Quality("Best", "best")))
    val qualityIndex = MutableStateFlow(0)
    val qualityEnabled = MutableStateFlow(false)
    val logText = MutableStateFlow("")
    val busy = MutableStateFlow(false)
    val downloading = MutableStateFlow(false)
    val message = MutableStateFlow<Msg?>(null)
    val historyLabel = MutableStateFlow(history.label())
    val historyPicked = MutableStateFlow(history.isPicked())

    private var job: Job? = null
    @Volatile private var cancelled = false
    private val pid = "iwdl"

    // ---- helpers ----
    private fun log(s: String) {
        logText.update { old ->
            val n = old + s + "\n"
            if (n.length > 80_000) n.takeLast(60_000) else n
        }
    }

    private fun show(title: String, text: String) { message.value = Msg(title, text) }
    fun dismissMessage() { message.value = null }

    /** Also switches the format so it fits the link: image posts -> Image, video posts -> not Image. */
    fun setUrl(s: String) {
        url.value = s
        when (Utils.parse(s)?.kind) {
            Utils.Kind.IMAGE -> if (format.value != Fmt.IMAGE) format.value = Fmt.IMAGE
            Utils.Kind.VIDEO -> if (format.value == Fmt.IMAGE) format.value = Fmt.MP4
            null -> Unit
        }
    }
    fun setFormat(f: Fmt) { format.value = f }
    fun setUseAccount(b: Boolean) { useAccount.value = b }

    // ---- history file ----
    private fun refreshHistoryInfo() {
        historyLabel.value = history.label()
        historyPicked.value = history.isPicked()
    }

    /** "Pick existing history file": use a file chosen with the system file picker. */
    fun useHistoryFile(uri: Uri) {
        if (busy.value) { show("Please wait", "Finish or cancel the current operation first."); return }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { history.usePickedFile(uri) }
            refreshHistoryInfo()
            show(if (result.ok) "History file" else "Could not use that file", result.message)
        }
    }

    fun useDefaultHistory() {
        if (busy.value) { show("Please wait", "Finish or cancel the current operation first."); return }
        history.useDefault()
        refreshHistoryInfo()
        show("History file", "Using the app's own ${DownloadHistory.NAME} in Downloads/${MediaExporter.FOLDER} again.")
    }

    private fun refreshAccountInfo() {
        accountStatus.value = account.statusText()
        accountLoggedIn.value = account.hasAccount()
    }

    /** Saves the Iwara login and, when possible, checks it against the Iwara API. */
    fun login(email: String, password: String) {
        if (busy.value) { show("Please wait", "Finish or cancel the current operation first."); return }
        account.save(email, password)
        useAccount.value = true
        refreshAccountInfo()
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) {
                try { images.verifyLogin(email, password); null } catch (e: Exception) { e.message ?: "unknown error" }
            }
            if (error == null) show("Iwara account", "Logged in successfully.")
            else show(
                "Iwara account",
                "The login was saved, but it could not be verified right now:\n$error\n\n" +
                    "If downloads of private items fail, check the email and password."
            )
        }
    }

    fun logout() {
        account.clear()
        useAccount.value = false
        refreshAccountInfo()
    }

    private fun launchJob(block: suspend () -> Unit) {
        busy.value = true
        job = viewModelScope.launch {
            try {
                val err = App.ready.await()
                if (err != null) { show("Error", err); return@launch }
                block()
            } finally {
                busy.value = false
            }
        }
    }

    private fun accountOk(): Boolean {
        if (useAccount.value && !account.hasAccount()) {
            show("Iwara account", "Log in first, or turn off 'Use Iwara account'.")
            return false
        }
        return true
    }

    /** Parses the URL and checks that it fits the chosen format. Shows a message and returns null if not. */
    private fun checkLink(u: String, fmt: Fmt): Utils.IwaraLink? {
        val link = Utils.parse(u)
        if (link == null) {
            show("Invalid URL", "Please enter an Iwara video or image URL\n(iwara.tv/video/... or iwara.tv/image/...).")
            return null
        }
        if (fmt == Fmt.IMAGE && link.kind != Utils.Kind.IMAGE) {
            show("Video link", "This is a video. Choose MP4, GIF or MP3 as the download format.")
            return null
        }
        if (fmt != Fmt.IMAGE && link.kind == Utils.Kind.IMAGE) {
            show("Image post", "This is an image post. Choose \"Image (Original)\" as the download format.")
            return null
        }
        return link
    }

    private fun credentials(): Pair<String, String>? =
        if (useAccount.value && account.hasAccount()) account.email to account.password else null

    private fun rank(name: String): Int = when {
        name.equals("source", true) -> Int.MAX_VALUE
        name.equals("preview", true) -> -1
        else -> name.toIntOrNull() ?: 0
    }

    /** First format named in [prefer] (e.g. "540"), otherwise the best one ("Source"). The short preview clip is ignored. */
    private fun choose(formats: List<IwaraImages.VideoFormat>, prefer: List<String>): IwaraImages.VideoFormat {
        val usable = formats.filter { !it.name.equals("preview", true) }.ifEmpty { formats }
        for (p in prefer) usable.firstOrNull { it.name.equals(p, true) }?.let { return it }
        return usable.maxByOrNull { rank(it.name) } ?: error("no downloadable video file found")
    }

    /** [login] is false for direct file links: no yt-dlp extractor is involved, so no credentials are needed. */
    private suspend fun ytdlp(
        target: String,
        login: Boolean = true,
        aria2: Boolean = false,
        configure: YoutubeDLRequest.() -> Unit
    ): String =
        withContext(Dispatchers.IO) {
            fun run(useAria2: Boolean): String {
                val req = YoutubeDLRequest(target)
                req.configure()
                if (login && useAccount.value && account.hasAccount()) {
                    // Iwara logs in through its API; yt-dlp's Iwara extractor reads these two options.
                    req.addOption("--username", account.email)
                    req.addOption("--password", account.password)
                }
                if (useAria2) {
                    // 16 connections to the same file, 1 MB pieces; no pre-allocation so progress starts at once
                    req.addOption("--downloader", "libaria2c.so")
                    req.addOption(
                        "--external-downloader-args",
                        "aria2c:-x 16 -s 16 -k 1M --file-allocation=none --summary-interval=1"
                    )
                }
                val response = YoutubeDL.getInstance().execute(req, pid) { progress, _, line ->
                    // Skip per-percent spam, keep the meaningful lines.
                    if (line.isNotBlank() && !(line.contains("ETA") && !line.contains("100%"))) log(line.trim())
                }
                return response.out
            }

            if (aria2 && App.aria2Ready) {
                log("Using aria2c (16 connections)")
                try {
                    run(true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (cancelled) throw e
                    log("aria2c failed (${e.message?.lineSequence()?.firstOrNull()}), retrying with the normal downloader...")
                    run(false)
                }
            } else run(false)
        }

    // ---- fetch formats ----
    fun fetchFormats() {
        val u = url.value.trim()
        if (u.isEmpty()) { show("Input Required", "Please enter an Iwara video URL."); return }
        val link = Utils.parse(u)
        if (link == null) { checkLink(u, Fmt.MP4); return }
        if (link.kind != Utils.Kind.VIDEO) {
            show("Image post", "Image posts have no video formats. Choose \"Image (Original)\" and tap Download.")
            return
        }
        if (busy.value || !accountOk()) return
        cancelled = false
        downloading.value = false
        logText.value = ""
        qualityEnabled.value = false
        qualities.value = listOf(Quality("Fetching...", "best"))
        qualityIndex.value = 0
        launchJob {
            try {
                val post = images.fetchVideo(link.id, credentials())
                val parsed = post.formats
                    .filter { !it.name.equals("preview", true) }
                    .sortedByDescending { rank(it.name) } // best first
                    .map {
                        val h = it.name.toIntOrNull()
                        Quality(if (h != null) "${it.name}: ${it.ext} @ ${h}p" else "${it.name}: ${it.ext}", it.name)
                    }
                log("Found ${parsed.size} format(s)")
                if (parsed.isEmpty()) log("\nCould not find specific formats, will use 'best'.")
                qualities.value = listOf(Quality("Best", "best")) + parsed
            } catch (e: Exception) {
                qualities.value = listOf(Quality("Best", "best"))
                log("ERROR: ${e.message}")
                show("Error", "Failed to fetch formats. See log for details.")
            } finally {
                qualityIndex.value = 0
                qualityEnabled.value = true
            }
        }
    }

    // ---- download / cancel ----
    fun onDownloadClicked() {
        if (downloading.value) cancel() else startDownload()
    }

    private fun cancel() {
        cancelled = true
        log("\n--- Cancelling operation... Please wait ---")
        try { YoutubeDL.getInstance().destroyProcessById(pid) } catch (_: Exception) {}
        job?.cancel()
    }

    private fun startDownload() {
        val u = url.value.trim()
        if (u.isEmpty()) { show("Input Required", "Please enter a URL."); return }

        val fmt = format.value
        val link = checkLink(u, fmt) ?: return
        if (busy.value || !accountOk()) return

        val ident = when (fmt) {
            Fmt.MP4 -> qualities.value.getOrNull(qualityIndex.value)?.id ?: "best"
            Fmt.GIF -> "GIF"
            Fmt.MP3 -> "MP3"
            Fmt.IMAGE -> "Image"
        }

        cancelled = false
        downloading.value = true
        logText.value = ""
        launchJob {
            // One history entry per post (canonical URL), so any URL form of the same post is recognised.
            // The history read happens off the main thread; contains() never throws.
            if (withContext(Dispatchers.IO) { history.contains(link.canonical, ident) }) {
                show("Already Downloaded", "This post is already in your history file (selected quality/format: $ident).")
                downloading.value = false
                return@launchJob
            }
            runDownload(link, fmt, ident)
        }
    }

    private suspend fun runDownload(link: Utils.IwaraLink, fmt: Fmt, ident: String) {
        val work = File(ctx.cacheDir, "work_${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val count = if (fmt == Fmt.IMAGE) downloadImages(link, work) else downloadMedia(link, fmt, ident, work)
            // File I/O belongs off the main thread; append() never throws, it reports success as a Boolean.
            val logged = withContext(Dispatchers.IO) { history.append(link.canonical, ident) }
            if (logged) {
                log("\n--- Logged to history: ${link.canonical}|$ident ---")
            } else {
                log("\n--- WARNING: could not write to the history file (${history.label()}). ---")
            }
            show(
                "Success",
                "All operations finished successfully! ($count file(s) saved to Downloads/${MediaExporter.FOLDER})" +
                    if (logged) "" else "\n\nNote: this download could not be added to the history file."
            )
        } catch (e: CancellationException) {
            onCancelled()
            throw e
        } catch (e: Exception) {
            if (cancelled) onCancelled()
            else {
                log("\nERROR: ${e.message}")
                show("Download Failed", "The process failed. Please check the log for details.")
            }
        } finally {
            work.deleteRecursively()
            downloading.value = false
        }
    }

    private fun onCancelled() {
        log("\n--- Operation Cancelled by User ---")
        show("Cancelled", "The operation was cancelled.")
    }

    private suspend fun downloadMedia(link: Utils.IwaraLink, fmt: Fmt, ident: String, work: File): Int {
        log("--- Fetching video info to create filename... ---")
        // Iwara's API is queried here (OkHttp) instead of through yt-dlp's Iwara extractor, which needs
        // browser impersonation that the bundled yt-dlp cannot do. yt-dlp only gets the direct file link.
        val post = images.fetchVideo(link.id, credentials())
        val uploader = post.uploader.trim()
        val title = post.title.trim()

        // "<uploader> - <title>"
        val base = if (uploader.isNotEmpty()) "$uploader - $title" else title
        val name = Utils.sanitizeFilename(base)
        log("Sanitized Filename: $name\n")

        // yt-dlp runs inside an embedded Python whose locale may not be UTF-8, which mangles or rejects
        // Chinese/Japanese/Korean names. So it writes to a plain ASCII name and the real (Unicode) name
        // is applied when the finished file is moved to Downloads.
        val template = File(work, "media").absolutePath + ".%(ext)s"

        val file = when (fmt) {
            // Iwara serves complete MP4s ("source", "540", "360"), so no separate audio is merged.
            Fmt.MP4 -> choose(post.formats, if (ident == "best") emptyList() else listOf(ident))
            // a mid-size source is plenty for a 640px-wide GIF and converts much faster than "source"
            Fmt.GIF -> choose(post.formats, listOf("540", "360"))
            // no audio-only stream on Iwara: take a small complete MP4 and extract its audio
            Fmt.MP3 -> choose(post.formats, listOf("360", "540"))
            Fmt.IMAGE -> error("not a video format")
        }
        log("Using format: ${file.name}")

        when (fmt) {
            Fmt.MP4 -> {
                ytdlp(file.url, login = false, aria2 = true) {
                    addOption("--referer", "https://www.iwara.tv/")
                    addOption("-o", template)
                    addOption("--merge-output-format", "mp4")
                }
            }
            Fmt.GIF -> {
                log("--- Starting GIF Conversion ---")
                ytdlp(file.url, login = false, aria2 = true) {
                    addOption("--referer", "https://www.iwara.tv/")
                    addOption("-o", template)
                    addOption("--recode-video", "gif")
                    // Same filter chain as the desktop app's ffmpeg call (-an drops any audio)
                    addOption(
                        "--postprocessor-args",
                        "VideoConvertor:-an -vf fps=15,scale=640:-1:flags=lanczos,split[s0][s1];[s0]palettegen[p];[s1][p]paletteuse -loop 0"
                    )
                }
                log("--- GIF Conversion Complete ---")
            }
            Fmt.MP3 -> {
                log("--- Starting MP3 Conversion ---")
                ytdlp(file.url, login = false, aria2 = true) {
                    addOption("--referer", "https://www.iwara.tv/")
                    addOption("-o", template)
                    addOption("-x")
                    addOption("--audio-format", "mp3")
                    addOption("--audio-quality", "0")
                }
                log("--- MP3 Conversion Complete ---")
            }
            Fmt.IMAGE -> Unit
        }
        val finalExt = when (fmt) { Fmt.GIF -> "gif"; Fmt.MP3 -> "mp3"; else -> null }
        val (n, failed) = exportOutputs(work, finalExt, name)
        // nothing produced, or a file that could not be saved, is a failure: don't record it in the history
        if (n == 0 || failed > 0) {
            error("The file could not be saved. This post was NOT added to the history, so you can retry it.")
        }
        return n
    }

    private suspend fun downloadImages(link: Utils.IwaraLink, work: File): Int {
        log("--- Starting image download (all images of the post) ---")
        val credentials = if (useAccount.value && account.hasAccount()) account.email to account.password else null
        val post = images.fetch(link.id, credentials)
        log("Found ${post.files.size} image(s)")
        var saved = 0
        var failedImages = 0
        post.files.forEachIndexed { i, file ->
            currentCoroutineContext().ensureActive()
            // "<uploader> - <title>_<num>.<ext>"
            val label = Utils.takeChars(post.title.ifBlank { link.id }, 50)
            val base = if (post.uploader.isNotEmpty()) "${post.uploader} - $label" else label
            val name = Utils.sanitizeFilename(base, 80) + "_${i + 1}"
            val f = File(work, "image.${file.ext}")
            images.download(file.url, f)
            val (n, failed) = exportOutputs(work, null, name)
            saved += n
            if (n == 0 || failed > 0) failedImages++
        }
        if (failedImages > 0) {
            error(
                "$failedImages of ${post.files.size} image(s) could not be saved. " +
                    "This post was NOT added to the history, so you can retry it."
            )
        }
        return saved
    }

    /** Moves finished files from the work dir into Downloads/IwaraDownloader. */
    private fun exportOutputs(work: File, onlyExt: String? = null, baseName: String? = null): Pair<Int, Int> {
        var n = 0
        var failed = 0
        work.listFiles()?.filter { f ->
            f.isFile && listOf("part", "ytdl", "temp").none { f.name.endsWith(".$it") }
        }?.forEach { f ->
            if (onlyExt != null && !f.extension.equals(onlyExt, true)) {
                log("Skipping leftover file: ${f.name}")
                f.delete()
                return@forEach
            }
            // Never overwrite: Name, Name_1, Name_2 ...
            val finalName = MediaExporter.uniqueName(ctx, baseName ?: f.nameWithoutExtension, f.extension)
            if (MediaExporter.export(ctx, f, finalName)) {
                log("Saved: $finalName")
                n++
            } else {
                log("ERROR: could not save $finalName")
                failed++
            }
            f.delete()
        }
        return n to failed
    }

    // ---- yt-dlp update (the Iwara extractor breaks whenever the site changes) ----
    fun updateYtDlp() {
        if (busy.value) return
        logText.value = ""
        log("--- Updating yt-dlp (nightly channel)... ---")
        launchJob {
            try {
                val version = withContext(Dispatchers.IO) {
                    // The library skips the download when a saved tag matches the latest release, even if
                    // the file on disk is older. Forget the tag so the file is always fetched again.
                    ctx.getSharedPreferences("youtubedl-android", Context.MODE_PRIVATE)
                        .edit().remove("dlpVersion").commit()
                    YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel.NIGHTLY)
                    // ask yt-dlp itself, which also proves the new file runs
                    val req = YoutubeDLRequest(emptyList<String>())
                    req.addOption("--version")
                    YoutubeDL.getInstance().execute(req).out.trim()
                }
                log("yt-dlp version now: $version")
                show("yt-dlp", "Update finished. Version now: $version")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("ERROR: ${e.message}")
                show("yt-dlp update failed", "See the log for details.")
            }
        }
    }
}
