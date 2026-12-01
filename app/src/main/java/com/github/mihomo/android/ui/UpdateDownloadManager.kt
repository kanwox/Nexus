@file:Suppress("InjectDispatcher")

package com.github.mihomo.android.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.github.mihomo.android.data.ConfigManager
import com.github.mihomo.android.data.NetworkClients
import com.github.mihomo.android.data.ProfileStore
import com.github.mihomo.android.data.SettingsManager
import com.github.mihomo.android.data.SsrfBlockedException
import com.github.mihomo.android.data.UpdateChecker
import com.github.mihomo.android.data.UpdateDownloadResult
import com.github.mihomo.android.data.UpdateVerifier
import com.github.mihomo.android.data.createSafeDns
import com.github.mihomo.android.data.redactUrl
import com.github.mihomo.android.i18n.AppStrings
import com.github.mihomo.android.service.MihomoVpnService
import com.github.mihomo.android.service.VpnState
import com.github.mihomo.android.ui.components.CupertinoToast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val MAX_UPDATE_APK_BYTES = 200L * 1024 * 1024
private const val MAX_SUMS_TEXT_BYTES = 1L * 1024 * 1024
private const val MAX_UPDATE_REDIRECT_HOPS = 10
private const val HTTP_MOVED_TEMP = 307
private const val HTTP_MOVED_PERM = 308
private const val MIN_PORT = 1
private const val MAX_PORT = 65535
private const val UPDATE_COPY_BUFFER_BYTES = 64 * 1024
private const val UPDATE_PROGRESS_CHUNK_BYTES = 512L * 1024
private const val READY_TOAST_DURATION_MS = 2000L
private const val UNVERIFIED_TOAST_DURATION_MS = 3500L

/** Application-scoped UI state for the in-app APK update downloader. */
sealed interface UpdateDownloadUiState {
    data object Idle : UpdateDownloadUiState

    data class Downloading(
        val assetName: String,
        val progress: Int? = null
    ) : UpdateDownloadUiState

    data class ReadyToInstall(
        val assetName: String,
        val file: File,
        val verified: Boolean,
        val promptInstall: Boolean = false
    ) : UpdateDownloadUiState

    data class Failed(
        val assetName: String,
        val reason: String
    ) : UpdateDownloadUiState
}

internal fun computeUpdateProgressPercent(bytesRead: Long, totalBytes: Long): Int? {
    if (totalBytes <= 0L) return null
    return ((bytesRead * 100L) / totalBytes).toInt().coerceIn(0, 100)
}

internal fun canReuseReadyDownload(
    state: UpdateDownloadUiState,
    requestedAssetName: String?
): Boolean =
    state is UpdateDownloadUiState.ReadyToInstall &&
        state.file.isFile &&
        (requestedAssetName == null || state.assetName == requestedAssetName)

internal fun isExpectedHashMissingWhenRequired(
    hasSumsAsset: Boolean,
    expectedHash: String?
): Boolean = hasSumsAsset && expectedHash.isNullOrBlank()

/**
 * Enforces HTTPS + [UpdateChecker.isTrustedReleaseUrl] on the initial request and every HTTP
 * redirect hop so update downloads (direct or proxied) can never be downgraded to HTTP or
 * redirected off official GitHub release hosts.
 */
internal fun createTrustedReleaseRedirectInterceptor(
    urlValidator: (String) -> Boolean = UpdateChecker::isTrustedReleaseUrl
): Interceptor = Interceptor { chain ->
    var currentRequest = chain.request()
    val initialUrl = currentRequest.url.toString()
    if (!urlValidator(initialUrl)) {
        throw SsrfBlockedException("不受信任的更新地址：${redactUrl(initialUrl)}")
    }
    var response = chain.proceed(currentRequest)
    var redirectCount = 0
    while (response.isRedirect) {
        val location = response.header("Location")?.trim()
        if (location.isNullOrEmpty()) return@Interceptor response
        val statusCode = response.code
        response.close()
        val nextUrl = currentRequest.url.resolve(location)
            ?: throw SsrfBlockedException("无效的更新重定向地址：${redactUrl(location)}")
        val nextUrlStr = nextUrl.toString()
        if (!urlValidator(nextUrlStr)) {
            throw SsrfBlockedException("不受信任的更新重定向地址：${redactUrl(nextUrlStr)}")
        }
        redirectCount++
        if (redirectCount > MAX_UPDATE_REDIRECT_HOPS) {
            throw ProtocolException("Too many update redirects: $redirectCount")
        }
        currentRequest = buildUpdateRedirectRequest(currentRequest, statusCode, nextUrl)
        response = chain.proceed(currentRequest)
    }
    response
}

