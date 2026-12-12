package com.crafttalk.chat.data.api.socket

import io.socket.client.Manager
import io.socket.client.Socket
import org.json.JSONObject

internal class ScriptedAuthSocket(
    namespace: String,
    private val onOutgoingEvent: (String, List<Any?>) -> Unit = { event, _ ->
        error("Unexpected socket event $event")
    },
    private val onLogin: ScriptedAuthSocket.() -> Unit = {}
) : Socket(Manager(), "/$namespace", null) {
    data class Login(val uuid: String, val token: String, val fromClient: Boolean)

    private val pendingLogins = ArrayDeque<Login>()
    private val emittedEvents = mutableListOf<String>()
    val sentEvents: List<String> get() = emittedEvents
    private var online = false
    var connectCalls = 0
        private set
    var disconnectCalls = 0
        private set

    override fun connected() = online

    override fun connect(): Socket {
        connectCalls++
        online = true
        deliver(Socket.EVENT_CONNECT)
        return this
    }

    override fun disconnect(): Socket {
        disconnectCalls++
        online = false
        deliver(Socket.EVENT_DISCONNECT, "transport close")
        return this
    }

    override fun emit(event: String, vararg args: Any?): Socket {
        emittedEvents.add(event)
        if (event == "me") {
            val payload = args[0] as JSONObject
            pendingLogins.addLast(Login(payload.getString("uuid"), payload.getString("token"), args[1] as Boolean))
            onLogin()
        } else {
            onOutgoingEvent(event, args.toList())
        }
        return this
    }

    fun deliver(event: String, vararg args: Any?) {
        val handlers = listeners(event)
        check(handlers.isNotEmpty()) { "No listener for $event" }
        handlers.forEach { it.call(*args) }
    }

    fun takeLogin(): Login? = pendingLogins.removeFirstOrNull()
}
