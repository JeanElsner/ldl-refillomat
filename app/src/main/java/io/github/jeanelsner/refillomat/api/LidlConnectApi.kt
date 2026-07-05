/*
 * Client for the (unofficial) Lidl Connect customer API.
 *
 * Kotlin port of refillomat's api.py — see docs/API.md in the desktop
 * repository for the full protocol documentation. The endpoints and
 * payloads were captured from the customer portal at
 * https://kundenkonto.lidl-connect.de.
 */
package io.github.jeanelsner.refillomat.api

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

const val DEFAULT_BASE_URL = "https://api.lidl-connect.de"

/** Tariff option booked by the portal's "Refill aktivieren" button (1 GB refill). */
const val DEFAULT_REFILL_OPTION_ID = "CCS_92061"

/** Refresh the token this long before it actually expires. */
private const val TOKEN_EXPIRY_MARGIN_MS = 60_000L

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

private val CONSUMPTIONS_QUERY = """
    query consumptions {
      consumptions {
        consumptionsForUnit {
          consumed
          unit
          formattedUnit
          type
          description
          expirationDate
          left
          max
        }
      }
    }
""".trimIndent()

private val BALANCE_QUERY = """
    query balanceInfo {
      currentCustomer {
        balance
      }
    }
""".trimIndent()

private val TARIFF_QUERY = """
    query bookedTariff {
      tariffs {
        bookedTariff {
          tariffId
          name
        }
      }
    }
""".trimIndent()

private val REFILL_MUTATION = """
    mutation bookTariffOptionsDirect(${'$'}bookTariffoptionsDirectInput: BookTariffoptionsDirectInput!) {
      bookTariffoptionsDirect(
        bookTariffoptionsDirectInput: ${'$'}bookTariffoptionsDirectInput
      ) {
        success
      }
    }
""".trimIndent()

/** Base error for this module. */
open class LidlConnectException(message: String) : Exception(message)

/** Login was rejected (wrong credentials, captcha or MFA required). */
class AuthenticationException(message: String) : LidlConnectException(message)

/** The API answered with GraphQL errors instead of data. */
class GraphQLException(
    val messages: List<String>,
    val statusCode: Int,
) : LidlConnectException(if (messages.isEmpty()) "HTTP $statusCode" else messages.joinToString("; "))

/** One entry of the `consumptions` query (e.g. DATA or REFILLABLE_DATA). */
data class Volume(
    val type: String,
    val consumed: Double,
    val left: Double,
    val max: Double,
    val unit: String,
    val expirationDate: String?,
    val description: String,
) {
    val fractionLeft: Double
        get() = if (max > 0.0) left / max else 0.0
}

/** Remaining data volume, split into plan volume and refillable volume. */
data class DataStatus(
    /** Inclusive plan volume (type DATA). */
    val tariff: Volume?,
    /** Refillable volume (type REFILLABLE_DATA). */
    val refill: Volume?,
) {
    val totalLeftGb: Double
        get() = (tariff?.left ?: 0.0) + (refill?.left ?: 0.0)

    /**
     * Volume that actually drains and that we can act on.
     *
     * On "Unlimited on Demand" the refillable 1 GB is the budget that
     * cycles and triggers refills, so we track it when present; otherwise
     * fall back to the total.
     */
    val activeLeftGb: Double
        get() = refill?.left ?: totalLeftGb

    companion object {
        /** Build a [DataStatus] from a `consumptions` query result. */
        fun fromConsumptions(data: JSONObject): DataStatus {
            var tariff: Volume? = null
            var refill: Volume? = null
            val entries = data.getJSONObject("consumptions").getJSONArray("consumptionsForUnit")
            for (i in 0 until entries.length()) {
                val entry = entries.getJSONObject(i)
                val volume = Volume(
                    type = entry.getString("type"),
                    consumed = entry.getDouble("consumed"),
                    left = entry.getDouble("left"),
                    max = entry.getDouble("max"),
                    unit = entry.optString("formattedUnit").ifEmpty { entry.optString("unit").ifEmpty { "GB" } },
                    expirationDate = entry.optString("expirationDate").ifEmpty { null },
                    description = entry.optString("description"),
                )
                when (volume.type) {
                    "DATA" -> tariff = volume
                    "REFILLABLE_DATA" -> refill = volume
                }
            }
            return DataStatus(tariff = tariff, refill = refill)
        }
    }
}

/**
 * Minimal Lidl Connect API client (OAuth2 password grant + GraphQL).
 *
 * All methods are blocking — call them from a background dispatcher.
 */
