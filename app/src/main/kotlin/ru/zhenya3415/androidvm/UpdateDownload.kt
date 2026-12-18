package ru.zhenya3415.androidvm

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// Загрузка обновления на уровне процесса: переживает пересоздание Activity. Один поток, поэтому
// отменённая и новая загрузка никогда не пишут в latest_apk.apk.part одновременно. Методы — из главного потока
object UpdateDownload {

    class Job(val info: UpdateInfo) {
        val cancel = AtomicBoolean(false)
        var percent = 0
        var owner: Any? = null  // окно, которое сейчас показывает прогресс
        var onProgress: (Int) -> Unit = {}
        var onFinish: (Exception?) -> Unit = {}
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile var current: Job? = null
        private set

    fun start(context: Context, info: UpdateInfo): Job {
        current?.let { if (it.info.tag == info.tag) return it else cancel() }
        val job = Job(info)
        current = job
        val app = context.applicationContext
        executor.execute {
            var error: Exception? = null
            try {
                if (job.cancel.get()) return@execute
                UpdateInstaller.download(app, info, job.cancel) { percent ->
                    main.post {
                        job.percent = percent
                        job.onProgress(percent)
                    }
                }
            } catch (e: Exception) {
                error = e
            }
            main.post {
                if (current !== job) return@post
                current = null
                error?.let { Core.log(Core.ERROR, "update", "update download failed: $it") }
                job.onFinish(error)
            }
        }
        return job
    }

    fun cancel() {
        current?.cancel?.set(true)
        current = null
    }
}
