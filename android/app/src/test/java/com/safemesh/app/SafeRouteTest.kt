package com.safemesh.app

import com.safemesh.app.data.RestResponse
import com.safemesh.app.location.CapturedSosLocation
import com.safemesh.app.location.LocationCaptureIssue
import com.safemesh.app.saferoute.NearbySafetyPlacesResult
import com.safemesh.app.saferoute.SafeRouteCoordinate
import com.safemesh.app.saferoute.SafeRouteHttpTransport
import com.safemesh.app.saferoute.SafeRouteOriginStatus
import com.safemesh.app.saferoute.SafeRoutePlace
import com.safemesh.app.saferoute.SafeRoutePlaceCategory
import com.safemesh.app.saferoute.SafeRoutePlanResult
import com.safemesh.app.saferoute.SafeRouteRepository
import com.safemesh.app.saferoute.SafeRouteSearchResult
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class StubSafeRouteTransport(
    private val getHandler: (String) -> RestResponse = { RestResponse(404, "") },
    private val postHandler: (String, String) -> RestResponse = { _, _ -> RestResponse(404, "") },
) : SafeRouteHttpTransport {
    val requestedGetUrls = mutableListOf<String>()
    val requestedPosts = mutableListOf<Pair<String, String>>()

    override fun get(url: String, headers: Map<String, String>): RestResponse {
        requestedGetUrls.add(url)
        return getHandler(url)
    }

    override fun postForm(url: String, formBody: String, headers: Map<String, String>): RestResponse {
        requestedPosts.add(url to formBody)
        return postHandler(url, formBody)
    }
}

class SafeRouteTest {

    @Test
    fun destinationSearchParsesGenuineNominatimResultsAndHandlesErrors() {
        val origin = SafeRouteCoordinate(12.9716, 77.5946)
        val okTransport = StubSafeRouteTransport(
            getHandler = { url ->
                assertTrue(url.startsWith(SafeRouteRepository.NOMINATIM_SEARCH_URL))
                assertTrue(url.contains("viewbox="))
                RestResponse(
                    200,
                    """
                    [
                      {
                        "place_id": 1001,
                        "name": "MG Road Metro",
                        "display_name": "MG Road Metro, Bengaluru, Karnataka, India",
                        "lat": "12.9756",
                        "lon": "77.6066"
                      },
                      {
                        "place_id": 1002,
                        "name": "Broken Point",
                        "display_name": "Invalid Coordinates",
                        "lat": "999.0",
                        "lon": "77.60"
                      }
                    ]
                    """.trimIndent(),
                )
            },
        )
        val repo = SafeRouteRepository(okTransport)

        // Short query rejected locally
        assertTrue(repo.searchDestinations("a", origin) is SafeRouteSearchResult.Failed)
        assertEquals(0, okTransport.requestedGetUrls.size)

        val res = repo.searchDestinations("MG Road Metro", origin)
        assertTrue(res is SafeRouteSearchResult.Success)
        val places = (res as SafeRouteSearchResult.Success).places
        assertEquals(1, places.size)
        assertEquals("MG Road Metro", places[0].name)
        assertEquals(12.9756, places[0].coordinate.latitude, 0.0001)
        assertEquals(77.6066, places[0].coordinate.longitude, 0.0001)
        assertTrue((places[0].straightLineDistanceMeters ?: 0.0) > 1_000.0)

        // Empty array returns Empty cleanly
        val emptyRepo = SafeRouteRepository(StubSafeRouteTransport(getHandler = { RestResponse(200, "[]") }))
        assertEquals(SafeRouteSearchResult.Empty, emptyRepo.searchDestinations("Nowhere Place", origin))

        // Rate limit & network failure return Failed cleanly
        val rateLimitedRepo = SafeRouteRepository(StubSafeRouteTransport(getHandler = { RestResponse(429, "") }))
        assertTrue(rateLimitedRepo.searchDestinations("Central Park", origin) is SafeRouteSearchResult.Failed)

        val offlineRepo = SafeRouteRepository(StubSafeRouteTransport(getHandler = { throw IOException("offline") }))
        assertTrue(offlineRepo.searchDestinations("Central Park", origin) is SafeRouteSearchResult.Failed)
    }

