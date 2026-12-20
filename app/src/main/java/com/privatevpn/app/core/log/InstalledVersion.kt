package com.privatevpn.app.core.log

import android.content.Context
import androidx.core.content.pm.PackageInfoCompat

/** Use the installed package as the single source for the screen and diagnostic ZIP. */
internal data class InstalledVersion(val name: String, val code: Long) {
    companion object {
        @Suppress("DEPRECATION")
        fun read(context: Context): InstalledVersion {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = PackageInfoCompat.getLongVersionCode(info)
            return InstalledVersion(info.versionName?.takeIf { it.isNotBlank() } ?: code.toString(), code)
        }
    }
}