class LidlConnectApi(
    private val username: String,
    private val password: String,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build(),
    private val baseUrl: String = DEFAULT_BASE_URL,
) {
    private var token: String? = null
    private var tokenExpiresAtMs = 0L

    /** Fetch a fresh access token; throws [AuthenticationException] on failure. */
    fun login() {
        val body = JSONObject()
            .put("grant_type", "password")
            .put("client_id", "lidl")
            .put("client_secret", "lidl")
            .put("username", username)
            .put("password", password)
            .put("captcha_code", "")
            .put("captcha_token", JSONObject.NULL)
        val request = Request.Builder()
            .url("$baseUrl/api/token")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string() ?: ""
            if (response.code != 200) {
                throw AuthenticationException("Login failed (HTTP ${response.code}): ${text.take(200)}")
            }
            val payload = JSONObject(text)
            val accessToken = payload.optString("access_token")
            if (accessToken.isEmpty()) {
                throw AuthenticationException("Login response contained no access token: $payload")
            }
            token = accessToken
            tokenExpiresAtMs =
                System.currentTimeMillis() + payload.optLong("expires_in", 3600) * 1000
        }
    }

    private fun ensureToken() {
        if (token == null || System.currentTimeMillis() > tokenExpiresAtMs - TOKEN_EXPIRY_MARGIN_MS) {
            login()
        }
    }

    /**
     * Run a GraphQL query/mutation and return the `data` payload.
     *
     * Throws [GraphQLException] when the response carries GraphQL errors
     * or no data (the API signals errors with HTTP 500).
     */
    fun graphql(
        query: String,
        variables: JSONObject? = null,
        operationName: String? = null,
    ): JSONObject {
        ensureToken()
        val body = JSONObject()
            .put("operationName", operationName ?: JSONObject.NULL)
            .put("variables", variables ?: JSONObject())
            .put("query", query)
        val request = Request.Builder()
            .url("$baseUrl/api/graphql")
            .header("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string() ?: ""
            val payload = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw GraphQLException(listOf("Non-JSON response: ${text.take(200)}"), response.code)
            }
            val errors = payload.optJSONArray("errors")
            if ((errors != null && errors.length() > 0) || payload.isNull("data")) {
                val messages = (0 until (errors?.length() ?: 0)).map { i ->
                    errors!!.getJSONObject(i).optString("message", errors.getJSONObject(i).toString())
                }
                throw GraphQLException(messages, response.code)
            }
            return payload.getJSONObject("data")
        }
    }

    /** Current remaining data volumes. */
    fun dataStatus(): DataStatus =
        DataStatus.fromConsumptions(graphql(CONSUMPTIONS_QUERY, operationName = "consumptions"))

    /** Prepaid credit in euros. */
    fun balanceEur(): Double =
        graphql(BALANCE_QUERY, operationName = "balanceInfo")
            .getJSONObject("currentCustomer").getDouble("balance") / 100.0

    fun tariffName(): String =
        graphql(TARIFF_QUERY, operationName = "bookedTariff")
            .getJSONObject("tariffs").getJSONObject("bookedTariff").getString("name")

    /**
     * Book the data refill option.
     *
     * Returns `true` when the API confirmed the booking. Returns `false`
     * when the API answered with its known spurious error (HTTP 500,
     * "Ein Fehler ist aufgetreten...") — since roughly mid-2026 the
     * backend reports this even though the refill is actually executed a
     * few seconds later. Callers should treat `false` as *unconfirmed*
     * and verify with [waitForRefill].
     */
    fun refill(optionId: String = DEFAULT_REFILL_OPTION_ID): Boolean {
        val variables = JSONObject().put(
            "bookTariffoptionsDirectInput",
            JSONObject().put(
                "bookTariffoptions",
                org.json.JSONArray().put(JSONObject().put("tariffoptionId", optionId)),
            ),
        )
        val data = try {
            graphql(REFILL_MUTATION, variables, operationName = "bookTariffOptionsDirect")
        } catch (e: GraphQLException) {
            return false
        }
        return data.optJSONObject("bookTariffoptionsDirect")?.optBoolean("success") == true
    }

    /**
     * Poll until the refillable volume rises above [previousLeftGb].
     *
     * Returns the new status once the refill shows up, or `null` if it
     * did not materialize within [timeoutMs].
     */
    fun waitForRefill(
        previousLeftGb: Double,
        timeoutMs: Long = 120_000,
        pollEveryMs: Long = 15_000,
    ): DataStatus? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(pollEveryMs)
            val status = dataStatus()
            val refillLeft = status.refill?.left
            if (refillLeft != null && refillLeft > previousLeftGb) {
                return status
            }
        }
        return null
    }
}