    @Test
    fun walkingRouteParsesOsrmFootResponseAndRejectsUnavailableRoutes() {
        val origin = SafeRouteCoordinate(12.9716, 77.5946)
        val dest = SafeRoutePlace(
            id = "dest-1",
            name = "Cubbon Park",
            subtitle = "Kasturba Road",
            coordinate = SafeRouteCoordinate(12.9763, 77.5929),
            category = SafeRoutePlaceCategory.SEARCH_RESULT,
        )

        val okTransport = StubSafeRouteTransport(
            getHandler = { url ->
                assertTrue(url.startsWith(SafeRouteRepository.OSRM_FOOT_ROUTE_URL))
                assertTrue(url.contains("77.594600,12.971600;77.592900,12.976300"))
                RestResponse(
                    200,
                    """
                    {
                      "code": "Ok",
                      "routes": [
                        {
                          "distance": 642.5,
                          "duration": 465.0,
                          "geometry": {
                            "type": "LineString",
                            "coordinates": [
                              [77.5946, 12.9716],
                              [77.5938, 12.9740],
                              [77.5929, 12.9763]
                            ]
                          },
                          "legs": [
                            {
                              "steps": [
                                {
                                  "distance": 320.0,
                                  "duration": 230.0,
                                  "name": "Kasturba Road",
                                  "maneuver": { "type": "depart", "modifier": "left" }
                                },
                                {
                                  "distance": 322.5,
                                  "duration": 235.0,
                                  "name": "Park Path",
                                  "maneuver": { "type": "turn", "modifier": "right" }
                                }
                              ]
                            }
                          ]
                        }
                      ]
                    }
                    """.trimIndent(),
                )
            },
        )

        val okRes = SafeRouteRepository(okTransport).fetchWalkingRoute(origin, dest)
        assertTrue(okRes is SafeRoutePlanResult.Success)
        val plan = (okRes as SafeRoutePlanResult.Success).route
        assertEquals(642.5, plan.distanceMeters, 0.01)
        assertEquals(465.0, plan.durationSeconds, 0.01)
        assertEquals(3, plan.geometryPoints.size)
        // Verifies GeoJSON [lon, lat] -> SafeRouteCoordinate(lat, lon) swap
        assertEquals(12.9740, plan.geometryPoints[1].latitude, 0.0001)
        assertEquals(77.5938, plan.geometryPoints[1].longitude, 0.0001)
        assertEquals(2, plan.steps.size)
        assertEquals("Start walking onto Kasturba Road", plan.steps[0].instruction)
        assertEquals("Turn right onto Park Path", plan.steps[1].instruction)

        // NoRoute returns Unavailable without inventing straight-line route estimates
        val noRouteRepo = SafeRouteRepository(
            StubSafeRouteTransport(getHandler = { RestResponse(400, """{"code":"NoRoute"}""") }),
        )
        assertTrue(noRouteRepo.fetchWalkingRoute(origin, dest) is SafeRoutePlanResult.Unavailable)

        // Incomplete geometry returns Unavailable
        val badGeomRepo = SafeRouteRepository(
            StubSafeRouteTransport(
                getHandler = {
                    RestResponse(
                        200,
                        """{"code":"Ok","routes":[{"distance":100,"duration":80,"geometry":{"coordinates":[[77.59,12.97]]}}]}""",
                    )
                },
            ),
        )
        assertTrue(badGeomRepo.fetchWalkingRoute(origin, dest) is SafeRoutePlanResult.Unavailable)

        // Network failure returns Failed
        val errRepo = SafeRouteRepository(
            StubSafeRouteTransport(getHandler = { throw IOException("timeout") }),
        )
        assertTrue(errRepo.fetchWalkingRoute(origin, dest) is SafeRoutePlanResult.Failed)
    }

