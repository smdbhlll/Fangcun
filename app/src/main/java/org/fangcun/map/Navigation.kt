package org.fangcun.map

/** Standalone road navigation or transit with walking connections. */
class Navigation(plan: Journey, val destination: Place, val provider: Provider?,
                 val preference: RoutePreference = RoutePreference.DEFAULT,
                 advanceStops: Int = 2, alertRadius: Int = 0, val destinationRadius: Int = 0) {
    internal var offlineRoads: OfflineRoads? = null
    internal var laneAtlas: LaneAtlas? = null
        set(value) {
            field = value
            road?.laneAtlas = value
        }
    var radiusReached = false
        private set
    val mode = plan.mode
    val liveDriving get() = journey.walkSource == WalkSource.ONLINE && provider != null && mode == RouteMode.DRIVE
    val autoTraffic get() = liveDriving && preference == RoutePreference.AVOID
    val autoReplan get() = transit == null && journey.walkSource != WalkSource.DIRECT &&
        (journey.walkSource == WalkSource.LOCAL || provider != null || mode.vehicle)
    companion object { const val REPLANNING = "正在重新规划…" }
    var replanStatus = ""
    val replanning get() = replanStatus == REPLANNING
    var journey = plan
        private set
    val transit = if (plan.legs.any { it.mode.transit }) RideTracker(plan, advanceStops, alertRadius) else null
    private var roadIndex = 0
    var road: RoadTracker? = roadLeg(0)
        private set
    private var alightedAt: Long? = null
    val hasFollowingWalk: Boolean get() {
        val state = transit?.state ?: return false
        return state.remaining == 0 && canTrack(after(state.line.leg))
    }
    val finished: Boolean get() = when {
        road != null -> road?.state?.phase == RoadPhase.ARRIVED && roadIndex == journey.legs.lastIndex
        else -> transit?.state?.finished == true && !hasFollowingWalk
    }
    val nextLine get() = journey.legs.drop(roadIndex + 1).firstOrNull { it.mode.transit }

    private fun after(leg: Leg) = journey.legs.indexOfFirst { it === leg } + 1
    private fun canTrack(index: Int): Boolean {
        val leg = journey.legs.getOrNull(index) ?: return false
        return !leg.mode.transit && leg.path.size > 1 && leg.path.any { it != leg.path.first() }
    }
    private fun roadLeg(index: Int): RoadTracker? {
        if (!canTrack(index)) return null
        roadIndex = index
        val leg = journey.legs[index]
        val target = leg.entrance?.let { leg.to + it.name } ?: leg.to.ifBlank { journey.legs.getOrNull(index + 1)?.from.orEmpty() }.ifBlank { destination.name }
        val goal = if (index == journey.legs.lastIndex && leg.mode == Mode.WALK) destination.point
            else leg.entrance?.point ?: leg.accessEnd ?: leg.path.last()
        return RoadTracker(leg, target, goal)
    }

    fun replaceRoad(route: Journey): Boolean {
        if (transit != null || route.legs.size != 1 || route.legs.single().mode != journey.legs.singleOrNull()?.mode) return false
        val previous = journey
        journey = route
        val replacement = roadLeg(0)
        if (replacement == null) {
            journey = previous
            return false
        }
        replacement.laneAtlas = laneAtlas
        road = replacement
        return true
    }

    fun update(point: Point?, accuracy: Float, now: Long, course: Float? = null) {
        if (!radiusReached && destinationRadius > 0 && point != null &&
            accuracy in 0f..minOf(40f, destinationRadius / 2f) && point.distanceTo(destination.point) <= destinationRadius) {
            radiusReached = true
        }
        val current = road
        if (current != null) {
            current.update(point, accuracy, now, course)
            if (current.state.phase == RoadPhase.ARRIVED && !finished) {
                road = roadLeg(roadIndex + 1)
                if (road == null) transit?.awaitBoarding()
            } else if (nextLine != null && point != null && accuracy <= 40) {
                // A fix may return only after leaving the boarding platform.
                val line = transit?.lines?.firstOrNull { it.leg === nextLine }
                if ((line?.nearest(point) ?: 0) > 0) {
                    transit?.awaitBoarding()
                    road = null
                }
            }
            if (road != null) return
        }
        val ride = transit ?: return
        ride.update(point, accuracy, now)
        if (!hasFollowingWalk) {
            alightedAt = null
            return
        }
        // Leave the alighting reminder visible before switching to the next walking leg.
        val arrived = alightedAt ?: now
        alightedAt = arrived
        if (now - arrived >= 10000) {
            startConnector(ride)
            road?.update(point, accuracy, now)
        }
    }

    private fun startConnector(ride: RideTracker) {
        alightedAt = null
        road = roadLeg(after(ride.state.line.leg))
    }

    fun confirmStop(lineIndex: Int, stop: Int, now: Long) {
        val ride = transit ?: return
        if (road != null || ride.lines.getOrNull(lineIndex) !== ride.state.line) return
        alightedAt = null
        ride.confirm(stop, now)
    }

    fun step(forward: Boolean, now: Long) {
        val ride = transit ?: return
        alightedAt = null
        if (road != null) {
            if (forward && nextLine == null) return
            road = null
            if (!forward) return
        } else if (forward && hasFollowingWalk) {
            startConnector(ride)
            return
        }
        ride.step(forward, now)
    }
}
