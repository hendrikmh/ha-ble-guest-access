package dev.bleguestaccess.app

import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import java.security.GeneralSecurityException
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How far the connection to the house has come. */
enum class ConnectionStage(@StringRes val title: Int) {
    SEARCHING(R.string.stage_searching),
    PROXY_FOUND(R.string.stage_proxy_found),
    NEGOTIATING(R.string.stage_negotiating),
    CONNECTED(R.string.stage_connected),
}

sealed interface Status {
    data object NoInvitation : Status
    data class Unavailable(val problem: BluetoothProblem) : Status
    data object Searching : Status
    data object Connected : Status

    /** The connection ended. The last known states stay visible. */
    data object Resting : Status

    /** Connecting again after a rest, with the last known states. */
    data object Reconnecting : Status

    /** The house ended the session. The user can try again. */
    data class Stopped(@StringRes val reason: Int) : Status

    /** The key is no longer valid. Only a new QR code helps. */
    data class AccessLost(@StringRes val reason: Int) : Status

    /** The functions are visible, though maybe not up to date. */
    val showsFunctions get() = this == Connected || this == Resting || this == Reconnecting
}

/**
 * The state of the app: who we are, whether the house accepts us, and what we
 * may control. Use it only on the main thread. [clock] counts milliseconds.
 */
