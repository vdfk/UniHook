package com.vdfk.unihook

import android.app.Application
import com.vdfk.unihook.data.RootActions
import com.vdfk.unihook.data.UniHookRepository

class UniHookApplication : Application() {
    val repository by lazy { UniHookRepository(this) }
    val rootActions by lazy { RootActions(this, repository) }

    override fun onCreate() {
        super.onCreate()
        repository.connect()
    }
}
