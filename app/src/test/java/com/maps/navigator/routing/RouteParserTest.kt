package com.maps.navigator.routing

import com.maps.navigator.core.AppConfig
import com.maps.navigator.core.AppResult
import com.maps.navigator.core.ErrorKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteParserTest {

    private val parser = RouteParser { AppConfig() }

    private val realisticOsrmJson = """
        {
          "code": "Ok",
          "routes": [
            {
              "distance": 4250.0,
              "duration": 480.0,
              "geometry": {
                "type": "LineString",
                "coordinates": [
                  [11.3426, 44.4949],
                  [11.3480, 44.4960],
                  [11.3550, 44.4920],
                  [11.3700, 44.4800]
                ]
              },
              "legs": [
                {
                  "summary": "Via Emilia Levante, Via Roma",
                  "distance": 4250.0,
                  "duration": 480.0,
                  "steps": [
                    {
                      "distance": 900.0,
                      "duration": 110.0,
                      "name": "Via Mazzini",
                      "mode": "driving",
                      "geometry": {
                        "type": "LineString",
                        "coordinates": [[11.3426, 44.4949], [11.3480, 44.4960]]
                      },
                      "maneuver": {
                        "type": "depart",
                        "location": [11.3426, 44.4949],
                        "bearing_before": 0,
                        "bearing_after": 78
                      }
                    },
                    {
                      "distance": 1350.0,
                      "duration": 160.0,
                      "name": "Via Emilia Levante",
                      "ref": "SS9",
                      "rotary_name": "Rotonda Decorati al Valor Militare",
                      "mode": "driving",
                      "geometry": {
                        "type": "LineString",
                        "coordinates": [[11.3480, 44.4960], [11.3550, 44.4920]]
                      },
                      "maneuver": {
                        "type": "rotary",
                        "modifier": "right",
                        "exit": 2,
                        "location": [11.3480, 44.4960],
                        "bearing_before": 78,
                        "bearing_after": 135
                      }
                    },
                    {
                      "distance": 2000.0,
                      "duration": 210.0,
                      "name": "Via Roma",
                      "mode": "driving",
                      "geometry": {
                        "type": "LineString",
                        "coordinates": [[11.3550, 44.4920], [11.3700, 44.4800]]
                      },
                      "maneuver": {
                        "type": "turn",
                        "modifier": "left",
                        "location": [11.3550, 44.4920],
                        "bearing_before": 135,
                        "bearing_after": 95
                      }
                    },
                    {
                      "distance": 0.0,
                      "duration": 0.0,
                      "name": "Via Roma",
                      "mode": "driving",
                      "geometry": {
                        "type": "LineString",
                        "coordinates": [[11.3700, 44.4800]]
                      },
                      "maneuver": {
                        "type": "arrive",
                        "modifier": "right",
                        "location": [11.3700, 44.4800],
                        "bearing_before": 95,
                        "bearing_after": 0
                      }
                    }
                  ]
                }
              ]
            },
            {
              "distance": 4600.0,
              "duration": 595.0,
              "geometry": {
                "type": "LineString",
                "coordinates": [
                  [11.3426, 44.4949],
                  [11.3450, 44.4850],
                  [11.3700, 44.4800]
                ]
              },
              "legs": [
                {
                  "summary": "Viale Angelo Masini",
                  "steps": []
                }
              ]
            },
            {
              "distance": 7900.0,
              "duration": 960.0,
              "geometry": {
                "type": "LineString",
                "coordinates": [
                  [11.3426, 44.4949],
                  [11.3900, 44.5100],
                  [11.3700, 44.4800]
                ]
              },
              "legs": []
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parseRealisticOsrmResponse_extractsPrimaryAlternativesGeometryStepsAndTimeDeltas() {
        val result = parser.parse(realisticOsrmJson)
        assertTrue(result is AppResult.Success)
        val alternatives = (result as AppResult.Success).data
        assertEquals(3, alternatives.size)

        val primary = alternatives[0]
        assertTrue(primary.isPrimary)
        assertEquals(4250.0, primary.route.totalDistanceMeters, 0.01)
        assertEquals(480.0, primary.route.totalDurationSeconds, 0.01)
        assertEquals(4, primary.route.geometry.size)
        assertEquals(44.4949, primary.route.geometry.first().latitude, 1e-4)
        assertEquals(11.3426, primary.route.geometry.first().longitude, 1e-4)

        assertEquals(4, primary.route.steps.size)
        assertEquals("rotary", primary.route.steps[1].maneuver.type)
        assertEquals(2, primary.route.steps[1].maneuver.exit)
        assertTrue(primary.route.steps[1].displayRoadLabel.contains("SS9"))
        assertEquals("Via Roma", primary.route.steps[2].name)

        // Alternative 1: 595s vs 480s (+115s -> "+2 min"), within +max(120s, 15%) = +120s -> comparable!
        val alt1 = alternatives[1]
        assertFalse(alt1.isPrimary)
        assertEquals("+2 min", alt1.durationDeltaLabel)
        assertTrue(alt1.isComparableDuration)

        // Alternative 2: 960s vs 480s (+480s -> "+8 min"), exceeds comparable threshold -> preserved but not emphasized
        val alt2 = alternatives[2]
        assertEquals("+8 min", alt2.durationDeltaLabel)
        assertFalse(alt2.isComparableDuration)
    }

    @Test
    fun parseIncompleteAndServerErrorResponses_returnsTypedErrorsWithoutCrashing() {
        val noRoute = parser.parse("""{"code":"NoRoute","message":"Impossible route between points"}""")
        assertTrue(noRoute is AppResult.Error)
        assertEquals(ErrorKind.NO_ROUTE, (noRoute as AppResult.Error).kind)

        val emptyRoutes = parser.parse("""{"code":"Ok","routes":[]}""")
        assertTrue(emptyRoutes is AppResult.Error)
        assertEquals(ErrorKind.NO_ROUTE, (emptyRoutes as AppResult.Error).kind)

        val missingGeom = parser.parse("""{"code":"Ok","routes":[{"distance":100,"duration":20}]}""")
        assertTrue(missingGeom is AppResult.Error)
        assertEquals(ErrorKind.INVALID_RESPONSE, (missingGeom as AppResult.Error).kind)

        val brokenJson = parser.parse("{not-valid-json")
        assertTrue(brokenJson is AppResult.Error)
        assertEquals(ErrorKind.INVALID_RESPONSE, (brokenJson as AppResult.Error).kind)
    }
}
