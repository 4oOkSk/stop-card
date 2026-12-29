package io.github.user4ooksk.stopcard.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import io.github.user4ooksk.stopcard.model.InstalledApp
import io.github.user4ooksk.stopcard.PackageIdentities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Cached list of installed apps for the current user, reloaded when packages change. */
class InstalledApps(private val context: Context, private val identities: PackageIdentities) {
    private val pm = context.packageManager
    private val mutex = Mutex()
    private val dirty = mutableSetOf<String>()
    private val _apps = MutableStateFlow<Map<String, InstalledApp>?>(null)

    /** Null until the first load finishes. */
    val apps: StateFlow<Map<String, InstalledApp>?> = _apps.asStateFlow()

    fun markChanged(packageName: String) {
        synchronized(dirty) { dirty.add(packageName) }
    }

    suspend fun refresh(): Map<String, InstalledApp> = mutex.withLock {
        val changed = synchronized(dirty) { dirty.toSet().also { dirty.clear() } }
        val previous = _apps.value
        try {
            val updated = withContext(Dispatchers.IO) {
                if (previous == null) load()
                else if (changed.isEmpty()) previous
                else previous.toMutableMap().apply {
                    for (name in changed) {
                        val app = packageInfo(name)?.toModel()
                        if (app == null) remove(name) else put(name, app)
                    }
                }
            }
            // StateFlow retains the previous instance for equal inventories.
            if (updated !== previous) _apps.value = updated
            checkNotNull(_apps.value)
        } catch (e: Exception) {
            synchronized(dirty) { dirty.addAll(changed) }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun load(): Map<String, InstalledApp> = pm.getInstalledPackages(PackageManager.GET_SIGNING_CERTIFICATES)
        .mapNotNull { it.toModel() }.associateBy { it.packageName }

    private fun PackageInfo.toModel(): InstalledApp? {
        val info = applicationInfo ?: return null
        return InstalledApp(
            packageName = packageName,
            label = info.loadLabel(pm).toString().ifBlank { packageName },
            isSystem = info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            identity = identities.identity(this),
            versionName = versionName,
        )
    }

    @Suppress("DEPRECATION")
    private fun packageInfo(packageName: String, flags: Int = PackageManager.GET_SIGNING_CERTIFICATES): PackageInfo? =
        try { pm.getPackageInfo(packageName, flags) } catch (_: PackageManager.NameNotFoundException) { null }

    internal fun isInstalled(packageName: String): Boolean = packageInfo(packageName, 0) != null

    fun launchIntent(packageName: String): Intent? = pm.getLaunchIntentForPackage(packageName)

    val userId: Int get() = context.applicationInfo.uid / PER_USER_RANGE

    private companion object {
        const val PER_USER_RANGE = 100_000
    }
}
