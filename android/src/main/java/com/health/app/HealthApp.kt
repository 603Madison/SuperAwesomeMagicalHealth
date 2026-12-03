package com.health.app

import android.app.Application
import androidx.work.Configuration

/** The app; open so a test can start it as a phone does with something of its own first (StartupTest). */
open class HealthApp : Application(), Configuration.Provider {
    lateinit var container: Container
        private set

    override fun onCreate() {
        super.onCreate()
        container = Container(this)
        container.start()
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setMinimumLoggingLevel(android.util.Log.INFO).build()
}

val android.content.Context.container: Container get() = (applicationContext as HealthApp).container
