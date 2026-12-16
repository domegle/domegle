package net.domegle.android

import android.app.Application
import computer.iroh.IrohAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.domegle.android.core.Config
import net.domegle.android.core.DomegleCore

/** Process-wide owner for the node, shared by the UI and optional bootnode service. */
class DomegleApplication : Application() {
    lateinit var nodeRuntime: NodeRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        runCatching { IrohAndroid.installAndroidContext(this) }
        nodeRuntime = NodeRuntime(Config(this))
    }
}

class NodeRuntime(val config: Config) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val core = DomegleCore(config, scope)

    private val _bootnodeEnabled = MutableStateFlow(config.bootnodeEnabled)
    val bootnodeEnabled: StateFlow<Boolean> = _bootnodeEnabled.asStateFlow()
    private val startLock = Mutex()
    @Volatile private var started = false
    @Volatile private var uiActive = false

    fun startNode() {
        scope.launch {
            startLock.withLock {
                if (!started) {
                    core.setBootnodeMode(_bootnodeEnabled.value && !uiActive)
                    runCatching { core.start() }
                        .onSuccess { started = true }
                        .onFailure { android.util.Log.e("NodeRuntime", "Node startup failed", it) }
                }
                syncBootnodeMode()
            }
        }
    }

    fun setBootnodeEnabled(enabled: Boolean) {
        config.bootnodeEnabled = enabled
        _bootnodeEnabled.value = enabled
        syncBootnodeMode()
    }

    fun setUiActive(active: Boolean) {
        uiActive = active
        syncBootnodeMode()
    }

    private fun syncBootnodeMode() {
        if (started) core.setBootnodeMode(_bootnodeEnabled.value && !uiActive)
    }
}
