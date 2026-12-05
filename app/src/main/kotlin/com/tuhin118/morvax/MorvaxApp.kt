package com.tuhin118.morvax

import android.app.Application
import com.tuhin118.morvax.di.AppContainer

class MorvaxApp : Application() {

    lateinit var appContainer: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        appContainer = AppContainer(applicationContext)
    }
}