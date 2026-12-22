package fr.neezer.mobile.playback.auto

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * The browse tree's rows in memory, per node, for ONE account. The tree lives as
 * long as the process: without this, the next person signed in saw the last
 * one's playlists in the car until each node was read again.
 */
internal class AutoCopies<T : Any>(private val account: () -> String?) {
    private val warm = ConcurrentHashMap<String, List<T>>()

    /** When each node was last read behind a paint (this process): see [AutoRefresh]. */
    private val readAt = ConcurrentHashMap<String, Long>()

    /** The nodes a read is already in flight for: one request, never a storm. */
    private val loading: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private var owner: String? = null

    /** Whose rows these are, after forgetting the ones of somebody else. */
    @Synchronized
    private fun mine(): String? {
        val now = account()
        if (now != owner) {
            owner = now
            warm.clear()
            readAt.clear()
            loading.clear()
        }
        return now
    }

    operator fun get(node: String): List<T>? {
        mine()
        return warm[node]
    }

    fun all(): Collection<List<T>> {
        mine()
        return warm.values
    }

    fun put(node: String, rows: List<T>) {
        mine()
        warm[node] = rows
    }

    fun due(node: String, now: Long): Boolean {
        mine()
        return AutoRefresh.due(readAt[node], now)
    }

    /** A read of [node] leaves: whose it is, or `null` when one is already on its way. */
    fun leave(node: String, now: Long): Read? {
        val who = mine()
        if (!loading.add(node)) return null
        readAt[node] = now
        return Read(node, who)
    }

    /** One read on its way, for the account that was signed in when it left. */
    inner class Read(private val node: String, private val who: String?) {
        /** Keeps the answer; whether the node changed. Another account's is dropped. */
        fun landed(rows: List<T>): Boolean {
            if (who != mine() || rows == warm[node]) return false
            if (rows.isEmpty()) warm.remove(node) else warm[node] = rows
            return true
        }

        fun over() {
            if (who == mine()) loading.remove(node)
        }
    }
}