class HouseConnection(
    private val link: HouseLink,
    private val receiver: StatusListener,
    private val store: CredentialStore,
    private val scope: CoroutineScope,
    private val deviceName: String,
    private val clock: () -> Long,
) : HouseLink.Listener {
    /** A command that the user gave while there was no connection. */
    private class WaitingCommand(
        val function: HouseFunction, val action: String, val value: CommandValue?,
        val touched: Long,
    )

    private class PendingCommand(val function: String, val touched: Long)

    private sealed interface Session {
        class Handshake(val handshake: Noise.Handshake) : Session
        class Secure(val sending: Noise.Cipher, val receiving: Noise.Cipher) : Session
    }

    private var credentials = store.load()

    private val statusState = mutableStateOf(
        if (credentials == null) Status.NoInvitation else Status.Searching)
    var status: Status
        get() = statusState.value
        private set(value) {
            statusState.value = value
            listenIfResting()
        }

    /** Useful while the status is searching. */
    var stage by mutableStateOf(ConnectionStage.SEARCHING)
        private set
    var clientName by mutableStateOf<String?>(null)
        private set
    var expires by mutableStateOf<Instant?>(null)
        private set
    var functions by mutableStateOf(emptyList<HouseFunction>())
        private set

    /** How well the house hears this device in dBm, null if unknown. */
    var signal by mutableStateOf<Int?>(null)
        private set

    /** Functions whose state is up to date without a connection. */
    var live by mutableStateOf(emptySet<String>())
        private set

    /** Functions with a command that has not been answered yet. */
    var busy by mutableStateOf(emptySet<String>())
        private set

    @get:StringRes
    var errorMessage by mutableStateOf<Int?>(null)
        private set

    /** Reads the broadcasts after this connection, if the house sends any. */
    private var reader by mutableStateOf<StatusReader?>(null)

    /** Set while the user tries the app without a house. */
    private var demo by mutableStateOf<DemoHouse?>(null)

    val isDemo get() = demo != null

    /** The house sends the states also without a connection. */
    val hasBroadcasts get() = reader != null

    /**
     * By central. Anyone can connect, but only the house can finish the
     * handshake.
     */
    private val sessions = mutableMapOf<String, Session>()

    /** The session in which the house has proved its identity. */
    private var active: String? = null
    private val pending = mutableMapOf<Int, PendingCommand>()
    private var nextCommandId = 1
    private var waiting: WaitingCommand? = null
    private var demoStart: Job? = null
    private var reconnectLimit: Job? = null
    private var liveLimit: Job? = null
    private var wasSuspended = false

    init {
        link.listener = this
    }

    /** Connects if possible: when the app opens or the user tries again. */
    fun resume() {
        if (credentials == null) return
        log("resume: ${status.javaClass.simpleName}, was suspended $wasSuspended")
        if (wasSuspended) {
            wasSuspended = false
            link.reset()
        }
        if (status.showsFunctions || status is Status.AccessLost) return
        status = Status.Searching
        link.open()
    }

    /**
     * Connects again while the last known states stay visible. During a
     * connection, this ends it first.
     */
    fun reconnect() {
        if (status == Status.Connected && !isDemo) {
            sayGoodbye()
            // After our goodbye, the house does not broadcast.
            reader = null
            rest()
        }
        if (status != Status.Resting) return
        log("reconnect")
        status = Status.Reconnecting
        reconnectLimit = scope.launch {
            delay(RECONNECT_TIMEOUT)
            if (status != Status.Reconnecting) return@launch
            sayGoodbye()
            rest()
            errorMessage = R.string.error_house_not_found
        }
        link.open()
    }

    /** Ends the connection but keeps the functions on the screen. */
    private fun rest() {
        link.close()
        sessions.clear()
        val last = Triple(functions, live, reader)
        clearHouse()
        functions = last.first
        live = last.second
        reader = last.third
        status = Status.Resting
    }

    /** Only listens while the list rests; a broadcast never starts a connection. */
    fun listenIfResting() {
        if (status == Status.Resting && reader != null) {
            receiver.start(::receive)
        } else {
            receiver.stop()
        }
    }

    private fun receive(packet: ByteArray) {
        if (status != Status.Resting) return
        val readings = reader?.read(packet) ?: return
        val live = mutableSetOf<String>()
        functions = functions.map { function ->
            val updated =
                if (function.hasState) readings[function.id]?.let(function::updated) else function
            if (updated != null) live += function.id
            updated ?: function
        }
        this.live = live
        liveLimit?.cancel()
        liveLimit = scope.launch {
            delay(LIVE_TIMEOUT)
            this@HouseConnection.live = emptySet()
        }
    }

    /** The app is no longer on the screen. */
    fun suspend() {
        log("suspend: ${status.javaClass.simpleName}")
        if (status == Status.NoInvitation || isDemo) return
        val showedFunctions = status.showsFunctions
        disconnect()
        wasSuspended = true
        if (showedFunctions) status = Status.Searching
    }

    fun accept(qrCode: String) {
        if (qrCode == DemoHouse.QR_CODE) return startDemo()
        val new = Credentials.fromQrCode(qrCode)
        if (new == null) {
            errorMessage = R.string.error_not_an_invitation
            return
        }
        try {
            store.save(new)
        } catch (_: IOException) {
            errorMessage = R.string.error_key_not_saved
            return
        } catch (_: GeneralSecurityException) {
            errorMessage = R.string.error_key_not_saved
            return
        }
        forgetHouse()
        credentials = new
        status = Status.Searching
        link.open()
    }

    /** Deletes the key from this device. */
    fun leaveHouse() {
        store.delete()
        forgetHouse()
        status = Status.NoInvitation
    }

    /** Shows a made-up house, with the same steps as a real connection. */
    fun startDemo() {
        if (credentials != null) {
            errorMessage = R.string.error_demo_with_access
            return
        }
        val demo = DemoHouse()
        this.demo = demo
        stage = ConnectionStage.SEARCHING
        status = Status.Searching
        demoStart = scope.launch {
            for (next in ConnectionStage.entries.drop(1)) {
                delay(DEMO_STAGE)
                stage = next
            }
            clientName = DemoHouse.CLIENT_NAME
            expires = demo.expires
            signal = DemoHouse.SIGNAL
            functions = demo.functions
            status = Status.Connected
        }
    }

    fun leaveDemo() {
        demoStart?.cancel()
        demo = null
        clientName = null
        expires = null
        clearHouse()
        status = Status.NoInvitation
    }

    fun dismissError() {
        errorMessage = null
    }

    fun send(action: String, function: HouseFunction, value: CommandValue? = null) {
        when {
            status == Status.Resting || status == Status.Reconnecting -> {
                // Only the last touch counts, so that nothing piles up.
                waiting = WaitingCommand(function, action, value, clock())
                busy = setOf(function.id)
                reconnect()
            }
            status != Status.Connected -> {}
            isDemo -> sendToDemo(action, function, value)
            else -> transmitCommand(action, function, value, clock())
        }
    }

    private fun transmitCommand(
        action: String, function: HouseFunction, value: CommandValue?, touched: Long,
    ) {
        val active = active ?: return
        val id = addPending(function, touched)
        transmit(PhoneMessage.command(id, function.id, action, value), active)
        scope.launch {
            delay(COMMAND_TIMEOUT)
            finish(id, "timeout")
        }
    }

    private fun sendToDemo(action: String, function: HouseFunction, value: CommandValue?) {
        val id = addPending(function, clock())
        scope.launch {
            delay(DEMO_ANSWER)
            // The user may have left the demo meanwhile.
            val demo = demo
            if (demo == null || id !in pending) return@launch
            demo.perform(action, function.id, value)
            functions = demo.functions
            finish(id, null)
        }
    }

    private fun addPending(function: HouseFunction, touched: Long): Int {
        val id = nextCommandId++
        pending[id] = PendingCommand(function.id, touched)
        busy += function.id
        return id
    }

    private fun sayGoodbye() {
        sessions.keys.toList().forEach { transmit(PhoneMessage.goodbye(), it) }
    }

    private fun disconnect() {
        sayGoodbye()
        link.close()
        endSessions()
    }

    private fun forgetHouse() {
        disconnect()
        credentials = null
        clientName = null
        expires = null
    }

    private fun endSessions() {
        sessions.clear()
        clearHouse()
    }

    /** Forgets what only a connected house can tell. */
    private fun clearHouse() {
        active = null
        stage = ConnectionStage.SEARCHING
        functions = emptyList()
        live = emptySet()
        reader = null
        signal = null
        pending.clear()
        busy = emptySet()
        waiting = null
        reconnectLimit?.cancel()
        liveLimit?.cancel()
    }

    private fun finish(id: Int, error: String?) {
        val command = pending.remove(id) ?: return
        log("touch to result: ${clock() - command.touched} ms")
        if (pending.values.none { it.function == command.function }) busy -= command.function
        errorMessage = when (error) {
            null -> return
            "not_allowed" -> R.string.error_not_allowed
            "invalid_value" -> R.string.error_invalid_value
            "unavailable" -> R.string.error_unavailable
            "timeout" -> R.string.error_timeout
            else -> R.string.error_failed
        }
    }

    private fun transmit(message: ByteArray, central: String) {
        val session = sessions[central] as? Session.Secure ?: return
        link.send(session.sending.encrypt(message), central)
    }

    private fun handle(message: HouseMessage, central: String) {
        if (central != active) return
        when (message) {
            is HouseMessage.Welcome -> welcome(message)
            is HouseMessage.Functions -> functions = message.functions
            is HouseMessage.Signal -> signal = message.rssi
            is HouseMessage.Broadcast -> reader = StatusReader(message.broadcast)
            is HouseMessage.Bye -> leave(message.reason)
            is HouseMessage.Result -> finish(message.id, message.error)
            HouseMessage.Unknown -> {}
        }
    }

    private fun welcome(message: HouseMessage.Welcome) {
        clientName = message.client
        expires = message.expires
        live = emptySet()
        reader = null
        status = Status.Connected
        stage = ConnectionStage.CONNECTED
        reconnectLimit?.cancel()
        credentials?.takeIf { it.invitation != null }?.withoutInvitation()?.let {
            credentials = it
            try {
                store.save(it)
            } catch (error: IOException) {
                Log.w(TAG, "could not forget the invitation", error)
            } catch (error: GeneralSecurityException) {
                Log.w(TAG, "could not forget the invitation", error)
            }
        }
        waiting?.let {
            waiting = null
            busy = emptySet()
            log("touch to welcome: ${clock() - it.touched} ms")
            transmitCommand(it.action, it.function, it.value, it.touched)
        }
    }

    private fun leave(reason: String) {
        if (reason == "idle" && status == Status.Connected) return rest()
        link.close()
        endSessions()
        status = when (reason) {
            "idle" -> Status.Stopped(R.string.stopped_idle)
            "expired" -> Status.Stopped(R.string.stopped_expired)
            "paused" -> Status.Stopped(R.string.stopped_paused)
            "unknown", "revoked" -> Status.AccessLost(R.string.lost_access)
            "invitation_invalid" -> Status.AccessLost(R.string.lost_invitation)
            else -> Status.Stopped(R.string.stopped_other)
        }
    }

    private fun drop(central: String) {
        link.drop(central)
        sessions.remove(central)
    }

    /**
     * Gives up on a connection that is not what it claims to be. Another
     * connection that works is not affected.
     */
    private fun fail(central: String) {
        if (active != null && active != central) return drop(central)
        // Probably a stranger; the house may still come before the time limit.
        if (active == null && status == Status.Reconnecting) return drop(central)
        link.close()
        endSessions()
        status = Status.Stopped(R.string.stopped_insecure)
    }

    override fun onReady() {
        if (!isDemo && status is Status.Unavailable) status = Status.Searching
    }

    override fun onProblem(problem: BluetoothProblem) {
        if (isDemo) return
        if (status == Status.Searching || status == Status.Connected ||
            status == Status.Reconnecting || status is Status.Unavailable
        ) {
            // A command must not run by surprise when Bluetooth is back.
            waiting = null
            busy = emptySet()
            reconnectLimit?.cancel()
            status = Status.Unavailable(problem)
        }
    }

    override fun onOpen(central: String) {
        if (active != null) {
            // The house is already connected, so this is someone else. Or it is
            // the house, because Android has changed the Bluetooth address: then
            // it would come back every few seconds.
            link.drop(central)
            link.stopAdvertising()
            return
        }
        val credentials = credentials ?: return drop(central)
        try {
            val handshake = Noise.Handshake(credentials.privateKey, credentials.houseKey)
            val message = handshake.start()
            sessions[central] = Session.Handshake(handshake)
            stage = ConnectionStage.PROXY_FOUND
            link.send(message, central)
        } catch (_: ProtocolException) {
            fail(central)
        }
    }

    override fun onMessage(message: ByteArray, central: String) {
        try {
            when (val session = sessions[central]) {
                null -> {}
                is Session.Handshake -> {
                    val hello = PhoneMessage.hello(deviceName, credentials?.invitation)
                    val result = session.handshake.finish(message, hello)
                    sessions[central] = Session.Secure(result.sending, result.receiving)
                    // The house has proved its identity, so all others can go.
                    stage = ConnectionStage.NEGOTIATING
                    active = central
                    (sessions.keys - central).forEach(::drop)
                    link.send(result.message, central)
                }
                is Session.Secure ->
                    handle(HouseMessage.decode(session.receiving.decrypt(message)), central)
            }
        } catch (_: ProtocolException) {
            fail(central)
        }
    }

    override fun onClose(central: String) {
        sessions.remove(central)
        if (active == null && sessions.isEmpty()) stage = ConnectionStage.SEARCHING
        if (central != active) return
        log("connection lost")
        if (status == Status.Connected) {
            // Not sent again, because the house may have done it already.
            val isUnanswered = pending.isNotEmpty()
            rest()
            if (isUnanswered) errorMessage = R.string.error_connection_lost
            return
        }
        // The connection broke before the house welcomed us; keep trying.
        active = null
        stage = ConnectionStage.SEARCHING
    }

    /** Only times and events, nothing about the user or the house. */
    private fun log(message: String) {
        Log.i(TAG, message)
    }

    private companion object {
        const val TAG = "GuestAccess"

        /** The house allows a device ten seconds. */
        val COMMAND_TIMEOUT = 12.seconds
        val RECONNECT_TIMEOUT = 15.seconds

        /** The house sends a new packet every 20 seconds, even without a change. */
        val LIVE_TIMEOUT = 45.seconds
        val DEMO_STAGE = 1.seconds
        val DEMO_ANSWER = 300.milliseconds
    }
}
