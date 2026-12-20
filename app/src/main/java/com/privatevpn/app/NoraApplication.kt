package com.privatevpn.app

import android.app.Application
import android.os.Build
import com.privatevpn.app.core.log.FieldLog
import java.io.File

class NoraApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // The isolated native engine can be killed deliberately. It never writes shared files.
        val process = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else runCatching {
            File("/proc/self/cmdline").readText().substringBefore('\u0000')
        }.getOrNull()
        if (process == packageName) runCatching { FieldLog.initialize(this) }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        FieldLog.event("memory_pressure", "level" to level)
    }
}
