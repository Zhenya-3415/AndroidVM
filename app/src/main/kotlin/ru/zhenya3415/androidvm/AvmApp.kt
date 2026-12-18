// Author: @Zhenya3415 (TG)
package ru.zhenya3415.androidvm

import android.app.Application

// Ядро поднимается до первого Activity: настройки (язык, тема) нужны уже в attachBaseContext
class AvmApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Core.init(this)
    }
}
