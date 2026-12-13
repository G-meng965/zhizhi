package com.zhizhi.reader.data

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.zhizhi.reader.BuildConfig
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

data class VerifiedApkUpdate(
    val stagedApkFile: File,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val currentVersionName: String,
    val currentVersionCode: Long,
    val isSameVersion: Boolean
)

/**
 * Verifies local-LAN pushed self-update APKs before staging them into immutable FileProvider paths:
 * 1. Enforces strict file size cap and ZIP local-file magic bytes (PK\x03\x04).
 * 2. Requires exact packageName equality with the running app (com.zhizhi.reader).
 * 3. Passes BOTH GET_SIGNING_CERTIFICATES and GET_SIGNATURES on API 28+ for OEM/AOSP archive compatibility,
 *    and requires exact SHA-256 signing certificate set equality with the currently installed app
 *    (plus pinned long-term release cert check on release builds).
 * 4. Rejects version downgrades and writes each verified candidate to an immutable unique path so
 *    concurrent uploads can never overwrite or delete an APK handed to the system installer.
 */
object ApkUpdateVerifier {

    const val MAX_APK_BYTES: Long = 60L * 1024L * 1024L
    const val PINNED_RELEASE_CERT_SHA256: String =
        "b15382b5a5df4cd018843c0d944769df4ceab8fee0c8bd23ac228e4e824fde74"

    private val stageLock = Any()

    fun hasZipMagicHeader(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        return runCatching {
            FileInputStream(file).use { ins ->
                val hdr = ByteArray(4)
                val n = ins.read(hdr)
                n == 4 &&
                    hdr[0] == 0x50.toByte() &&
                    hdr[1] == 0x4B.toByte() &&
                    hdr[2] == 0x03.toByte() &&
                    hdr[3] == 0x04.toByte()
            }
        }.getOrDefault(false)
    }

    /**
     * Pure metadata verification logic (unit-testable on JVM without Android framework mocks).
     */
    fun verifyApkMetadata(
        expectedPackageName: String,
        currentVersionCode: Long,
        installedCertSha256s: Set<String>,
        apkPackageName: String?,
        apkVersionCode: Long,
        apkCertSha256s: Set<String>,
        enforcePinnedReleaseCert: Boolean
    ) {
        require(!apkPackageName.isNullOrBlank()) { "无法解析安装包元数据，请确认是有效的知枝 APK" }
        require(apkPackageName == expectedPackageName) {
            "包名不匹配（收到 $apkPackageName，需要 $expectedPackageName），已拒绝安装"
        }
        require(installedCertSha256s.isNotEmpty()) { "无法读取当前应用签名证书" }
        require(apkCertSha256s.isNotEmpty()) { "安装包缺少有效数字签名，已拒绝安装" }
        require(apkCertSha256s == installedCertSha256s) {
            "安装包签名证书与当前应用不一致，无法无痛覆盖更新（已拒绝）"
        }
        if (enforcePinnedReleaseCert) {
            require(apkCertSha256s == setOf(PINNED_RELEASE_CERT_SHA256)) {
                "安装包签名未通过知枝正式证书指纹校验，已拒绝安装"
            }
        }
        require(apkVersionCode >= currentVersionCode) {
            "拒绝降级安装：安装包版本码 ($apkVersionCode) 低于当前版本 ($currentVersionCode)"
        }
    }