private fun buildUpdateRedirectRequest(
    previousRequest: Request,
    statusCode: Int,
    targetUrl: HttpUrl
): Request {
    val builder = previousRequest.newBuilder().url(targetUrl)
    val sameOrigin = previousRequest.url.scheme == targetUrl.scheme &&
        previousRequest.url.host == targetUrl.host &&
        previousRequest.url.port == targetUrl.port
    if (!sameOrigin) {
        builder.removeHeader("Authorization")
        builder.removeHeader("Cookie")
        builder.removeHeader("Proxy-Authorization")
    }
    val preserveMethod = statusCode == HTTP_MOVED_TEMP || statusCode == HTTP_MOVED_PERM
    if (!preserveMethod && previousRequest.method != "GET" && previousRequest.method != "HEAD") {
        builder.get()
        builder.removeHeader("Transfer-Encoding")
        builder.removeHeader("Content-Length")
        builder.removeHeader("Content-Type")
    }
    return builder.build()
}

private fun getArchivePackageInfoCompat(
    pm: PackageManager,
    apkPath: String,
    flags: Int
): PackageInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    pm.getPackageArchiveInfo(apkPath, PackageManager.PackageInfoFlags.of(flags.toLong()))
} else {
    @Suppress("DEPRECATION")
    pm.getPackageArchiveInfo(apkPath, flags)
}

private fun getInstalledPackageInfoCompat(
    pm: PackageManager,
    packageName: String,
    flags: Int
): PackageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
} else {
    @Suppress("DEPRECATION")
    pm.getPackageInfo(packageName, flags)
}

/**
 * Owns APK update download, checksum verification, and pre-install verification outside
 * any screen's composition scope. Leaving AboutScreen does not cancel an active download,
 * and every [StateFlow] update happens on the main thread.
 */
object UpdateDownloadManager {

    private val scope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    private val _state = MutableStateFlow<UpdateDownloadUiState>(UpdateDownloadUiState.Idle)
    val state: StateFlow<UpdateDownloadUiState> = _state.asStateFlow()

    private val activeToken = AtomicLong(0L)
    private var downloadJob: Job? = null
    private var pendingUnknownSourcesApk: File? = null

