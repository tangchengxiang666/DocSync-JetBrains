package com.docsync.jetbrains.cli

import com.docsync.jetbrains.settings.DocSyncSettings
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

object DocSyncCliInstaller {

    private const val REPO = "tangchengxiang666/DocSync"
    private const val LATEST_API = "https://api.github.com/repos/$REPO/releases/latest"
    private val TAG_REGEX = Regex("\"tag_name\"\\s*:\\s*\"([^\"]+)\"")
    private val SEMVER_REGEX = Regex("v?(\\d+\\.\\d+\\.\\d+(?:[-+][0-9A-Za-z.-]+)?)")

    data class InstallResult(
        val executablePath: String,
        val version: String,
        val alreadyUpToDate: Boolean = false
    )

    fun installInBackground(
        project: Project,
        onSuccess: (InstallResult) -> Unit = {},
        onFailure: (String) -> Unit = {}
    ) {
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在检查并安装/更新 DocSync CLI...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val result = installSync(project, indicator)
                    val settings = DocSyncSettings.getInstance(project)
                    if (!result.alreadyUpToDate || settings.state.cliPath.isBlank()) {
                        settings.state.cliPath = result.executablePath
                    }
                    ApplicationManager.getApplication().invokeLater({
                        val title = if (result.alreadyUpToDate) {
                            "DocSync CLI 已是最新版本 (${result.version})"
                        } else {
                            "DocSync CLI 安装/更新成功 (${result.version})"
                        }
                        val body = if (result.alreadyUpToDate) {
                            "当前已安装最新版本，已跳过下载。\n路径：${result.executablePath}"
                        } else {
                            "已自动安装到：${result.executablePath}"
                        }
                        NotificationGroupManager.getInstance()
                            .getNotificationGroup("DocSync Notifications")
                            .createNotification(title, body, NotificationType.INFORMATION)
                            .notify(project)
                        onSuccess(result)
                    }, ModalityState.any())
                } catch (e: Exception) {
                    val msg = e.message ?: e.toString()
                    ApplicationManager.getApplication().invokeLater({
                        NotificationGroupManager.getInstance()
                            .getNotificationGroup("DocSync Notifications")
                            .createNotification(
                                "DocSync CLI 安装失败",
                                msg,
                                NotificationType.ERROR
                            )
                            .notify(project)
                        onFailure(msg)
                    }, ModalityState.any())
                }
            }
        })
    }

    fun installSync(project: Project, indicator: ProgressIndicator): InstallResult {
        indicator.isIndeterminate = true
        indicator.text = "正在查询 DocSync 最新版本..."
        val latestTag = fetchLatestTag()
        indicator.checkCanceled()

        // Check if current installed CLI is already on the latest version
        indicator.text = "正在检查本机已安装的 DocSync CLI 版本..."
        val configuredPath = DocSyncSettings.getInstance(project).state.cliPath
        val resolvedExe = DocSyncCliRunner.resolveExecutable(configuredPath)
        val verRes = DocSyncCliRunner.checkVersion(project, resolvedExe)
        if (verRes.exitCode == 0) {
            val installedVer = extractNormalizedVersion(verRes.stdout + " " + verRes.stderr)
            val latestVer = extractNormalizedVersion(latestTag)
            if (installedVer != null && latestVer != null && installedVer.equals(latestVer, ignoreCase = true)) {
                return InstallResult(
                    executablePath = resolvedExe,
                    version = latestTag,
                    alreadyUpToDate = true
                )
            }
        }
        indicator.checkCanceled()

        val (goOs, ext, binName) = detectOs()
        val goArch = detectArch()
        val assetName = "docsync_${latestTag}_${goOs}_${goArch}.$ext"
        val downloadUrl = "https://github.com/$REPO/releases/download/$latestTag/$assetName"

        val tempArchive = Files.createTempFile("docsync-cli-", ".$ext").toFile()
        try {
            indicator.text = "正在下载 $assetName..."
            downloadFile(downloadUrl, tempArchive, indicator)
            indicator.checkCanceled()

            indicator.isIndeterminate = true
            indicator.text = "正在解压并安装到 ~/.local/bin..."
            val installDir = File(System.getProperty("user.home"), ".local${File.separator}bin")
            if (!installDir.exists() && !installDir.mkdirs()) {
                throw IllegalStateException("无法创建安装目录: ${installDir.absolutePath}")
            }

            val finalFile = File(installDir, binName)
            val stagedFile = File(installDir, "$binName.tmp")
            if (stagedFile.exists()) stagedFile.delete()

            val extracted = if (ext == "zip") {
                extractBinaryFromZip(tempArchive, binName, stagedFile)
            } else {
                extractBinaryFromTarGz(tempArchive, binName, stagedFile)
            }
            if (!extracted) {
                throw IllegalStateException("压缩包 $assetName 中未找到可执行文件 $binName")
            }

            if (goOs != "windows") {
                stagedFile.setExecutable(true, false)
            }

            Files.move(
                stagedFile.toPath(),
                finalFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
            if (goOs != "windows") {
                finalFile.setExecutable(true, false)
            }
            return InstallResult(finalFile.absolutePath, latestTag, alreadyUpToDate = false)
        } finally {
            tempArchive.delete()
        }
    }

    private fun extractNormalizedVersion(text: String): String? {
        val m = SEMVER_REGEX.find(text) ?: return null
        return m.groupValues[1].trim()
    }

    private fun fetchLatestTag(): String {
        val conn = openConnection(LATEST_API, "application/vnd.github+json")
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("获取最新版本失败 (HTTP $code)，请检查网络连接或手动安装。")
            }
            val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val match = TAG_REGEX.find(body)
                ?: throw IllegalStateException("无法解析 GitHub Release 版本号。")
            return match.groupValues[1]
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadFile(urlStr: String, target: File, indicator: ProgressIndicator) {
        var currentUrl = urlStr
        var redirects = 0
        while (redirects < 6) {
            val conn = openConnection(currentUrl, "application/octet-stream")
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("下载重定向缺少 Location 头")
                currentUrl = loc
                redirects++
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw IllegalStateException("下载失败 (HTTP $code): $currentUrl")
            }
            val total = conn.contentLengthLong
            indicator.isIndeterminate = total <= 0
            conn.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    val buf = ByteArray(16 * 1024)
                    var downloaded = 0L
                    while (true) {
                        indicator.checkCanceled()
                        val read = input.read(buf)
                        if (read == -1) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (total > 0) {
                            indicator.fraction = (downloaded.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
                            val mbDone = String.format("%.1f", downloaded / (1024.0 * 1024.0))
                            val mbTotal = String.format("%.1f", total / (1024.0 * 1024.0))
                            indicator.text2 = "$mbDone MB / $mbTotal MB"
                        }
                    }
                }
            }
            conn.disconnect()
            return
        }
        throw IllegalStateException("下载重定向次数过多")
    }

    private fun openConnection(urlStr: String, accept: String): HttpURLConnection {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("User-Agent", "DocSync-JetBrains/0.3.0")
        conn.setRequestProperty("Accept", accept)
        return conn
    }

    private fun detectOs(): Triple<String, String, String> {
        val os = System.getProperty("os.name").lowercase()
        return when {
            os.contains("win") -> Triple("windows", "zip", "docsync.exe")
            os.contains("mac") || os.contains("darwin") -> Triple("darwin", "tar.gz", "docsync")
            else -> Triple("linux", "tar.gz", "docsync")
        }
    }

    private fun detectArch(): String {
        val arch = System.getProperty("os.arch").lowercase()
        return when {
            arch.contains("aarch64") || arch.contains("arm64") -> "arm64"
            else -> "amd64"
        }
    }

    private fun extractBinaryFromZip(zipFile: File, binName: String, outFile: File): Boolean {
        ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory) {
                    val name = entry.name.substringAfterLast('/')
                    if (name.equals(binName, ignoreCase = true)) {
                        FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun extractBinaryFromTarGz(tarGzFile: File, binName: String, outFile: File): Boolean {
        GZIPInputStream(BufferedInputStream(tarGzFile.inputStream())).use { gis ->
            val header = ByteArray(512)
            while (true) {
                val read = readFully(gis, header)
                if (read < 512) break
                if (header.all { it == 0.toByte() }) break

                val rawName = String(header, 0, 100, StandardCharsets.UTF_8).trimEnd('\u0000', ' ')
                val sizeStr = String(header, 124, 12, StandardCharsets.UTF_8).trimEnd('\u0000', ' ').trim()
                val size = if (sizeStr.isEmpty()) 0L else sizeStr.toLong(8)
                val typeFlag = header[156].toInt().toChar()

                val baseName = rawName.substringAfterLast('/')
                if ((typeFlag == '0' || typeFlag == '\u0000') && baseName.equals(binName, ignoreCase = true)) {
                    FileOutputStream(outFile).use { fos ->
                        copyExact(gis, fos, size)
                    }
                    return true
                } else {
                    skipExact(gis, size)
                }
                val pad = (512 - (size % 512)) % 512
                if (pad > 0) skipExact(gis, pad)
            }
        }
        return false
    }

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var offset = 0
        while (offset < buf.size) {
            val n = input.read(buf, offset, buf.size - offset)
            if (n == -1) return offset
            offset += n
        }
        return offset
    }

    private fun copyExact(input: InputStream, output: FileOutputStream, length: Long) {
        var remaining = length
        val buf = ByteArray(8192)
        while (remaining > 0) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, toRead)
            if (n == -1) break
            output.write(buf, 0, n)
            remaining -= n
        }
    }

    private fun skipExact(input: InputStream, length: Long) {
        var remaining = length
        val buf = ByteArray(4096)
        while (remaining > 0) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, toRead)
            if (n == -1) break
            remaining -= n
        }
    }
}
