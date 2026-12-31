package org.fangcun.map

/** Keep the same immutable maps while calculating and rerouting a trip. */
internal data class OfflineRoads(val city: CityGraph?, val area: WalkArea?) {
    val available get() = city != null || area != null

    fun route(start: Place, end: Place, mode: RouteMode, preference: RoutePreference, avoidSteps: Boolean): Journey {
        // The walking area includes indoor passages and stairs. When paths are
        // disconnected, the city graph can detour outside the downloaded radius.
        if (mode == RouteMode.WALK && area != null) {
            if (city == null) return area.route(start, end, avoidSteps)
            if (area.center.distanceTo(start.point) <= area.radius && area.center.distanceTo(end.point) <= area.radius) {
                try {
                    return area.route(start, end, avoidSteps)
                } catch (_: IllegalArgumentException) {
                    // Try the full city network below.
                }
            }
        }
        requireNotNull(city) { "请先下载城市离线地图" }
        require(city.contains(start.point) && city.contains(end.point)) { "起点或终点超出${city.name}离线地图范围，请切换城市或调整选点" }
        return city.route(start, end, mode, preference, avoidSteps)
    }
}

internal fun Fangcun.offlineRoads(mode: RouteMode) =
    OfflineRoads(cityMaps.graph, if (mode == RouteMode.WALK) walkingMaps.area else null)