    private val updateHttpClient: OkHttpClient by lazy {
        NetworkClients.baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.MINUTES)
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(createTrustedReleaseRedirectInterceptor())
            .dns(createSafeDns { false })
            .build()
    }

    private fun buildProxyDownloadClient(port: Int): OkHttpClient {
        require(port in MIN_PORT..MAX_PORT) { "Invalid local proxy port: $port" }
        return NetworkClients.baseClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.MINUTES)
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)))
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(createTrustedReleaseRedirectInterceptor())
            .build()
    }

    internal fun downloadCandidateClients(mixedPort: Int, vpnRunning: Boolean): List<OkHttpClient> =
        if (vpnRunning && mixedPort in MIN_PORT..MAX_PORT) {
            listOf(buildProxyDownloadClient(mixedPort), updateHttpClient)
        } else {
            listOf(updateHttpClient)
        }

    private fun fetchTextAsset(
        asset: UpdateChecker.ReleaseAsset,
        mixedPort: Int,
        vpnRunning: Boolean
    ): String? {
        if (!UpdateChecker.isTrustedReleaseUrl(asset.browserDownloadUrl)) return null
        val request = Request.Builder().url(asset.browserDownloadUrl).build()
        for (client in downloadCandidateClients(mixedPort, vpnRunning)) {
            val text = runCatching {
                client.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    ConfigManager.readBodyCapped(resp, MAX_SUMS_TEXT_BYTES, "Empty checksum response")
                }
            }.getOrNull()
            if (text != null) return text
        }
        return null
    }

    /** Starts an application-scoped APK download if one is not already active. */
    fun startDownload(
        context: Context,
        asset: UpdateChecker.ReleaseAsset,
        sumsAsset: UpdateChecker.ReleaseAsset?,
        lang: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) {
        val current = _state.value
        if (current is UpdateDownloadUiState.Downloading && downloadJob?.isActive == true) {
            return
        }
        val appContext = context.applicationContext
        val token = activeToken.incrementAndGet()
        downloadJob?.cancel()
        downloadJob = scope.launch {
            pendingUnknownSourcesApk = null
            _state.value = UpdateDownloadUiState.Downloading(assetName = asset.name, progress = null)
            CupertinoToast.show(AppStrings.get("settings_update_downloading", lang))
            var lastPercent = -1
            val result = downloadUpdateApk(
                context = appContext,
                token = token,
                asset = asset,
                sumsAsset = sumsAsset,
                lang = lang,
                ioDispatcher = ioDispatcher
            ) { bytesRead, totalBytes ->
                val percent = computeUpdateProgressPercent(bytesRead, totalBytes)
                if (percent != null && percent != lastPercent) {
                    lastPercent = percent
                    scope.launch {
                        if (activeToken.get() != token) return@launch
                        val cur = _state.value
                        if (cur is UpdateDownloadUiState.Downloading && cur.assetName == asset.name) {
                            _state.value = cur.copy(progress = percent)
                        }
                    }
                }
            }
            if (activeToken.get() != token) return@launch
            when (result) {
                is UpdateDownloadResult.Success -> {
                    val failureReason = withContext(ioDispatcher) {
                        preInstallCheck(appContext, result.file, lang)
                    }
                    if (activeToken.get() != token) return@launch
                    if (failureReason != null) {
                        _state.value = UpdateDownloadUiState.Failed(asset.name, failureReason)
                        CupertinoToast.show(failureReason, isDestructive = true)
                    } else {
                        val readyMessage = if (result.verified) {
                            AppStrings.get("settings_update_ready", lang)
                        } else {
                            AppStrings.get("settings_update_not_verified", lang)
                        }
                        val toastDuration = if (result.verified) {
                            READY_TOAST_DURATION_MS
                        } else {
                            UNVERIFIED_TOAST_DURATION_MS
                        }
                        _state.value = UpdateDownloadUiState.ReadyToInstall(
                            assetName = asset.name,
                            file = result.file,
                            verified = result.verified,
                            promptInstall = true
                        )
                        CupertinoToast.show(readyMessage, durationMs = toastDuration)
                    }
                }
                is UpdateDownloadResult.Failure -> {
                    _state.value = UpdateDownloadUiState.Failed(asset.name, result.reason)
                    CupertinoToast.show(
                        AppStrings.get("settings_update_install_failed", lang)
                            .replace("{reason}", result.reason),
                        isDestructive = true
                    )
                }
            }
        }
    }

    /** Marks the automatic one-shot install prompt on a finished download as handled. */
    fun consumeInstallPrompt() {
        val current = _state.value
        if (current is UpdateDownloadUiState.ReadyToInstall && current.promptInstall) {
            _state.value = current.copy(promptInstall = false)
        }
    }

    /** Clears a non-running terminal state (e.g. if the cached APK was removed externally). */
    fun clearFinishedState() {
        val current = _state.value
        if (current !is UpdateDownloadUiState.Downloading) {
            pendingUnknownSourcesApk = null
            _state.value = UpdateDownloadUiState.Idle
        }
    }

    /** Remembers the APK awaiting user authorization for unknown-source installs. */
    fun recordPendingUnknownSourcesApk(apk: File?) {
        pendingUnknownSourcesApk = apk
    }

    /** Returns and clears the pending APK when the unknown-sources permission has been granted. */
    fun takePendingUnknownSourcesApkIfInstallable(context: Context): File? {
        val apk = pendingUnknownSourcesApk ?: return null
        if (!apk.isFile || !context.packageManager.canRequestPackageInstalls()) {
            return null
        }
        pendingUnknownSourcesApk = null
        return apk
    }

    /** Fires the package installer for [apk], routing through the unknown-sources gate first. */
    fun installApk(
        context: Context,
        apk: File,
        lang: String,
        onRequestUnknownSources: ((File) -> Unit)? = null
    ) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            if (onRequestUnknownSources != null) {
                onRequestUnknownSources(apk)
            } else {
                runCatching {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        "package:${context.packageName}".toUri()
                    ).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                }
            }
            CupertinoToast.show(
                AppStrings.get("unknown_sources_required", lang),
                isDestructive = true
            )
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure { err ->
            CupertinoToast.show(
                AppStrings.get("settings_update_install_failed", lang)
                    .replace("{reason}", err.message ?: ""),
                isDestructive = true
            )
        }
    }

    private suspend fun downloadUpdateApk(
        context: Context,
        token: Long,
        asset: UpdateChecker.ReleaseAsset,
        sumsAsset: UpdateChecker.ReleaseAsset?,
        lang: String,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit
    ): UpdateDownloadResult = withContext(ioDispatcher) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val staged = File(dir, "nexus-update-$token.tmp")
        val target = File(dir, "nexus-update-$token.apk")
        try {
            if (!UpdateChecker.isTrustedReleaseUrl(asset.browserDownloadUrl)) {
                return@withContext UpdateDownloadResult.Failure(AppStrings.get("settings_update_verify_failed", lang))
            }
            val mixedPort = SettingsManager(context).mixedPort
            val vpnRunning = MihomoVpnService.vpnState.value.status == VpnState.Status.RUNNING
            val expectedHash = resolveExpectedHash(sumsAsset, asset.name, mixedPort, vpnRunning)
            if (isExpectedHashMissingWhenRequired(sumsAsset != null, expectedHash)) {
                return@withContext UpdateDownloadResult.Failure(
                    AppStrings.get("settings_update_verify_failed", lang)
                )
            }

            findValidCachedApk(dir, expectedHash)?.let { cached ->
                return@withContext UpdateDownloadResult.Success(cached, verified = true)
            }

            val response = openSuccessfulApkResponse(asset.browserDownloadUrl, mixedPort, vpnRunning)
            response.use { resp ->
                copyApkBody(
                    body = resp.body,
                    target = staged,
                    tooLargeMessage = AppStrings.get("update_apk_too_large", lang),
                    checkActive = { coroutineContext.let { ensureActive() } },
                    onProgress = onProgress
                )
            }
            val verifiedResult = verifyDownloadedApk(staged, expectedHash, lang)
            if (verifiedResult !is UpdateDownloadResult.Success) {
                deleteFileQuietly(staged)
                return@withContext verifiedResult
            }
            ProfileStore.moveReplacingFile(staged, target)
            if (activeToken.get() == token) {
                pruneOtherUpdateFiles(dir, keepName = target.name)
            }
            UpdateDownloadResult.Success(target, verified = verifiedResult.verified)
        } catch (e: CancellationException) {
            deleteFileQuietly(staged)
            deleteFileQuietly(target)
            throw e
        } catch (_: Exception) {
            deleteFileQuietly(staged)
            deleteFileQuietly(target)
            UpdateDownloadResult.Failure(AppStrings.get("download_failed_short", lang))
        }
    }

    private fun resolveExpectedHash(
        sumsAsset: UpdateChecker.ReleaseAsset?,
        assetName: String,
        mixedPort: Int,
        vpnRunning: Boolean
    ): String? = sumsAsset?.let { sums ->
        fetchTextAsset(sums, mixedPort, vpnRunning)?.let { text ->
            UpdateVerifier.parseSha256Sums(text)[assetName]
        }
    }

    private fun findValidCachedApk(dir: File, expectedHash: String?): File? {
        if (expectedHash == null) return null
        val candidates = dir.listFiles { entry -> entry.isFile && entry.name.endsWith(".apk") } ?: return null
        return candidates.firstOrNull { candidate -> isCachedApkValid(candidate, expectedHash) }
    }

    private fun isCachedApkValid(target: File, expectedHash: String?): Boolean {
        if (expectedHash == null || !target.isFile) return false
        val cachedHash = UpdateVerifier.sha256HexOfFile(target) ?: return false
        return UpdateVerifier.verifySha256(cachedHash, expectedHash)
    }

    private fun deleteFileQuietly(file: File) {
        runCatching { if (file.exists()) file.delete() }
    }

    private fun pruneOtherUpdateFiles(dir: File, keepName: String) {
        runCatching {
            dir.listFiles()?.forEach { entry ->
                if (entry.name != keepName) {
                    entry.delete()
                }
            }
        }
    }

    private fun openSuccessfulApkResponse(
        url: String,
        mixedPort: Int,
        vpnRunning: Boolean
    ): okhttp3.Response {
        val request = Request.Builder().url(url).build()
        var lastError: Throwable? = null
        for (client in downloadCandidateClients(mixedPort, vpnRunning)) {
            val attempt = runCatching { client.newCall(request).execute() }
            val resp = attempt.getOrNull()
            if (resp != null && resp.isSuccessful) {
                return resp
            }
            resp?.close()
            lastError = attempt.exceptionOrNull()
        }
        if (lastError != null) throw lastError else error("Download failed")
    }

    private fun copyApkBody(
        body: okhttp3.ResponseBody,
        target: File,
        tooLargeMessage: String,
        checkActive: () -> Unit,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit
    ) {
        val declaredLength = body.contentLength()
        if (declaredLength > MAX_UPDATE_APK_BYTES) {
            error(tooLargeMessage)
        }
        body.byteStream().use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(UPDATE_COPY_BUFFER_BYTES)
                var total = 0L
                var lastReported = 0L
                while (true) {
                    checkActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_UPDATE_APK_BYTES) {
                        error(tooLargeMessage)
                    }
                    output.write(buffer, 0, read)
                    if (total - lastReported >= UPDATE_PROGRESS_CHUNK_BYTES) {
                        lastReported = total
                        onProgress(total, declaredLength)
                    }
                }
                onProgress(total, declaredLength)
            }
        }
    }

    private fun verifyDownloadedApk(
        target: File,
        expectedHash: String?,
        lang: String
    ): UpdateDownloadResult {
        if (expectedHash == null) {
            return UpdateDownloadResult.Success(target, verified = false)
        }
        val actual = UpdateVerifier.sha256HexOfFile(target)
        if (actual == null || !UpdateVerifier.verifySha256(actual, expectedHash)) {
            return UpdateDownloadResult.Failure(AppStrings.get("settings_update_verify_failed", lang))
        }
        return UpdateDownloadResult.Success(target, verified = true)
    }

    private fun preInstallCheck(context: Context, apk: File, lang: String): String? {
        val pm = context.packageManager
        val useSigningInfo = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val flags = if (useSigningInfo) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        }
        val archiveInfo = runCatching {
            getArchivePackageInfoCompat(pm, apk.absolutePath, flags)
        }.getOrNull()
        if (archiveInfo == null) {
            runCatching { apk.delete() }
            return AppStrings.get("settings_update_verify_failed", lang)
        }
        if (archiveInfo.packageName != context.packageName) {
            runCatching { apk.delete() }
            return AppStrings.get("settings_update_signature_mismatch", lang)
        }
        val installedCode = UpdateChecker.installedVersionCode(context)
        val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION") archiveInfo.versionCode.toLong()
        }
        if (installedCode >= 0 && archiveCode < installedCode) {
            runCatching { apk.delete() }
            return AppStrings.get("settings_update_older_version", lang)
        }
        val signaturesMatch = runCatching {
            if (useSigningInfo) {
                val installedSigningInfo = getInstalledPackageInfoCompat(
                    pm = pm,
                    packageName = context.packageName,
                    flags = PackageManager.GET_SIGNING_CERTIFICATES
                ).signingInfo
                val incomingSigningInfo = archiveInfo.signingInfo
                val installedCerts = installedSigningInfo?.apkContentsSigners?.map { sig -> sig.toByteArray() }
                    ?: emptyList()
                val incomingCerts = incomingSigningInfo?.apkContentsSigners?.map { sig -> sig.toByteArray() }
                    ?: emptyList()
                val incomingHistory = incomingSigningInfo?.signingCertificateHistory?.map { sig -> sig.toByteArray() }
                    ?: emptyList()
                UpdateVerifier.signingLineageMatches(
                    installedSigners = installedCerts,
                    incomingSigners = incomingCerts,
                    incomingHistory = incomingHistory,
                    installedHasMultipleSigners = installedSigningInfo?.hasMultipleSigners() == true,
                    incomingHasMultipleSigners = incomingSigningInfo?.hasMultipleSigners() == true
                )
            } else {
                @Suppress("DEPRECATION")
                val installedCerts = getInstalledPackageInfoCompat(
                    pm = pm,
                    packageName = context.packageName,
                    flags = PackageManager.GET_SIGNATURES
                ).signatures?.map { sig -> sig.toByteArray() } ?: emptyList()
                @Suppress("DEPRECATION")
                val incomingCerts = archiveInfo.signatures?.map { sig -> sig.toByteArray() } ?: emptyList()
                UpdateVerifier.signaturesMatch(installedCerts, incomingCerts)
            }
        }.getOrDefault(false)
        if (!signaturesMatch) {
            runCatching { apk.delete() }
            return AppStrings.get("settings_update_signature_mismatch", lang)
        }
        return null
    }
}
