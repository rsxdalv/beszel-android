package dev.beszel.agent.runtime

import dev.beszel.core.AgentStatus
import java.util.concurrent.CopyOnWriteArraySet

/** What the UI can learn about this process right now (everything else is persisted in [RunStateStore]). */
data class LiveState(
    /** The ALWAYS_ON service is alive in this process. */
    val serviceRunning: Boolean = false,
    /** Latest core status of the service's agent. */
    val agent: AgentStatus? = null,
    /** True when the service runs but the user denied notifications (the service still works, only invisible in the shade). */
    val notificationsBlocked: Boolean = false,
    /** A SLEEPY window is executing in this process. */
    val windowRunning: Boolean = false,
    /** Counts finished windows in this process; bumping it makes the UI re-read the persisted result. */
    val windowsFinished: Int = 0,
)

/** In-process observable holder: the service/worker publish, the activity listens. Listeners run on the publishing thread. */
class StatusBus {
    @Volatile
    var state: LiveState = LiveState()
        private set
    private val listeners = CopyOnWriteArraySet<(LiveState) -> Unit>()

    fun update(f: LiveState.() -> LiveState) {
        val s = synchronized(this) { state.f().also { state = it } }
        listeners.forEach { try { it(s) } catch (_: Exception) { } }
    }

    fun addListener(l: (LiveState) -> Unit) { listeners.add(l) }
    fun removeListener(l: (LiveState) -> Unit) { listeners.remove(l) }
}
