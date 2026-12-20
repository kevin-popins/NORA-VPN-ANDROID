package com.privatevpn.app

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner
import com.privatevpn.app.core.log.FieldLog
import java.io.File

/** Keep instrumented traffic and synthetic failures out of the user's export. */
class JournalTestRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        super.newApplication(JournalTestApplication::class.java.classLoader,
            JournalTestApplication::class.java.name, context)
}

class JournalTestApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        FieldLog.initialize(this, File(cacheDir, "instrumentation"))
    }
}
