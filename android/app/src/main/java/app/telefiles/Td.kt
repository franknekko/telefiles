package app.telefiles

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.suspendCancellableCoroutine
import org.drinkless.tdlib.JsonClient
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

typealias J = JSONObject

fun J.s(k: String): String? = if (has(k) && !isNull(k)) opt(k) as? String else null
fun J.d(k: String): J? = optJSONObject(k)
fun J.a(k: String): List<J> {
    val arr = optJSONArray(k) ?: return emptyList()
    return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
}
/** TDLib sends int64 values as strings and smaller ones as numbers; accept both. */
fun J.i(k: String): Long = when (val v = opt(k)) {
    is Number -> v.toLong()
    is String -> v.toLongOrNull() ?: 0L
    else -> 0L
}
fun J.b(k: String): Boolean = optBoolean(k, false)
val J.type: String get() = optString("@type", "")

/** Builds a JSON request: values may be nested J, lists or primitives. */
fun req(vararg p: Pair<String, Any?>): J {
    val o = J()
    for ((k, v) in p) o.put(k, wrap(v))
    return o
}
private fun wrap(v: Any?): Any? = when (v) {
    is List<*> -> JSONArray().also { arr -> v.forEach { arr.put(wrap(it)) } }
    else -> v
}

/** Thin wrapper around TDLib's JSON interface. Use from the main thread only. */
object TdClient {
    private val main = Handler(Looper.getMainLooper())
    private val callbacks = HashMap<String, (J) -> Unit>()
    private val listeners = ArrayList<(J) -> Unit>()
    private var clientId = 0
    private var started = false
    private var counter = 0L

    fun addListener(f: (J) -> Unit) { listeners.add(f) }

    fun start() {
        if (started) return
        started = true
        JsonClient.execute("""{"@type":"setLogVerbosityLevel","new_verbosity_level":0}""")
        clientId = JsonClient.createClientId()
        send(req("@type" to "getOption", "name" to "version"))
        Thread {
            while (true) {
                val s = JsonClient.receive(1.0) ?: continue
                val o = try { J(s) } catch (e: Exception) { continue }
                main.post { dispatch(o) }
            }
        }.apply { name = "TDLib receive"; isDaemon = true }.start()
    }

    private fun dispatch(o: J) {
        val extra = o.s("@extra")
        val cb = extra?.let { callbacks.remove(it) }
        if (cb != null) cb(o) else listeners.toList().forEach { it(o) }
    }

    fun send(r: J, cb: ((J) -> Unit)? = null) {
        val id = if (cb != null) "c${++counter}" else r.optString("@type", "?")
        if (cb != null) callbacks[id] = cb
        r.put("@extra", id)
        JsonClient.send(clientId, r.toString())
    }

    /** Sends a request and awaits its response (type "error" on failure). */
    suspend fun call(r: J): J = suspendCancellableCoroutine { c -> send(r) { c.resume(it) } }
}
