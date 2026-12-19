package dev.novacamera.probe

import android.app.Application
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import java.util.concurrent.Executors

class ProbeState(app: Application) : AndroidViewModel(app) {
    internal val aliases = CameraAliases()
    internal val inventory = MutableLiveData<Inventory>()
    internal val runs = mutableListOf<Run>()
    internal var lastPhoto: Uri? = null
    internal var front = false
    internal var asked = false
    internal var inReport = false
    internal var pendingSave: String? = null
    internal var selectedAlias: String? = null
    internal var scanning = false
        private set
    private val worker = Executors.newSingleThreadExecutor()

    internal fun scan() {
        if (scanning) return
        scanning = true
        worker.execute {
            val result = attempt { CameraProbe(getApplication(), aliases).scan() }
                ?: Inventory(Build.VERSION.SDK_INT, null, null, null, emptyList(), "SCAN_FAILED")
            inventory.postValue(result)
        }
    }

    internal fun scanFinished() { scanning = false }

    internal fun record(run: Run) {
        runs.add(run)
        if (runs.size > 128) runs.removeAt(0)
    }

    override fun onCleared() { worker.shutdownNow() }
}
