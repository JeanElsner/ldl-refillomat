package io.github.jeanelsner.refillomat.api

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// Anonymized sample of a real `consumptions` response (July 2026),
// same fixture as the desktop test suite.
private val CONSUMPTIONS_SAMPLE = """
{
  "consumptions": {
    "consumptionsForUnit": [
      {
        "consumed": 25, "unit": "GB", "formattedUnit": "GB", "type": "DATA",
        "description": "25 GB von insgesamt 25 GB verbraucht",
        "expirationDate": "2026-07-27T00:00:00+02:00",
        "left": 0, "max": 25
      },
      {
        "consumed": 0.31, "unit": "GB", "formattedUnit": "GB", "type": "REFILLABLE_DATA",
        "description": "0.31 GB von insgesamt 1 GB verbraucht",
        "expirationDate": "2026-07-27T00:00:00+02:00",
        "left": 0.69, "max": 1
      }
    ]
  }
}
""".trimIndent()

private const val TOKEN_RESPONSE = """{"token_type":"Bearer","expires_in":3600,"access_token":"test-token"}"""

class DataStatusTest {

    private fun sampleStatus() = DataStatus.fromConsumptions(JSONObject(CONSUMPTIONS_SAMPLE))

    @Test
    fun `parses both volume types`() {
        val status = sampleStatus()
        assertNotNull(status.tariff)
        assertEquals(0.0, status.tariff!!.left, 0.0)
        assertEquals(25.0, status.tariff!!.max, 0.0)
        assertNotNull(status.refill)
        assertEquals(0.69, status.refill!!.left, 0.0)
        assertEquals(1.0, status.refill!!.max, 0.0)
        assertEquals("GB", status.refill!!.unit)
    }

    @Test
    fun `total left sums tariff and refill`() {
        assertEquals(0.69, sampleStatus().totalLeftGb, 1e-9)
    }

    @Test
    fun `active budget is refillable when present`() {
        assertEquals(0.69, sampleStatus().activeLeftGb, 1e-9)
    }

    @Test
    fun `fraction left`() {
        val status = sampleStatus()
        assertEquals(0.69, status.refill!!.fractionLeft, 1e-9)
        assertEquals(0.0, status.tariff!!.fractionLeft, 0.0)
    }

    @Test
    fun `missing refill entry falls back to total`() {
        val sample = JSONObject(
            """
            {"consumptions": {"consumptionsForUnit": [
              {"consumed": 5, "unit": "GB", "formattedUnit": "GB", "type": "DATA",
               "description": "", "expirationDate": null, "left": 20, "max": 25}
            ]}}
            """.trimIndent()
        )
        val status = DataStatus.fromConsumptions(sample)
        assertNull(status.refill)
        assertEquals(20.0, status.totalLeftGb, 0.0)
        assertEquals(20.0, status.activeLeftGb, 0.0)
    }
}

class LidlConnectApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: LidlConnectApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = LidlConnectApi("0176123", "secret", baseUrl = server.url("/").toString().trimEnd('/'))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun enqueueToken() {
        server.enqueue(MockResponse().setBody(TOKEN_RESPONSE))
    }

    private fun graphqlBody(data: String) = """{"data": $data}"""

    @Test
    fun `login sends password grant and stores token`() {
        enqueueToken()
        api.login()
        val request = server.takeRequest()
        assertEquals("/api/token", request.path)
        val body = JSONObject(request.body.readUtf8())
        assertEquals("password", body.getString("grant_type"))
        assertEquals("lidl", body.getString("client_id"))
        assertEquals("0176123", body.getString("username"))
        assertTrue(body.isNull("captcha_token"))
    }

    @Test
    fun `login failure throws AuthenticationException`() {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"invalid_grant"}"""))
        assertThrows(AuthenticationException::class.java) { api.login() }
    }

    @Test
    fun `dataStatus logs in then queries and parses`() {
        enqueueToken()
        server.enqueue(MockResponse().setBody(graphqlBody(CONSUMPTIONS_SAMPLE)))
        val status = api.dataStatus()
        assertEquals(0.69, status.activeLeftGb, 1e-9)

        server.takeRequest() // token
        val gql = server.takeRequest()
        assertEquals("/api/graphql", gql.path)
        assertEquals("Bearer test-token", gql.getHeader("Authorization"))
        assertEquals("consumptions", JSONObject(gql.body.readUtf8()).getString("operationName"))
    }

    @Test
    fun `token is reused across calls`() {
        enqueueToken()
        server.enqueue(MockResponse().setBody(graphqlBody(CONSUMPTIONS_SAMPLE)))
        server.enqueue(MockResponse().setBody(graphqlBody(CONSUMPTIONS_SAMPLE)))
        api.dataStatus()
        api.dataStatus()
        // token + two graphql calls, no second login
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `balance is converted from cents to euros`() {
        enqueueToken()
        server.enqueue(MockResponse().setBody(graphqlBody("""{"currentCustomer": {"balance": 180}}""")))
        assertEquals(1.80, api.balanceEur(), 1e-9)
    }

    @Test
    fun `graphql errors with HTTP 500 throw GraphQLException`() {
        enqueueToken()
        server.enqueue(
            MockResponse().setResponseCode(500)
                .setBody("""{"errors": [{"message": "Ein Fehler ist aufgetreten."}]}""")
        )
        val e = assertThrows(GraphQLException::class.java) { api.tariffName() }
        assertEquals(listOf("Ein Fehler ist aufgetreten."), e.messages)
        assertEquals(500, e.statusCode)
    }

    @Test
    fun `refill returns true on confirmed booking`() {
        enqueueToken()
        server.enqueue(MockResponse().setBody(graphqlBody("""{"bookTariffoptionsDirect": {"success": true}}""")))
        assertTrue(api.refill())

        server.takeRequest() // token
        val body = JSONObject(server.takeRequest().body.readUtf8())
        val option = body.getJSONObject("variables")
            .getJSONObject("bookTariffoptionsDirectInput")
            .getJSONArray("bookTariffoptions").getJSONObject(0)
        assertEquals(DEFAULT_REFILL_OPTION_ID, option.getString("tariffoptionId"))
    }

    @Test
    fun `refill returns false (unconfirmed) on the known spurious error`() {
        enqueueToken()
        server.enqueue(
            MockResponse().setResponseCode(500)
                .setBody("""{"errors": [{"message": "Ein Fehler ist aufgetreten. Bitte wende dich…"}]}""")
        )
        assertFalse(api.refill())
    }

    @Test
    fun `waitForRefill returns new status once volume rises`() {
        enqueueToken()
        // first poll: still low; second poll: refilled to 1 GB
        server.enqueue(MockResponse().setBody(graphqlBody(CONSUMPTIONS_SAMPLE)))
        server.enqueue(
            MockResponse().setBody(
                graphqlBody(CONSUMPTIONS_SAMPLE.replace(""""left": 0.69""", """"left": 1"""))
            )
        )
        val status = api.waitForRefill(previousLeftGb = 0.69, timeoutMs = 2_000, pollEveryMs = 10)
        assertNotNull(status)
        assertEquals(1.0, status!!.refill!!.left, 0.0)
    }

    @Test
    fun `waitForRefill times out with null when volume never rises`() {
        enqueueToken()
        repeat(10) {
            server.enqueue(MockResponse().setBody(graphqlBody(CONSUMPTIONS_SAMPLE)))
        }
        assertNull(api.waitForRefill(previousLeftGb = 0.69, timeoutMs = 50, pollEveryMs = 10))
    }
}
