package dev.beszel.agent

import android.app.Application
import android.content.Context
import dev.beszel.agent.runtime.AppGraph

class BeszelApp : Application() {
    lateinit var graph: AppGraph

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
    }
}

/** The process-wide [AppGraph] for any Context (service, receiver, worker, activity). */
val Context.graph: AppGraph get() = (applicationContext as BeszelApp).graph
