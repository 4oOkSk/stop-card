package io.github.user4ooksk.stopcard

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import io.github.user4ooksk.stopcard.policy.AppKey
import java.security.MessageDigest

private const val HEX = "0123456789abcdef"

internal fun sha256Hex(bytes: ByteArray, digest: MessageDigest = MessageDigest.getInstance("SHA-256")): String {
    val hash = digest.digest(bytes)
    val result = CharArray(hash.size * 2)
    for (index in hash.indices) {
        val value = hash[index].toInt() and 255
        result[index * 2] = HEX[value ushr 4]
        result[index * 2 + 1] = HEX[value and 15]
    }
    return result.concatToString()
}

class PackageIdentities(private val context: Context) {
    @Suppress("DEPRECATION")
    fun currentIdentity(pkg: String): AppKey? = try {
        identity(context.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES))
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    fun identity(pkg: PackageInfo, digest: MessageDigest = MessageDigest.getInstance("SHA-256")): AppKey? {
        val app = pkg.applicationInfo ?: return null
        if (app.uid !in 0 until 100_000) return null
        val signatures = pkg.signingInfo?.apkContentsSigners?.takeIf { it.isNotEmpty() } ?: return null
        val signer = signatures.map { sha256Hex(it.toByteArray(), digest) }.sorted().joinToString(":")
        return AppKey(0, pkg.packageName, app.uid, pkg.firstInstallTime, signer)
    }
}