    fun verifyAndStageApk(context: Context, tempApkFile: File): VerifiedApkUpdate {
        require(tempApkFile.isFile) { "安装包临时文件不存在" }
        val len = tempApkFile.length()
        require(len in 1024L..MAX_APK_BYTES) { "安装包体积异常或超过 60 MB 上限" }
        require(hasZipMagicHeader(tempApkFile)) { "文件不是有效的 APK 压缩包（头校验失败）" }

        val pm = context.packageManager
        val installedInfo = loadInstalledPackageInfo(pm, context.packageName)
            ?: throw IllegalStateException("无法获取当前应用安装信息")
        val archiveInfo = loadArchivePackageInfo(pm, tempApkFile.absolutePath)
            ?: throw IllegalArgumentException("无法解析该 APK 文件，可能已损坏或未签名")

        val installedCerts = extractCertSha256Set(installedInfo)
        val apkCerts = extractCertSha256Set(archiveInfo)
        val currentCode = packageVersionCode(installedInfo)
        val apkCode = packageVersionCode(archiveInfo)

        verifyApkMetadata(
            expectedPackageName = context.packageName,
            currentVersionCode = currentCode,
            installedCertSha256s = installedCerts,
            apkPackageName = archiveInfo.packageName,
            apkVersionCode = apkCode,
            apkCertSha256s = apkCerts,
            enforcePinnedReleaseCert = !BuildConfig.DEBUG
        )

        val finalApk = synchronized(stageLock) {
            val updatesDir = File(context.cacheDir, "apk-updates").apply { mkdirs() }
            val uniqueId = UUID.randomUUID().toString().replace("-", "").take(12)
            val tmpCopy = File(updatesDir, "zhizhi-update-$uniqueId.tmp")
            val destApk = File(updatesDir, "zhizhi-update-v$apkCode-$uniqueId.apk")
            try {
                FileInputStream(tempApkFile).use { ins ->
                    FileOutputStream(tmpCopy).use { out ->
                        val buf = ByteArray(32 * 1024)
                        var copied = 0L
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            copied += n
                            require(copied <= MAX_APK_BYTES) { "安装包超过 60 MB 上限" }
                            out.write(buf, 0, n)
                        }
                        out.flush()
                    }
                }
                check(tmpCopy.renameTo(destApk)) { "无法落盘已校验的安装包" }
                destApk
            } finally {
                if (tmpCopy.exists()) runCatching { tmpCopy.delete() }
            }
        }

        return VerifiedApkUpdate(
            stagedApkFile = finalApk,
            packageName = archiveInfo.packageName,
            versionName = archiveInfo.versionName?.ifBlank { apkCode.toString() } ?: apkCode.toString(),
            versionCode = apkCode,
            currentVersionName = installedInfo.versionName ?: BuildConfig.VERSION_NAME,
            currentVersionCode = currentCode,
            isSameVersion = apkCode == currentCode
        )
    }

    private fun packageVersionCode(info: PackageInfo): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    @Suppress("DEPRECATION")
    private fun loadInstalledPackageInfo(pm: PackageManager, pkg: String): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val flags = PackageManager.GET_SIGNING_CERTIFICATES.toLong() or PackageManager.GET_SIGNATURES.toLong()
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags))
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES)
        } else {
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
        }
    }.getOrNull()

    /**
     * Passes BOTH GET_SIGNING_CERTIFICATES and GET_SIGNATURES on API 28+ because AOSP Android 9/10
     * and some Android 13 ROMs (including MIUI 13) only populate archive certs when GET_SIGNATURES is set.
     */
    @Suppress("DEPRECATION")
    private fun loadArchivePackageInfo(pm: PackageManager, apkPath: String): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val flags = PackageManager.GET_SIGNING_CERTIFICATES.toLong() or PackageManager.GET_SIGNATURES.toLong()
            pm.getPackageArchiveInfo(apkPath, PackageManager.PackageInfoFlags.of(flags))
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES)
        } else {
            pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNATURES)
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun extractCertSha256Set(info: PackageInfo): Set<String> {
        val rawSigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = info.signingInfo
            val fromSigningInfo = when {
                si == null -> null
                si.hasMultipleSigners() -> si.apkContentsSigners?.takeIf { it.isNotEmpty() }
                else -> si.apkContentsSigners?.takeIf { it.isNotEmpty() }
                    ?: si.signingCertificateHistory?.takeIf { it.isNotEmpty() }?.let { arrayOf(it.last()) }
            }
            fromSigningInfo ?: info.signatures?.takeIf { it.isNotEmpty() }
        } else {
            info.signatures?.takeIf { it.isNotEmpty() }
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        val out = LinkedHashSet<String>()
        for (sig in rawSigs) {
            val digest = md.digest(sig.toByteArray())
            out.add(digest.joinToString("") { "%02x".format(it) })
            md.reset()
        }
        return out
    }
}