    @Test
    fun nearbySafetyPlacesParsesOverpassPoliceAndHospitalsAndSortsByDistance() {
        val origin = SafeRouteCoordinate(12.9716, 77.5946)
        val okTransport = StubSafeRouteTransport(
            postHandler = { url, body ->
                assertEquals(SafeRouteRepository.OVERPASS_INTERPRETER_URL, url)
                assertTrue(body.contains("amenity"))
                RestResponse(
                    200,
                    """
                    {
                      "elements": [
                        {
                          "type": "way",
                          "id": 5002,
                          "center": { "lat": 12.9780, "lon": 77.6000 },
                          "tags": {
                            "amenity": "hospital",
                            "name": "City General Hospital",
                            "addr:street": "Queens Road"
                          }
                        },
                        {
                          "type": "node",
                          "id": 5001,
                          "lat": 12.9722,
                          "lon": 77.5950,
                          "tags": {
                            "amenity": "police"
                          }
                        },
                        {
                          "type": "node",
                          "id": 5003,
                          "lat": 12.9730,
                          "lon": 77.5960,
                          "tags": {
                            "amenity": "cafe",
                            "name": "Ignored Cafe"
                          }
                        }
                      ]
                    }
                    """.trimIndent(),
                )
            },
        )

        val res = SafeRouteRepository(okTransport).fetchNearbyPoliceAndHospitals(origin)
        assertTrue(res is NearbySafetyPlacesResult.Loaded)
        val list = (res as NearbySafetyPlacesResult.Loaded).places
        assertEquals(2, list.size)
        // Nearest first: node 5001 police station, honestly labelled if unnamed in OSM
        assertEquals(SafeRoutePlaceCategory.POLICE_STATION, list[0].category)
        assertEquals("Unnamed Police Station (OpenStreetMap)", list[0].name)
        assertNull(list[0].subtitle)
        // Second: way 5002 hospital using center coordinates and address
        assertEquals(SafeRoutePlaceCategory.HOSPITAL, list[1].category)
        assertEquals("City General Hospital", list[1].name)
        assertEquals("Queens Road", list[1].subtitle)

        // Overpass 429 or 504 returns Failed without fabricated fallback places
        val busyRepo = SafeRouteRepository(
            transport = StubSafeRouteTransport(postHandler = { _, _ -> RestResponse(429, "") }),
            overpassEndpoints = listOf(SafeRouteRepository.OVERPASS_INTERPRETER_URL),
        )
        assertTrue(busyRepo.fetchNearbyPoliceAndHospitals(origin) is NearbySafetyPlacesResult.Failed)

        // Primary endpoint timeout/error falls back cleanly to secondary mirror
        var callNum = 0
        val fallbackRepo = SafeRouteRepository(
            transport = StubSafeRouteTransport(
                postHandler = { url, _ ->
                    callNum++
                    when (url) {
                        SafeRouteRepository.OVERPASS_INTERPRETER_URL -> throw IOException("socket timeout")
                        SafeRouteRepository.OVERPASS_FALLBACK_LZ4_URL -> RestResponse(
                            200,
                            """{"elements":[{"type":"node","id":9,"lat":12.9720,"lon":77.5950,"tags":{"amenity":"police","name":"Fallback Station"}}]}""",
                        )
                        else -> RestResponse(500, "")
                    }
                },
            ),
            overpassEndpoints = listOf(
                SafeRouteRepository.OVERPASS_INTERPRETER_URL,
                SafeRouteRepository.OVERPASS_FALLBACK_LZ4_URL,
                SafeRouteRepository.OVERPASS_FALLBACK_KUMI_URL,
            ),
        )
        val fallbackRes = fallbackRepo.fetchNearbyPoliceAndHospitals(origin)
        assertTrue(fallbackRes is NearbySafetyPlacesResult.Loaded)
        assertEquals(2, callNum)
        assertEquals("Fallback Station", (fallbackRes as NearbySafetyPlacesResult.Loaded).places[0].name)

        // Valid empty elements without remark returns Empty immediately without querying extra mirrors
        var emptyCalls = 0
        val emptyRepo = SafeRouteRepository(
            transport = StubSafeRouteTransport(
                postHandler = { _, _ ->
                    emptyCalls++
                    RestResponse(200, """{"elements":[]}""")
                },
            ),
        )
        assertEquals(NearbySafetyPlacesResult.Empty, emptyRepo.fetchNearbyPoliceAndHospitals(origin))
        assertEquals(1, emptyCalls)

        // Overpass 200 with timeout remark triggers fallback and reports Failed if all fail
        val remarkFailRepo = SafeRouteRepository(
            transport = StubSafeRouteTransport(
                postHandler = { _, _ ->
                    RestResponse(200, """{"remark":"runtime error: Query timed out","elements":[]}""")
                },
            ),
        )
        assertTrue(remarkFailRepo.fetchNearbyPoliceAndHospitals(origin) is NearbySafetyPlacesResult.Failed)
    }

    @Test
    fun originMappingAndFormattingDistinguishLiveGpsLastKnownAndErrors() {
        val live = SafeRouteRepository.mapCapturedLocationToOrigin(
            CapturedSosLocation(
                locationStatus = "live_gps",
                latitude = 12.9716,
                longitude = 77.5946,
                accuracyMeters = 6.0,
                recordedAtIso = "2026-12-25T13:00:00Z",
                issue = LocationCaptureIssue.NONE,
                statusMessage = "Live GPS coordinates captured.",
            ),
        )
        assertEquals(SafeRouteOriginStatus.LIVE_GPS, live?.status)

        val lastKnown = SafeRouteRepository.mapCapturedLocationToOrigin(
            CapturedSosLocation(
                locationStatus = "last_known",
                latitude = 12.9716,
                longitude = 77.5946,
                accuracyMeters = 25.0,
                recordedAtIso = "2026-12-25T12:45:00Z",
                issue = LocationCaptureIssue.TIMEOUT,
                statusMessage = "Using fallback",
            ),
        )
        assertEquals(SafeRouteOriginStatus.LAST_KNOWN, lastKnown?.status)
        assertTrue(lastKnown!!.statusMessage.contains("2026-12-25T12:45:00Z"))

        val unavailable = SafeRouteRepository.mapCapturedLocationToOrigin(
            CapturedSosLocation(
                locationStatus = "unavailable",
                issue = LocationCaptureIssue.PERMISSION_DENIED,
                statusMessage = "Denied",
            ),
        )
        assertNull(unavailable)

        val gpsMsg = SafeRouteRepository.resolveOriginErrorMessage(LocationCaptureIssue.GPS_DISABLED, "fallback")
        assertTrue(gpsMsg.contains("turned off"))

        assertEquals("643 m", SafeRouteRepository.formatDistance(642.5))
        assertEquals("1.45 km", SafeRouteRepository.formatDistance(1450.0))
        assertEquals("8 min", SafeRouteRepository.formatDuration(465.0))
        assertEquals("1 hr 5 min", SafeRouteRepository.formatDuration(3900.0))
    }
}
