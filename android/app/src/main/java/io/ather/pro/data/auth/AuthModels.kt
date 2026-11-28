package io.ather.pro.data.auth

data class AuthSession(
    val token: String,
    val vehicleUuid: String,
    val phone: String? = null,
    val displayName: String? = null,
    val countryCode: String = "IN",
    val expiresAtEpochSec: Long? = null,
    /** Opaque cerberus refresh token — renewed via api/v2/req/6h71 without App Check. */
    val refreshToken: String? = null
) {
    fun isExpired(nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        val exp = expiresAtEpochSec ?: JwtExpiry.expiresAtEpochSec(token) ?: return false
        // Treat as expired a minute early to avoid mid-request failures.
        return nowEpochSec >= (exp - 60L)
    }

    val canRefresh: Boolean
        get() = !refreshToken.isNullOrBlank()

    val isComplete: Boolean
        get() = token.isNotBlank() && vehicleUuid.isNotBlank() && !isExpired()
}

data class DiscoveredScooter(
    val uuid: String,
    val displayName: String,
    val registration: String? = null,
    val modelType: String? = null,
    val colour: String? = null
)

enum class AuthStep {
    PHONE,
    OTP,
    SCOOTER_SELECT,
    READY
}

data class AuthUiState(
    val step: AuthStep = AuthStep.PHONE,
    val phone: String = "",
    val otp: String = "",
    val countryCode: String = "IN",
    val resendAvailableAtMillis: Long = 0L,
    val pendingToken: String? = null,
    /** Refresh token captured with pendingToken — completed into the session at scooter select. */
    val pendingRefreshToken: String? = null,
    /** PKCE pair for the V2 login protocol — challenge sent with the OTP request, verifier proven on verify. */
    val pkce: LoginPkce.Pair? = null,
    val scooters: List<DiscoveredScooter> = emptyList(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val session: AuthSession? = null
)
