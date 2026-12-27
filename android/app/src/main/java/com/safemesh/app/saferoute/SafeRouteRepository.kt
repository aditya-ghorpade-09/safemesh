package com.safemesh.app.saferoute

import android.util.Log
import com.safemesh.app.data.RestResponse
import com.safemesh.app.guardian.GuardianGeoMath
import com.safemesh.app.location.CapturedSosLocation
import com.safemesh.app.location.LocationCaptureIssue
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

interface SafeRouteHttpTransport {
    fun get(url: String, headers: Map<String, String> = emptyMap()): RestResponse
    fun postForm(url: String, formBody: String, headers: Map<String, String> = emptyMap()): RestResponse
}

class HttpSafeRouteTransport(
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 20_000,
) : SafeRouteHttpTransport {
    override fun get(url: String, headers: Map<String, String>): RestResponse =
        execute(method = "GET", url = url, body = null, headers = headers)

    override fun postForm(url: String, formBody: String, headers: Map<String, String>): RestResponse =
        execute(
            method = "POST",
            url = url,
            body = formBody,
            headers = headers + ("Content-Type" to "application/x-www-form-urlencoded"),
        )

    private fun execute(
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
    ): RestResponse {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Connection", "close")
            for ((k, v) in headers) {
                setRequestProperty(k, v)
            }
            if (body != null) {
                doOutput = true
            }
        }
        return try {
            if (body != null) {
                conn.outputStream.use { os ->
                    os.write(body.toByteArray(StandardCharsets.UTF_8))
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = if (stream != null) {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }
            RestResponse(statusCode = code, body = text)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val USER_AGENT = "SafeMesh-Android/1.0 (personal-safety-walking-navigation)"
    }
}

/**
 * Provides genuine OpenStreetMap geocoding (Nominatim), pedestrian foot routing
 * (FOSSGIS OSRM routed-foot), and nearby emergency place lookup (Overpass API).
 * No API keys or synthetic fallback data are used.
 */
class SafeRouteRepository(
    private val transport: SafeRouteHttpTransport = HttpSafeRouteTransport(),
    private val overpassEndpoints: List<String> = DEFAULT_OVERPASS_ENDPOINTS,
    private val warningLogger: (String) -> Unit = { msg -> runCatching { Log.w(TAG, msg) } },
) {

    fun searchDestinations(
        query: String,
        biasOrigin: SafeRouteCoordinate? = null,
    ): SafeRouteSearchResult {
        val trimmed = query.trim()
        if (trimmed.length < 2) {
            return SafeRouteSearchResult.Failed("Enter at least 2 characters to search for a destination.")
        }

        val encodedQuery = URLEncoder.encode(trimmed, StandardCharsets.UTF_8.name())
        val viewboxParam = if (biasOrigin != null && isValidCoordinate(biasOrigin.latitude, biasOrigin.longitude)) {
            val delta = 0.25
            val left = (biasOrigin.longitude - delta).coerceIn(-180.0, 180.0)
            val right = (biasOrigin.longitude + delta).coerceIn(-180.0, 180.0)
            val top = (biasOrigin.latitude + delta).coerceIn(-90.0, 90.0)
            val bottom = (biasOrigin.latitude - delta).coerceIn(-90.0, 90.0)
            String.format(Locale.US, "&viewbox=%.5f,%.5f,%.5f,%.5f", left, top, right, bottom)
        } else {
            ""
        }

        val url = "$NOMINATIM_SEARCH_URL?format=jsonv2&q=$encodedQuery&limit=6&addressdetails=1$viewboxParam"
        val res = runCatching { transport.get(url) }.getOrElse {
            return SafeRouteSearchResult.Failed("Network error while searching destinations.")
        }

        if (res.statusCode == 429) {
            return SafeRouteSearchResult.Failed("Destination search is temporarily rate-limited. Please wait a moment and try again.")
        }
        if (res.statusCode !in 200..299) {
            return SafeRouteSearchResult.Failed("Destination search unavailable (HTTP ${res.statusCode}).")
        }

        val arr = runCatching { JSONArray(res.body) }.getOrNull()
            ?: return SafeRouteSearchResult.Failed("Invalid destination search response.")

        val results = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val lat = obj.optString("lat", "").toDoubleOrNull() ?: continue
                val lon = obj.optString("lon", "").toDoubleOrNull() ?: continue
                if (!isValidCoordinate(lat, lon)) continue

                val displayName = obj.optString("display_name", "").trim()
                val shortName = obj.optString("name", "").trim()
                    .ifEmpty { displayName.substringBefore(',').trim() }
                    .ifEmpty { continue }
                val placeId = obj.optString("place_id", "").trim().ifEmpty { "nom-$i-$lat-$lon" }
                val subtitle = displayName.takeIf { it.isNotEmpty() && it != shortName }
                val dist = biasOrigin?.let {
                    GuardianGeoMath.distanceMeters(it.latitude, it.longitude, lat, lon)
                }

                add(
                    SafeRoutePlace(
                        id = "search:$placeId",
                        name = shortName,
                        subtitle = subtitle,
                        coordinate = SafeRouteCoordinate(lat, lon),
                        category = SafeRoutePlaceCategory.SEARCH_RESULT,
                        straightLineDistanceMeters = dist,
                    ),
                )
            }
        }

        return if (results.isEmpty()) {
            SafeRouteSearchResult.Empty
        } else {
            SafeRouteSearchResult.Success(results)
        }
    }

    fun fetchWalkingRoute(
        origin: SafeRouteCoordinate,
        destination: SafeRoutePlace,
    ): SafeRoutePlanResult {
        if (!isValidCoordinate(origin.latitude, origin.longitude) ||
            !isValidCoordinate(destination.coordinate.latitude, destination.coordinate.longitude)
        ) {
            return SafeRoutePlanResult.Failed("Valid origin and destination coordinates are required.")
        }

        val coordsPath = String.format(
            Locale.US,
            "%.6f,%.6f;%.6f,%.6f",
            origin.longitude,
            origin.latitude,
            destination.coordinate.longitude,
            destination.coordinate.latitude,
        )
        val url = "$OSRM_FOOT_ROUTE_URL/$coordsPath?overview=full&geometries=geojson&steps=true"

        val res = runCatching { transport.get(url) }.getOrElse {
            return SafeRoutePlanResult.Failed("Network error while calculating walking route.")
        }

        if (res.statusCode == 429) {
            return SafeRoutePlanResult.Failed("Walking route service is temporarily busy. Please try again shortly.")
        }
        if (res.statusCode !in 200..299 && res.statusCode != 400) {
            return SafeRoutePlanResult.Failed("Walking route service unavailable (HTTP ${res.statusCode}).")
        }

        val root = runCatching { JSONObject(res.body) }.getOrNull()
            ?: return SafeRoutePlanResult.Failed("Invalid walking route response.")

        val code = root.optString("code", "").trim()
        if (code == "NoRoute" || code == "NoSegment") {
            return SafeRoutePlanResult.Unavailable(
                "No pedestrian walking route found between your location and this destination.",
            )
        }
        if (code != "Ok") {
            val apiMsg = root.optString("message", "").trim()
                .ifEmpty { "Walking route unavailable ($code)." }
            return if (res.statusCode == 400) {
                SafeRoutePlanResult.Unavailable(apiMsg)
            } else {
                SafeRoutePlanResult.Failed(apiMsg)
            }
        }

        val routes = root.optJSONArray("routes")
        val primary = routes?.takeIf { it.length() > 0 }?.optJSONObject(0)
            ?: return SafeRoutePlanResult.Unavailable("No pedestrian walking route returned.")

        val distanceMeters = primary.optDouble("distance", Double.NaN)
        val durationSeconds = primary.optDouble("duration", Double.NaN)
        if (!distanceMeters.isFinite() || distanceMeters < 0.0 ||
            !durationSeconds.isFinite() || durationSeconds < 0.0
        ) {
            return SafeRoutePlanResult.Failed("Route distance or duration was invalid.")
        }

        val geometryObj = primary.optJSONObject("geometry")
        val coordArray = geometryObj?.optJSONArray("coordinates")
        val geometryPoints = parseGeoJsonCoordinates(coordArray)
        if (geometryPoints.size < 2) {
            return SafeRoutePlanResult.Unavailable("Pedestrian route geometry was incomplete.")
        }

        val steps = parseOsrmSteps(primary.optJSONArray("legs"))

        return SafeRoutePlanResult.Success(
            WalkingRoutePlan(
                origin = origin,
                destination = destination,
                distanceMeters = distanceMeters,
                durationSeconds = durationSeconds,
                geometryPoints = geometryPoints,
                steps = steps,
                providerName = "OpenStreetMap Foot Routing (OSRM)",
            ),
        )
    }

    fun fetchNearbyPoliceAndHospitals(
        origin: SafeRouteCoordinate,
        radiusMeters: Int = DEFAULT_NEARBY_RADIUS_METERS,
    ): NearbySafetyPlacesResult {
        if (!isValidCoordinate(origin.latitude, origin.longitude)) {
            return NearbySafetyPlacesResult.Failed("Valid GPS coordinates are required to find nearby places.")
        }

        val boundedRadius = radiusMeters.coerceIn(500, 10_000)
        val ql = String.format(
            Locale.US,
            "[out:json][timeout:15];(node[\"amenity\"=\"police\"](around:%d,%.6f,%.6f);way[\"amenity\"=\"police\"](around:%d,%.6f,%.6f);node[\"amenity\"=\"hospital\"](around:%d,%.6f,%.6f);way[\"amenity\"=\"hospital\"](around:%d,%.6f,%.6f););out center tags 30;",
            boundedRadius,
            origin.latitude,
            origin.longitude,
            boundedRadius,
            origin.latitude,
            origin.longitude,
            boundedRadius,
            origin.latitude,
            origin.longitude,
            boundedRadius,
            origin.latitude,
            origin.longitude,
        )
        val encodedBody = "data=" + URLEncoder.encode(ql, StandardCharsets.UTF_8.name())

        val endpoints = overpassEndpoints.ifEmpty { DEFAULT_OVERPASS_ENDPOINTS }
        var lastFailureMessage: String? = null
        var lastRateLimitOrTimeout = false

        for (endpoint in endpoints) {
            val res = runCatching {
                transport.postForm(endpoint, encodedBody)
            }.getOrElse { err ->
                val reason = "${err.javaClass.simpleName}: ${err.message ?: "network failure"}"
                warningLogger("Overpass request failed ($endpoint): $reason")
                lastFailureMessage = "Nearby places request failed ($reason)."
                continue
            }

            if (res.statusCode == 429 || res.statusCode == 504 || res.statusCode == 503) {
                warningLogger("Overpass endpoint busy/rate-limited ($endpoint): HTTP ${res.statusCode}")
                lastRateLimitOrTimeout = true
                lastFailureMessage = "Nearby emergency places service is temporarily busy (HTTP ${res.statusCode})."
                continue
            }
            if (res.statusCode !in 200..299) {
                warningLogger("Overpass HTTP error ($endpoint): status=${res.statusCode} body=${res.body.take(160)}")
                lastFailureMessage = "Nearby places lookup unavailable (HTTP ${res.statusCode})."
                continue
            }

            val root = runCatching { JSONObject(res.body) }.getOrNull()
            if (root == null) {
                warningLogger("Overpass returned non-JSON response ($endpoint): body=${res.body.take(160)}")
                lastFailureMessage = "Nearby places service returned an unexpected response."
                continue
            }

            val remark = root.optString("remark", "").trim()
            val elements = root.optJSONArray("elements")
            if (elements == null || (elements.length() == 0 && isOverpassErrorRemark(remark))) {
                val detail = remark.ifEmpty { "missing elements array" }
                warningLogger("Overpass error remark ($endpoint): $detail")
                lastRateLimitOrTimeout = true
                lastFailureMessage = "Nearby emergency places query timed out or hit server limits."
                continue
            }

            val seenIds = HashSet<String>()
            val places = buildList {
                for (i in 0 until elements.length()) {
                    val el = elements.optJSONObject(i) ?: continue
                    val tags = el.optJSONObject("tags") ?: continue
                    val amenity = tags.optString("amenity", "").trim().lowercase(Locale.US)
                    val category = when (amenity) {
                        "police" -> SafeRoutePlaceCategory.POLICE_STATION
                        "hospital" -> SafeRoutePlaceCategory.HOSPITAL
                        else -> continue
                    }

                    val center = el.optJSONObject("center")
                    val lat = when {
                        el.has("lat") -> el.optDouble("lat", Double.NaN)
                        center != null -> center.optDouble("lat", Double.NaN)
                        else -> Double.NaN
                    }
                    val lon = when {
                        el.has("lon") -> el.optDouble("lon", Double.NaN)
                        center != null -> center.optDouble("lon", Double.NaN)
                        else -> Double.NaN
                    }
                    if (!isValidCoordinate(lat, lon)) continue

                    val elType = el.optString("type", "node").trim()
                    val elId = el.optLong("id", i.toLong())
                    val uniqueId = "$amenity:$elType:$elId"
                    if (!seenIds.add(uniqueId)) continue

                    val rawName = tags.optString("name", "").trim()
                    val displayName = if (rawName.isNotEmpty()) {
                        rawName
                    } else {
                        when (category) {
                            SafeRoutePlaceCategory.POLICE_STATION -> "Unnamed Police Station (OpenStreetMap)"
                            SafeRoutePlaceCategory.HOSPITAL -> "Unnamed Hospital (OpenStreetMap)"
                            SafeRoutePlaceCategory.SEARCH_RESULT -> "Unnamed Place (OpenStreetMap)"
                        }
                    }

                    val street = tags.optString("addr:street", "").trim()
                    val house = tags.optString("addr:housenumber", "").trim()
                    val full = tags.optString("addr:full", "").trim()
                    val address = when {
                        full.isNotEmpty() -> full
                        street.isNotEmpty() && house.isNotEmpty() -> "$house $street"
                        street.isNotEmpty() -> street
                        else -> null
                    }

                    val dist = GuardianGeoMath.distanceMeters(origin.latitude, origin.longitude, lat, lon)
                    add(
                        SafeRoutePlace(
                            id = uniqueId,
                            name = displayName,
                            subtitle = address,
                            coordinate = SafeRouteCoordinate(lat, lon),
                            category = category,
                            straightLineDistanceMeters = dist,
                        ),
                    )
                }
            }.sortedBy { it.straightLineDistanceMeters ?: Double.MAX_VALUE }

            return if (places.isEmpty()) {
                NearbySafetyPlacesResult.Empty
            } else {
                NearbySafetyPlacesResult.Loaded(places.take(12))
            }
        }

        val finalError = if (lastRateLimitOrTimeout && lastFailureMessage != null) {
            "$lastFailureMessage Please refresh shortly."
        } else {
            lastFailureMessage ?: "Unable to reach nearby places service right now."
        }
        return NearbySafetyPlacesResult.Failed(finalError)
    }

    private fun isOverpassErrorRemark(remark: String): Boolean {
        if (remark.isEmpty()) return false
        val lower = remark.lowercase(Locale.US)
        return lower.contains("error") ||
            lower.contains("timeout") ||
            lower.contains("timed out") ||
            lower.contains("rate_limited") ||
            lower.contains("busy")
    }

    private fun parseGeoJsonCoordinates(arr: JSONArray?): List<SafeRouteCoordinate> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val pair = arr.optJSONArray(i) ?: continue
                if (pair.length() < 2) continue
                val lon = pair.optDouble(0, Double.NaN)
                val lat = pair.optDouble(1, Double.NaN)
                if (isValidCoordinate(lat, lon)) {
                    add(SafeRouteCoordinate(latitude = lat, longitude = lon))
                }
            }
        }
    }

    private fun parseOsrmSteps(legs: JSONArray?): List<SafeRouteLegStep> {
        val firstLeg = legs?.takeIf { it.length() > 0 }?.optJSONObject(0) ?: return emptyList()
        val stepsArr = firstLeg.optJSONArray("steps") ?: return emptyList()
        return buildList {
            for (i in 0 until stepsArr.length()) {
                val step = stepsArr.optJSONObject(i) ?: continue
                val maneuver = step.optJSONObject("maneuver")
                val type = maneuver?.optString("type", "")?.trim().orEmpty()
                val modifier = maneuver?.optString("modifier", "")?.trim().orEmpty()
                val street = step.optString("name", "").trim().takeIf { it.isNotEmpty() }
                val dist = step.optDouble("distance", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                val dur = step.optDouble("duration", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
                val instruction = formatStepInstruction(type, modifier, street)
                add(
                    SafeRouteLegStep(
                        instruction = instruction,
                        streetName = street,
                        distanceMeters = dist,
                        durationSeconds = dur,
                    ),
                )
            }
        }
    }

    companion object {
        private const val TAG = "SafeRouteRepository"
        const val NOMINATIM_SEARCH_URL = "https://nominatim.openstreetmap.org/search"
        const val OSRM_FOOT_ROUTE_URL = "https://routing.openstreetmap.de/routed-foot/route/v1/foot"
        const val OVERPASS_INTERPRETER_URL = "https://overpass-api.de/api/interpreter"
        const val OVERPASS_FALLBACK_LZ4_URL = "https://lz4.overpass-api.de/api/interpreter"
        const val OVERPASS_FALLBACK_KUMI_URL = "https://overpass.kumi.systems/api/interpreter"
        val DEFAULT_OVERPASS_ENDPOINTS = listOf(
            OVERPASS_INTERPRETER_URL,
            OVERPASS_FALLBACK_LZ4_URL,
            OVERPASS_FALLBACK_KUMI_URL,
        )
        const val DEFAULT_NEARBY_RADIUS_METERS = 3_000

        fun isValidCoordinate(lat: Double, lon: Double): Boolean =
            lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0

        fun mapCapturedLocationToOrigin(captured: CapturedSosLocation): SafeRouteOrigin? {
            val lat = captured.latitude ?: return null
            val lon = captured.longitude ?: return null
            if (!isValidCoordinate(lat, lon)) return null

            val status = when (captured.locationStatus) {
                "live_gps" -> SafeRouteOriginStatus.LIVE_GPS
                "last_known" -> SafeRouteOriginStatus.LAST_KNOWN
                else -> return null
            }
            val msg = when (status) {
                SafeRouteOriginStatus.LIVE_GPS -> "Using fresh GPS location."
                SafeRouteOriginStatus.LAST_KNOWN -> {
                    val ts = captured.recordedAtIso ?: "unknown time"
                    "Fresh GPS timed out; using last known location ($ts)."
                }
                else -> captured.statusMessage
            }
            return SafeRouteOrigin(
                coordinate = SafeRouteCoordinate(lat, lon),
                accuracyMeters = captured.accuracyMeters,
                recordedAtIso = captured.recordedAtIso,
                status = status,
                statusMessage = msg,
            )
        }

        fun resolveOriginErrorMessage(issue: LocationCaptureIssue, fallback: String): String =
            when (issue) {
                LocationCaptureIssue.PERMISSION_DENIED ->
                    "Location permission is required to find walking routes from your position."
                LocationCaptureIssue.GPS_DISABLED ->
                    "Device GPS / Location is turned off. Enable location services to get your starting point."
                LocationCaptureIssue.TIMEOUT ->
                    "Unable to acquire a GPS fix in time. Move to an open area or retry location."
                LocationCaptureIssue.UNAVAILABLE ->
                    "Device location services are unavailable right now."
                LocationCaptureIssue.NONE -> fallback
            }

        fun formatDistance(distanceMeters: Double): String {
            if (!distanceMeters.isFinite() || distanceMeters < 0.0) return "--"
            return if (distanceMeters < 1000.0) {
                "${distanceMeters.roundToInt()} m"
            } else {
                String.format(Locale.US, "%.2f km", distanceMeters / 1000.0)
            }
        }

        fun formatDuration(durationSeconds: Double): String {
            if (!durationSeconds.isFinite() || durationSeconds < 0.0) return "--"
            val totalMinutes = (durationSeconds / 60.0).roundToInt().coerceAtLeast(1)
            val hours = totalMinutes / 60
            val mins = totalMinutes % 60
            return when {
                hours > 0 && mins > 0 -> "${hours} hr ${mins} min"
                hours > 0 -> "${hours} hr"
                else -> "$totalMinutes min"
            }
        }

        private fun formatStepInstruction(type: String, modifier: String, street: String?): String {
            val action = when (type) {
                "depart" -> "Start walking"
                "arrive" -> "Arrive at destination"
                "turn", "new name", "fork", "end of road" -> when (modifier) {
                    "left" -> "Turn left"
                    "right" -> "Turn right"
                    "slight left" -> "Keep slight left"
                    "slight right" -> "Keep slight right"
                    "sharp left" -> "Turn sharp left"
                    "sharp right" -> "Turn sharp right"
                    "uturn" -> "Make a U-turn"
                    else -> "Continue"
                }
                "roundabout", "rotary" -> "Enter roundabout"
                else -> if (modifier.isNotEmpty()) "Continue $modifier" else "Continue"
            }
            return if (street != null && type != "arrive") {
                "$action onto $street"
            } else {
                action
            }
        }
    }
}
