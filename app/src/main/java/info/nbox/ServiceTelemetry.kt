package info.nbox

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import io.nekohasekai.libbox.Connection
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.Libbox
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class Transfer(val up: Long = 0, val down: Long = 0) {
    fun add(u: Long, d: Long) = Transfer(saturated(up, u), saturated(down, d))
    fun delta(previous: Transfer) = Transfer((up - previous.up).coerceAtLeast(0), (down - previous.down).coerceAtLeast(0))
    private fun saturated(first: Long, next: Long) = first + next.coerceIn(0, Long.MAX_VALUE - first)
}

internal data class ConnectionRow(
    val id: String, val destination: String, val network: String, val protocol: String,
    val outbound: String, val direct: Boolean, val totals: Transfer,
    val started: Long,
) {
    fun json() = JSONObject().put("id", id).put("destination", destination).put("network", network)
        .put("protocol", protocol).put("outbound", outbound).put("direct", direct)
        .put("up", totals.up).put("down", totals.down).put("started", started)
}

/** Owned by the VPN process. Persistent data contains only aggregate byte counts, never endpoints. */
internal class ServiceTelemetry(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "traffic-counters.json"))
    private var profile: String = "base"
    private var recordNodes = true
    private val current = LinkedHashMap<String, ConnectionRow>()
    private val observed = LinkedHashMap<String, Transfer>()
    private val totals = LinkedHashMap<String, Transfer>()
    private var sum = Transfer()
    private var direct = Transfer()
    private var pending = false
    private var writtenAt = 0L

    init {
        runCatching {
            val root = file.openRead().bufferedReader().use { JSONObject(it.readText()) }
            val values = root.optJSONArray("nodes") ?: JSONArray()
            for (i in 0 until values.length()) {
                val row = values.getJSONObject(i)
                totals[row.getString("key")] = Transfer(row.getLong("up").coerceAtLeast(0), row.getLong("down").coerceAtLeast(0))
            }
            sum = Transfer(root.optLong("up").coerceAtLeast(0), root.optLong("down").coerceAtLeast(0))
            direct = Transfer(root.optLong("directUp").coerceAtLeast(0), root.optLong("directDown").coerceAtLeast(0))
        }
    }

    @Synchronized fun newSession(profileId: String, trackNodeTotals: Boolean) {
        profile = profileId.ifBlank { "base" }
        recordNodes = trackNodeTotals
        current.clear()
        observed.clear()
    }

    @Synchronized fun events(events: ConnectionEvents) {
        if (events.reset) current.clear()
        val iterator = events.iterator()
        while (iterator.hasNext()) {
            val event = iterator.next()
            val id = event.getID()
            val old = current[id]
            val conn: Connection? = event.connection
            val next = if (conn != null) {
                val direct = conn.outboundType == "direct"
                ConnectionRow(id, conn.displayDestination().take(260), conn.network.take(24), conn.protocol.take(32),
                    conn.outbound.take(200), direct,
                    Transfer(conn.uplinkTotal.coerceAtLeast(0), conn.downlinkTotal.coerceAtLeast(0)), conn.createdAt)
            } else old?.copy(totals = old.totals.add(event.uplinkDelta, event.downlinkDelta))
            if (next != null) {
                val seen = observed[id] ?: Transfer()
                val newTotal = Transfer(maxOf(next.totals.up, seen.up), maxOf(next.totals.down, seen.down))
                val amount = newTotal.delta(seen)
                observed[id] = newTotal
                if (amount != Transfer()) {
                    sum = sum.add(amount.up, amount.down)
                    if (next.direct) direct = direct.add(amount.up, amount.down)
                    else if (recordNodes) {
                        val key = "$profile\u0000${next.outbound}"
                        totals[key] = (totals[key] ?: Transfer()).add(amount.up, amount.down)
                    }
                    pending = true
                }
                if (event.type.toLong() != Libbox.ConnectionEventClosed) current[id] = next
            }
            if (event.type.toLong() == Libbox.ConnectionEventClosed) current.remove(id)
        }
        // Retain a bounded set of closed IDs so a reconnecting stream cannot count replayed rows.
        if (observed.size > 24_000) {
            val iter = observed.keys.iterator()
            while (observed.size > 20_000 && iter.hasNext()) if (iter.next() !in current) iter.remove()
        }
    }

    @Synchronized fun connectionJson(): String = JSONArray(current.values.asSequence().take(180).map { it.json() }.toList()).toString()
    @Synchronized fun hasConnection(id: String): Boolean = current.containsKey(id)
    @Synchronized fun clearConnections() { current.clear() }
    @Synchronized fun stats(): Transfer = sum
    @Synchronized fun directStats(): Transfer = direct
    @Synchronized fun nodeStats(profile: String, node: String): Transfer = totals["$profile\u0000$node"] ?: Transfer()

    @Synchronized fun flush(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!pending || (!force && now - writtenAt < 15_000)) return
        val rows = totals.entries.takeLastBounded().map { (key, bytes) ->
            JSONObject().put("key", key).put("up", bytes.up).put("down", bytes.down)
        }
        val root = JSONObject().put("up", sum.up).put("down", sum.down).put("directUp", direct.up).put("directDown", direct.down)
            .put("nodes", JSONArray(rows))
        val bytes = root.toString().toByteArray(Charsets.UTF_8)
        val out = file.startWrite()
        try {
            out.write(bytes)
            file.finishWrite(out)
            writtenAt = now
            pending = false
        } catch (e: Exception) { file.failWrite(out); throw e }
    }

    private fun <T> Set<T>.takeLastBounded(): List<T> = if (size <= 10_000) toList() else drop(size - 10_000)
}
