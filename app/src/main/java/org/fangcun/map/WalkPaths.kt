package org.fangcun.map

import java.util.PriorityQueue

internal interface WalkEdge<V> {
    val start: V
    val end: V
    val length: Double
}

/** One search from a gate can serve all reachable exits. Stop early for a single destination. */
internal class WalkPaths<V : Any, E : WalkEdge<V>>(
    graph: Map<V, List<E>>, private val origin: V, target: V? = null
) {
    private class Visit<V>(val vertex: V, val cost: Double)
    private val previous = HashMap<V, E>()

    init {
        val costs = hashMapOf(origin to 0.0)
        val queue = PriorityQueue<Visit<V>>(compareBy { it.cost })
        queue.add(Visit(origin, 0.0))
        while (queue.isNotEmpty()) {
            val next = queue.remove()
            if (next.vertex == target) break
            if (next.cost > costs.getValue(next.vertex)) continue
            for (edge in graph[next.vertex].orEmpty()) {
                val cost = next.cost + edge.length
                if (cost >= (costs[edge.end] ?: Double.MAX_VALUE)) continue
                previous[edge.end] = edge
                costs[edge.end] = cost
                queue.add(Visit(edge.end, cost))
            }
        }
    }

    fun to(destination: V): List<E> {
        val path = mutableListOf<E>()
        var cursor = destination
        while (cursor != origin) {
            val edge = previous[cursor] ?: return emptyList()
            if (edge.length > 0) path.add(edge)
            cursor = edge.start
        }
        path.reverse()
        return path
    }
}
